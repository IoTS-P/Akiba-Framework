package org.iotsplab.akiba.script

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URL
import java.nio.file.Files
import kotlin.reflect.KClass
import org.iotsplab.akiba.utils.ProcedureArgumentsDeserializer

/**
 * Immutable data class representing a successfully compiled script.
 */
data class CompiledScript(
    val className: String,
    val classBytes: Map<String, ByteArray>,
    val warnings: List<String> = emptyList()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CompiledScript) return false
        return className == other.className
    }

    override fun hashCode(): Int = className.hashCode()
}

class CompilationException(message: String) : Exception(message)

/**
 * Kotlin-only script compiler, using the embedded `kotlin-compiler-embeddable`.
 *
 * The source must define a class extending [AkibaScript].  The resulting
 * [CompiledScript] holds **all** class files the compiler produced (main class
 * plus inner classes / lambdas), keyed by binary class name.
 */
/** How many lines of compiler output are worth reading. */
private const val MAX_REPORT_LINES = 10

/** Complaints about the compiler's own installation, not about the script. */
private val installerNoise =
    Regex("""^warning: unable to find \S+ in the Kotlin home directory.*$""")

object ScriptCompiler {

    /** Loaded `org.jetbrains.kotlin.cli.jvm.K2JVMCompiler` class, if available. */
    private var compilerClass: Class<*>? = null

    /** Cached `exec(PrintStream, String...)` method from `CLITool`. */
    private var execMethod: java.lang.reflect.Method? = null

    init {
        try {
            loadKotlinCompiler()
        } catch (e: Throwable) {
            System.err.println(
                "Warning: Kotlin compiler not available. Script execution will fail. ${e.message}"
            )
        }
    }

    /**
     * Locate the embedded Kotlin compiler entry point. We look up
     * [K2JVMCompiler][org.jetbrains.kotlin.cli.jvm.K2JVMCompiler]
     * via reflection so the framework still loads even if the optional
     * `kotlin-compiler-embeddable` dependency is missing at runtime.
     *
     * The `exec(PrintStream, String...)` method we want lives on
     * `CLITool` for Kotlin 1.x and on `CLICompiler` for Kotlin 2.x —
     * we probe both, walking up the class hierarchy.
     */
    private fun loadKotlinCompiler() {
        val classLoader = this::class.java.classLoader
        val k2jvm = classLoader.loadClass("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
        val exec = findExecMethod(k2jvm)
            ?: throw NoSuchMethodException(
                "Could not locate exec(PrintStream, String[]) on K2JVMCompiler or its supertypes"
            )
        compilerClass = k2jvm
        execMethod = exec
    }

    /**
     * Walk the class hierarchy looking for a public `exec(PrintStream, String[])`
     * method. The exact declaring class differs between Kotlin compiler versions.
     */
    private fun findExecMethod(start: Class<*>): java.lang.reflect.Method? {
        var c: Class<*>? = start
        while (c != null) {
            try {
                return c.getDeclaredMethod("exec", PrintStream::class.java, Array<String>::class.java)
            } catch (_: NoSuchMethodException) {
                c = c.superclass
            }
        }
        return null
    }

    /** Whether the Kotlin compiler is available. */
    fun isKotlinAvailable(): Boolean = compilerClass != null && execMethod != null

    /**
     * Compile Kotlin source code into a [CompiledScript].
     *
     * @param source           Full Kotlin source text. Must define a class extending [AkibaScript].
     * @param className        Expected simple class name (used for file naming).
     * @param additionalDependencies Extra JAR URLs to include on the compilation classpath.
     * @return A [CompiledScript] containing all emitted class files.
     * @throws CompilationException if compilation fails or the compiler is not available.
     */
    fun compile(
        source: String,
        className: String,
        additionalDependencies: List<URL> = emptyList()
    ): CompiledScript = compileSources(
        mapOf("$className.kt" to source),
        className,
        additionalDependencies,
    )

    /**
     * Compile several Kotlin source files together. Keys are relative filenames written
     * below one temporary directory; they become the filenames shown in diagnostics.
     */
    fun compileSources(
        sources: Map<String, String>,
        className: String,
        additionalDependencies: List<URL> = emptyList()
    ): CompiledScript {
        if (!isKotlinAvailable()) {
            throw CompilationException("Kotlin compiler is not available. Cannot compile scripts.")
        }
        if (sources.isEmpty()) throw CompilationException("No Kotlin source files to compile")
        return compileKotlin(sources, className, additionalDependencies)
    }

    private fun compileKotlin(
        sources: Map<String, String>,
        className: String,
        additionalDependencies: List<URL>
    ): CompiledScript {
        val tempDir = Files.createTempDirectory("akiba_script")
        try {
            // Write every source file into its relative place under the temp directory.
            val sourceFiles = sources.entries.map { (relative, source) ->
                val clean = relative.replace('\\', '/').trimStart('/')
                require(clean.isNotEmpty() && !clean.split('/').any { it == ".." }) {
                    "Invalid source filename '$relative'"
                }
                val file = tempDir.resolve(clean)
                Files.createDirectories(file.parent)
                Files.writeString(file, source)
                file.toAbsolutePath().toString()
            }

            // Build classpath
            val classPath = getClassPathUrls(additionalDependencies)
            val args = arrayOf(
                "-Xjdk-release=17",
                "-cp", classPath.joinToString(File.pathSeparator),
                "-d", tempDir.toAbsolutePath().toString(),
                *sourceFiles.toTypedArray()
            )

            val (ok, diagnostics) = invokeKotlinCompiler(args)
            if (!ok) {
                val report = cleanDiagnostics(diagnostics, tempDir.toString())
                throw CompilationException(
                    "Kotlin compilation failed for class '$className'" +
                        if (report.isNotBlank()) ":\n$report" else ""
                )
            }

            // Collect ALL class files (main class + inner classes + lambdas etc.)
            val classBytes = mutableMapOf<String, ByteArray>()
            collectClassFiles(tempDir.toFile(), tempDir.toString().length + 1, classBytes)

            if (classBytes.isEmpty()) {
                throw CompilationException(
                    "Kotlin compilation did not produce any class files for '$className'"
                )
            }

            return CompiledScript(className, classBytes)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    /**
     * Recursively collect `.class` files from the output directory.
     * The key is the binary class name (e.g. "MyScript$1" or "MyScript$inner").
     */
    private fun collectClassFiles(dir: File, prefixLen: Int, out: MutableMap<String, ByteArray>) {
        dir.listFiles()?.forEach { file ->
            if (file.isDirectory) {
                collectClassFiles(file, prefixLen, out)
            } else if (file.name.endsWith(".class")) {
                val binaryName = file.absolutePath
                    .substring(prefixLen)
                    .removeSuffix(".class")
                    .replace(File.separatorChar, '.')
                out[binaryName] = file.readBytes()
            }
        }
    }

    /**
     * The compiler's report, minus what the reader cannot act on.
     *
     * Three things get in the way of the one line that matters: the compiler announces
     * every failed lookup of its own installation (`unable to find kotlin-stdlib.jar in
     * the Kotlin home directory`) on each run, it names the throwaway directory the
     * source was written to, and a long file can produce the same error dozens of times.
     * What is left is `Probe.kt:12:5: error: ...` — a position the caller can map back
     * to the file it saved.
     */
    internal fun cleanDiagnostics(raw: String, tempDir: String): String {
        val lines = raw.lines()
            .map { it.replace("$tempDir/", "").replace(tempDir, "") }
            .filterNot { installerNoise.matches(it.trim()) }
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }

        val counts = LinkedHashMap<String, Int>()
        for (line in lines) counts[line] = (counts[line] ?: 0) + 1
        val deduped = counts.map { (line, times) -> if (times > 1) "$line   (x$times)" else line }

        if (deduped.size <= MAX_REPORT_LINES) return deduped.joinToString("\n")
        val omitted = deduped.size - MAX_REPORT_LINES
        return deduped.take(MAX_REPORT_LINES).joinToString("\n") +
            "\n… $omitted more line(s) omitted"
    }

    /**
     * Invoke `K2JVMCompiler#exec(PrintStream, String...)` reflectively.
     * Returns `(success, diagnostics)`. Diagnostics are the captured
     * stdout/stderr of the compiler — only useful for surfacing errors
     * back to the caller when compilation fails.
     */
    private fun invokeKotlinCompiler(args: Array<String>): Pair<Boolean, String> {
        val clazz = compilerClass
            ?: throw CompilationException("Kotlin compiler is not initialized")
        val exec = execMethod
            ?: throw CompilationException("Kotlin compiler entry point is not initialized")

        val diagnostics = ByteArrayOutputStream()
        val out = PrintStream(diagnostics, /*autoFlush=*/ true, Charsets.UTF_8)
        val instance = clazz.getDeclaredConstructor().newInstance()
        exec.isAccessible = true
        val exitCode = exec.invoke(instance, out, args)
        // ExitCode is an enum with `ordinal == 0` for OK.
        val ok = (exitCode as? Enum<*>)?.ordinal == 0
        return ok to diagnostics.toString(Charsets.UTF_8)
    }

    private fun getClassPathUrls(additionalDependencies: List<URL>): List<String> {
        val urls = mutableListOf<String>()
        additionalDependencies.forEach { urls.add(it.path) }
        urls.add(System.getProperty("java.class.path"))
        // Include all dynamically loaded module JARs so scripts can `import`
        // and reference module classes during compilation. Without this the
        // Kotlin compiler would emit `unresolved reference` errors for any
        // symbol coming from a `modules/*.jar`.
        ProcedureArgumentsDeserializer.jarLoaded.forEach { url ->
            urls.add(url.path)
        }
        return urls
    }

    /**
     * Basic validation of script source code.
     * Returns a list of issues (empty if valid).
     */
    fun validate(source: String): List<String> {
        val issues = mutableListOf<String>()
        if (source.isBlank()) {
            issues.add("Source code is empty")
            return issues
        }
        if (!source.contains("class ") && !source.contains("object ")) {
            issues.add("Source must contain a class definition extending AkibaScript")
        }
        return issues
    }
}
