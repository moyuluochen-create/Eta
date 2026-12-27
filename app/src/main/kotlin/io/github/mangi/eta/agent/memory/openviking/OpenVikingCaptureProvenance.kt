package io.github.mangi.eta.agent.memory.openviking

import io.github.mangi.eta.agent.runtime.ipc.AgentEvent

/** Conservative whole-span gate. Labels/regex cannot prove a derivative of tool output safe. */
internal class OpenVikingCaptureProvenance {
    private val userFacts = mutableListOf<Source>()
    private var latestInput: Source? = null
    data class Source(val messageId: String, val text: String)
    @Volatile
    var tainted = false
        private set
    @Volatile
    var explicitStoreBlocked = false
        private set
    @Volatile
    var failed = false
        private set

    fun taint() { tainted = true; explicitStoreBlocked = true }
    fun userInput(text: String, messageId: String = "") {
        val clean = OpenVikingCaptureSanitizer.clean(text)
        synchronized(userFacts) {
            // Even an ignored or sensitive supplement ends the previous authorization.
            latestInput = if (clean != null && userFacts.size < 32) Source(messageId, clean).also(userFacts::add) else null
        }
    }

    /** Only a direct instruction from this run can authorize its own text. Never persist
     * the model's wording, even without tools, retrieved context or previous messages. */
    fun explicitStoreSource(content: String): Source? {
        val requested = OpenVikingCaptureSanitizer.clean(content) ?: return null
        return synchronized(userFacts) {
            val last = latestInput ?: return@synchronized null
            val fact = rememberedFact(last.text) ?: return@synchronized null
            if (explicitStoreBlocked && requested != last.text && !fact.contains(requested)) return@synchronized null
            last.copy(text = fact)
        }
    }

    fun assistantForCapture(content: String, credential: String, remoteInjected: Boolean): String? {
        val clean = OpenVikingCaptureSanitizer.clean(content, credential, assistant = true, tainted = tainted) ?: return null
        if (!remoteInjected) return clean
        // Only an exact user-backed quotation can be saved from a reply exposed to remote memory.
        // Capturing user input itself is independent of this rule.
        val quoted = confirmation.replaceFirst(clean, "").trim().trim('“', '”', '"', '「', '」')
        val source = OpenVikingCaptureSanitizer.clean(quoted, credential) ?: return null
        return clean.takeIf { synchronized(userFacts) { userFacts.any { it.text.contains(source) } } }
    }

    private fun rememberedFact(text: String): String? =
        (remember.matchEntire(text) ?: rememberSuffix.matchEntire(text))?.groupValues?.get(1)
            ?.takeUnless { ambiguous.matches(it.trim()) }
            ?.let { OpenVikingCaptureSanitizer.clean(it) }

    fun accept(event: AgentEvent) {
        when (event) {
            is AgentEvent.ToolStarted -> {
                // ToolStarted precedes dispatch. A store must not veto itself, but its result
                // still taints later automatic assistant capture. Other tools require an exact user-backed span.
                if (event.name == "ov_memory_store") tainted = true else taint()
            }
            is AgentEvent.HostedToolStarted, is AgentEvent.SubagentProgress -> taint()
            is AgentEvent.RunFailed -> failed = true
            else -> Unit
        }
    }

    companion object {
        private const val ZH_REMEMBER =
            "(?:请|請|麻烦|麻煩)?(?:你)?(?:帮我|幫我|替我)?(?:记住|记下|记一下|記住|記下|記一下|存入长期记忆|保存到长期记忆)"
        private val remember = Regex(
            """(?is)^(?:(?:please\s+)?remember(?:\s+that)?\b|$ZH_REMEMBER)[\s:：，,]*([^\s:：，,].*)$""",
        )
        private val rememberSuffix = Regex("""(?is)^(.+?)[，,。]\s*$ZH_REMEMBER(?:这一点|这点)?[。！!]*$""")
        private val ambiguous = Regex(
            """(?is)^(?:[?？].*|.*[?？]|了?(?:吗|嗎|没|沒有|没有|么|什么|什麼)[。！!]*|(?:上面|刚才|以上|之前|刚刚)(?:的)?(?:全部|所有)?(?:内容|对话|信息|回答|话)?[。！!]*|(?:这个|那个|这些|那些|this|that|it)[。.!！]*)$""",
        )
        private val confirmation = Regex(
            """(?i)^(?:(?:I(?:'ve| have) (?:noted|recorded)|noted|recorded|记住了|已记下|已記下|已记录|已記錄)[ :：，,]+)""",
        )
    }
}
