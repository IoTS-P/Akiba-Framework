package org.iotsplab.akiba.llm.agent.profile

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.apache.logging.log4j.LogManager
import org.iotsplab.akiba.llm.agent.core.AgentHarness
import org.iotsplab.akiba.llm.agent.core.AgentHarnessDirective
import org.iotsplab.akiba.llm.agent.core.ParsedToolCall
import org.iotsplab.akiba.llm.agent.core.StrategyContext
import org.iotsplab.akiba.llm.client.ChatCompletion
import org.iotsplab.akiba.script.CompiledScript
import org.iotsplab.akiba.script.ScriptCompiler

/**
 * A harness written by the reader instead of the framework.
 *
 * The script defines a plain class named `Hooks` whose methods are named after the lifecycle
 * points; each takes the context map and returns a map of directives. Nothing else is required:
 * a hook has no program and no database, so it is not an `AkibaScript`. Anything missing is a
 * no-op, so a script can answer only the points it cares about.
 *
 * A hook that hangs or throws must not take the turn down with it: a call gets two seconds,
 * and a failure is logged and ignored. A hook is advice, not a precondition.
 */
class ProfileHarness(
    source: String,
    private val className: String = "Hooks",
) : AgentHarness {

    private val script: Any? = try {
        load(source, className)
    } catch (e: Throwable) {
        log.warn("ProfileHarness: the hooks script did not compile or load: {}: {}", e::class.simpleName, e.message ?: e.stackTrace.firstOrNull()?.toString())
        null
    }

    override val name: String = "ProfileHarness"

    /** One executor for every call: hooks are short and serial by nature here. */
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "akiba-profile-harness").apply { isDaemon = true }
    }

    override fun beforeRun(ctx: StrategyContext): AgentHarnessDirective = call("beforeRun", ctx, emptyMap())

    override fun beforeIteration(ctx: StrategyContext): AgentHarnessDirective =
        call("beforeIteration", ctx, emptyMap())

    override fun beforeChat(ctx: StrategyContext): AgentHarnessDirective = call("beforeChat", ctx, emptyMap())

    override fun afterAssistantMessage(
        ctx: StrategyContext,
        assistantText: String,
        completion: ChatCompletion,
    ): AgentHarnessDirective = call("afterAssistantMessage", ctx, mapOf("assistantText" to assistantText))

    override fun beforeToolCalls(
        ctx: StrategyContext,
        toolCalls: List<ParsedToolCall>,
    ): AgentHarnessDirective = call(
        "beforeToolCalls",
        ctx,
        mapOf("toolCalls" to toolCalls.map { mapOf("name" to it.name, "args" to it.arguments) }),
    )

    override fun beforeToolExecution(
        ctx: StrategyContext,
        toolCall: ParsedToolCall,
    ): AgentHarnessDirective = call("beforeToolExecution", ctx, toolCall.asMap())

    override fun afterToolExecution(
        ctx: StrategyContext,
        toolCall: ParsedToolCall,
        toolResult: StrategyContext.ToolResult,
    ): AgentHarnessDirective = call(
        "afterToolExecution",
        ctx,
        toolCall.asMap() + mapOf(
            "result" to toolResult.output.take(MAX_OBSERVATION_CHARS),
        ),
    )

    override fun afterNoAction(
        ctx: StrategyContext,
        assistantText: String,
        completion: ChatCompletion?,
    ): AgentHarnessDirective = call("afterNoAction", ctx, mapOf("assistantText" to assistantText))

    override fun validateAnswer(
        ctx: StrategyContext,
        assistantText: String,
        answer: String,
    ): AgentHarnessDirective = call(
        "validateAnswer",
        ctx,
        mapOf("assistantText" to assistantText, "answer" to answer),
    )

    override fun validatePark(ctx: StrategyContext, assistantText: String): AgentHarnessDirective =
        call("validatePark", ctx, mapOf("assistantText" to assistantText))

    /**
     * Runs one point, if the script defines it.
     *
     * The call goes to its own thread because a blocking script cannot be interrupted by a
     * coroutine timeout; a call that overruns is abandoned rather than waited on.
     */
    private fun call(point: String, ctx: StrategyContext, extra: Map<String, Any?>): AgentHarnessDirective =
        dispatch(point, buildMap<String, Any?> {
            put("sessionId", ctx.sessionId)
            putAll(extra)
        })

    /** The part worth testing: find the point in the script, run it, read the answer. */
    internal fun dispatch(point: String, payload: Map<String, Any?>): AgentHarnessDirective {
        val target = script ?: return AgentHarnessDirective.None
        val method = target.javaClass.methods.firstOrNull { it.name == point && it.parameterCount == 1 }
            ?: return AgentHarnessDirective.None
        return try {
            val future = executor.submit<Any?> { method.invoke(target, payload) }
            val result = future.get(HOOK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            toDirective(result)
        } catch (e: Throwable) {
            log.warn("ProfileHarness: '$point' failed or timed out: {}: {}", e.cause?.let { it::class.simpleName } ?: e::class.simpleName, e.cause?.message ?: e.message)
            AgentHarnessDirective.None
        }
    }

    /** Reads the map a hook returned; anything unexpected counts as "no opinion". */
    internal fun toDirective(result: Any?): AgentHarnessDirective {
        val map = result as? Map<*, *> ?: return AgentHarnessDirective.None
        fun text(key: String): String? = (map[key] as? String)?.trim()?.takeIf { it.isNotBlank() }
        fun flag(key: String): Boolean = map[key] as? Boolean ?: false
        val messages = (map["userMessages"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
        return AgentHarnessDirective(
            userMessages = messages,
            systemPromptAppend = text("systemPromptAppend"),
            rejectAnswer = flag("rejectAnswer"),
            rejectPark = flag("rejectPark"),
            blockCurrentAction = flag("blockCurrentAction"),
            skipCurrentAction = flag("skipCurrentAction"),
            forceCompaction = flag("forceCompaction"),
            loopBreakReason = text("loopBreakReason"),
        )
    }

    /**
     * Compiles the source and instantiates the class it names.
     *
     * The compiled bytes are defined by a loader of their own, the same way ordinary scripts
     * are loaded, so the hook sees the framework's classes but cannot disturb another script's.
     */
    private fun load(source: String, className: String): Any {
        val compiled: CompiledScript = ScriptCompiler.compile(source, className)
        val loader = object : ClassLoader(ProfileHarness::class.java.classLoader) {
            private val defined = mutableMapOf<String, Class<*>>()

            fun defineAll(): Class<*> {
                for ((binaryName, bytes) in compiled.classBytes) {
                    defined[binaryName] = defineClass(binaryName, bytes, 0, bytes.size)
                }
                return defined[compiled.className]
                    ?: throw IllegalStateException("class '${compiled.className}' missing after load")
            }
        }
        return loader.defineAll().getDeclaredConstructor().newInstance()
    }

    private fun ParsedToolCall.asMap(): Map<String, Any?> =
        mapOf("toolName" to name, "toolArgs" to arguments)

    private companion object {
        val log = LogManager.getLogger("ProfileHarness")
        const val HOOK_TIMEOUT_MS = 2_000L
        const val MAX_OBSERVATION_CHARS = 4_000
    }
}
