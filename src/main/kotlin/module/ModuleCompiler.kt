package org.iotsplab.akiba.module

import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import org.iotsplab.akiba.script.CompilationException
import org.iotsplab.akiba.script.ScriptCompiler

/** A Kotlin class that has been compiled in memory, ready to be packaged as a module jar. */
data class CompiledModule(
    val mainClassName: String,
    val simpleName: String,
    val classBytes: Map<String, ByteArray>,
)

/**
 * Compiles an `AkibaModule` source file with the Kotlin compiler already embedded in
 * the framework and packages the resulting classes as an installable module jar.
 *
 * This is the module counterpart of [ScriptCompiler]: scripts are one-off,
 * single-file `AkibaScript` classes compiled into an isolated loader; modules are
 * `AkibaModule` subclasses packaged into a jar with a `Main-Class` manifest and
 * installed under `modules/<user>/` so the normal module loader (and Plan DSL) can
 * invoke them.
 */
object ModuleCompiler {

    private val packageRegex = Regex("""(?m)^\s*package\s+([A-Za-z_][\w.]*)""")
    private val classRegex = Regex("""\bclass\s+(\w+)([^{]*?)\{""", RegexOption.DOT_MATCHES_ALL)

    /** Package declared at the top of [source], if any. */
    fun packageName(source: String): String? =
        packageRegex.find(source)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }

    /**
     * Find the first class that extends an Akiba agent/module base class and return its
     * fully-qualified name. Used when the caller did not pass `className` explicitly.
     */
    fun detectMainClass(source: String): String? = detectMainClass(mapOf("Source.kt" to source))

    /** Detect the main module class across several source files. */
    fun detectMainClass(sources: Map<String, String>): String? {
        for ((_, source) in sources) {
            val pkg = packageName(source)
            val match = classRegex.findAll(source)
                .map { it.groupValues[1] to it.groupValues[2] }
                .firstOrNull { (_, header) ->
                    header.contains("AkibaModule") || header.contains("AgentModule")
                } ?: continue
            return if (pkg.isNullOrBlank()) match.first else "$pkg.${match.first}"
        }
        return null
    }

    /**
     * Compile [source] and verify that the requested [mainClassName] was produced.
     *
     * @param displayPath The path shown in compiler diagnostics (the agent's workspace file).
     * @param additionalDependencies Installed module jars available to the compile classpath.
     */
    fun compile(
        source: String,
        displayPath: String,
        mainClassName: String,
        additionalDependencies: List<Path> = emptyList(),
    ): CompiledModule = compile(
        mapOf("${mainClassName.substringAfterLast('.')}.kt" to source),
        mapOf("${mainClassName.substringAfterLast('.')}.kt" to displayPath),
        mainClassName,
        additionalDependencies,
    )

    /**
     * Compile several workspace source files as one module. Keys are relative paths under
     * the source directory; [displayPaths] maps the same keys to workspace paths for diagnostics.
     */
    fun compile(
        sources: Map<String, String>,
        displayPaths: Map<String, String>,
        mainClassName: String,
        additionalDependencies: List<Path> = emptyList(),
    ): CompiledModule {
        val simpleName = mainClassName.substringAfterLast('.')
        val compiled = try {
            ScriptCompiler.compileSources(
                sources,
                simpleName,
                additionalDependencies.map { it.toAbsolutePath().toUri().toURL() },
            )
        } catch (e: CompilationException) {
            var message = e.message.orEmpty()
            // Longest keys first so nested names are replaced without partial overlap.
            sources.keys.sortedByDescending { it.length }.forEach { key ->
                displayPaths[key]?.let { display -> message = message.replace(key, display) }
            }
            throw CompilationException(message)
        }
        if (!compiled.classBytes.containsKey(mainClassName)) {
            val available = compiled.classBytes.keys
                .filterNot { it.contains('$') }
                .sorted()
                .joinToString(", ")
            throw CompilationException(
                "Compiled source does not contain class '$mainClassName'" +
                    if (available.isNotBlank()) " (classes found: $available)" else ""
            )
        }
        return CompiledModule(mainClassName, simpleName, compiled.classBytes)
    }

    /** Write the compiled classes into [jarPath] with the manifest [ModuleJarManager] expects. */
    fun writeJar(
        module: CompiledModule,
        jarPath: Path,
        version: String,
        author: String,
        description: String,
        sources: Map<String, String> = emptyMap(),
    ) {
        val manifest = Manifest()
        manifest.mainAttributes.putValue(Attributes.Name.MANIFEST_VERSION.toString(), "1.0")
        manifest.mainAttributes.putValue(Attributes.Name.MAIN_CLASS.toString(), module.mainClassName)
        manifest.mainAttributes.putValue("Module-Name", module.simpleName)
        manifest.mainAttributes.putValue("Module-Version", version)
        manifest.mainAttributes.putValue("Module-Author", author)
        manifest.mainAttributes.putValue(
            "Module-Description",
            description.replace(Regex("""[\r\n]+"""), " ").take(500),
        )
        Files.createDirectories(jarPath.parent)
        JarOutputStream(Files.newOutputStream(jarPath), manifest).use { out ->
            for ((binaryName, bytes) in module.classBytes.toSortedMap()) {
                out.putNextEntry(JarEntry(binaryName.replace('.', '/') + ".class"))
                out.write(bytes)
                out.closeEntry()
            }
            // Keep the source beside the classes so other modules (and the agent) can
            // read the public API without access to the workspace that compiled it.
            for ((entryName, text) in sources.toSortedMap()) {
                out.putNextEntry(JarEntry(entryName))
                out.write(text.toByteArray(Charsets.UTF_8))
                out.closeEntry()
            }
        }
    }

    /** Load the packaged main class once to catch a bad manifest or a non-module class early. */
    fun verifyJar(jarPath: Path, mainClassName: String) {
        URLClassLoader(arrayOf(jarPath.toUri().toURL()), AkibaModule::class.java.classLoader).use { loader ->
            val clazz = loader.loadClass(mainClassName)
            require(AkibaModule::class.java.isAssignableFrom(clazz)) {
                "Main class '$mainClassName' does not extend AkibaModule"
            }
        }
    }
}
