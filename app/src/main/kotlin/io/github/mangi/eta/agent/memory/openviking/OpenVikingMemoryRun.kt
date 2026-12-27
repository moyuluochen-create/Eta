package io.github.mangi.eta.agent.memory.openviking

import android.content.Context
import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.AgentRequestContext
import io.github.mangi.eta.agent.model.catalog.AgentOpenVikingToolCatalog
import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent
import io.github.mangi.eta.agent.runtime.ipc.AgentRuntimeWire
import io.github.mangi.eta.data.model.OpenVikingSettings

/** Bind the published capabilities to the original account and actor. A settings
 * change can withdraw access, never redirect an in-flight call to another account. */
internal class OpenVikingRunAccess(settings: OpenVikingSettings) {
    private val connection = settings.connectionId()
    val tools = AgentOpenVikingToolCatalog.allowedNames(settings)

    fun sameConnection(current: OpenVikingSettings): Boolean =
        current.enabled && connection != null && runCatching { current.connectionId() }.getOrNull() == connection

    fun permits(tool: String, current: OpenVikingSettings): Boolean =
        tool in tools && tool in AgentOpenVikingToolCatalog.allowedNames(current) && sameConnection(current)
}

/** Per-run bridge for prompt projection, explicit-store provenance and durable capture. */
internal class OpenVikingMemoryRun private constructor(
    private val request: AgentRuntimeWire.RunRequest,
    private val scope: String,
    private val runtime: OpenVikingRuntimeContext,
    private val userMessageId: String?,
    private val provenance: OpenVikingCaptureProvenance,
    private val capture: OpenVikingRunCapture?,
) : AgentRequestContext, AutoCloseable {
    val access = OpenVikingRunAccess(runtime.settings)
    val toolNames: Set<String> get() = access.tools

    override fun prepare(messages: MutableList<AgentMessage>) = runtime.prepare(messages)

    override fun userInput(messageId: String, text: String, source: String) {
        if (source != AgentRuntimeWire.SUPPLEMENT_SOURCE_USER) {
            provenance.taint()
            capture?.userInput(messageId, text, source)
            return
        }
        runtime.userInput(messageId, text, source)
        provenance.userInput(text, messageId)
        capture?.userInput(messageId, text, source)
    }

    fun prewarm(tools: Set<String>): OpenVikingOpening.SystemPrompt =
        runtime.startPrewarm(request.history, userMessageId, request.prompt, tools)

    fun compacted(operationId: String) = runtime.compacted(operationId)

    fun systemPromptAfterCompaction(): OpenVikingOpening.SystemPrompt? =
        runtime.systemPromptAfterCompaction()

    fun accept(event: AgentEvent) {
        provenance.accept(event)
        capture?.accept(event)
    }

    fun explicitStoreSource(content: String): OpenVikingExplicitStore? =
        provenance.explicitStoreSource(content)?.takeIf { it.messageId.isNotBlank() }?.let {
            OpenVikingExplicitStore(scope, it.messageId, it.text, capture?.imagesFor(it.messageId).orEmpty())
        }

    fun finish(ok: Boolean, content: String = "") {
        capture?.finish(ok, content, runtime.hasInjected)
    }

    override fun close() = runtime.close()

    companion object {
        fun start(
            context: Context,
            request: AgentRuntimeWire.RunRequest,
            scope: String,
            inputId: String,
            runController: AgentRunController,
            initialInputIsJobNotice: Boolean = false,
        ): OpenVikingMemoryRun? {
            // Scheduled and external adapter runs do not inherit the main chat's private memory.
            when (request.handoff?.source) {
                null, AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE, AgentRuntimeWire.ETA_VOICE_HANDOFF_SOURCE -> Unit
                else -> return null
            }
            val runtime = OpenVikingRuntimeContext.create(
                context, scope, runController,
                skipRecallMessageId = inputId.takeIf { initialInputIsJobNotice },
            ) ?: return null
            val humanInput = request.operation == AgentRuntimeWire.OP_CHAT && !initialInputIsJobNotice
            val screenOrImages = request.assistantScreenContext.isNotBlank() || request.images.isNotEmpty()
            val provenance = OpenVikingCaptureProvenance().apply {
                if (screenOrImages || request.history.any {
                    it.role == AgentConversationCodec.JOB_NOTICE_ROLE || it.role == "tool" || it.contextSummary || it.toolCallsJson.isNotBlank() ||
                        (it.role == "user" && it.contentJson.isNotBlank())
                }) taint()
                if (humanInput) userInput(request.prompt, inputId)
            }
            val capture = OpenVikingRunCapture.create(
                context, scope, request.runId, inputId, request.prompt,
                initialSettings = runtime.settings, userOrigin = humanInput, history = request.history, screenOrImages = screenOrImages,
                attachments = if (humanInput && request.handoff?.source == AgentRuntimeWire.AGENT_UI_HANDOFF_SOURCE &&
                    request.assistantScreenContext.isBlank()) request.images else emptyList(),
            )
            return OpenVikingMemoryRun(request, scope, runtime, inputId.takeIf { humanInput }, provenance, capture)
        }
    }
}
