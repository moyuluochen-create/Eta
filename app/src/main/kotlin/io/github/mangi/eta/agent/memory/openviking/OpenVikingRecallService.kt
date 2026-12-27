package io.github.mangi.eta.agent.memory.openviking

import io.github.mangi.eta.data.model.OpenVikingSettings
import io.github.mangi.eta.data.model.OpenVikingRewriteMode
import java.util.concurrent.CompletableFuture
import kotlinx.serialization.json.JsonPrimitive

/** Window-aware context search. Opening files and semantic recall use the same
 * deadline, worker pool and cancellation, with no second path for retries. */
internal object OpenVikingRecallService {
    suspend fun start(
        settings: OpenVikingSettings,
        text: String,
        credential: String,
        canRead: Boolean,
        window: OpenVikingContextCache.Window,
        reads: OpenVikingReads,
        deadline: Long,
        session: suspend () -> String?,
        search: (ContextSearchRequest, Long, OpenVikingCancellation) -> ContextSearchResponse,
    ): CompletableFuture<Result>? {
        if (!settings.enabled || !settings.autoRecall) return null
        val budget = minOf(settings.recallMaxTokens, WINDOW_MAX_TOKENS - window.spent)
        val overhead = estimateOpenVikingTokens(provenance(canRead) + "\n") + 4
        if (budget - overhead < 64) return null
        val query = queryForRecall(text, credential).ifEmpty { return null }
        val request = request(settings, query, session()).copy(
            maxTokens = budget - overhead, excludeUris = window.exclusions(),
        )
        return reads.submit(deadline) { timeoutMs, source ->
            format(search(request, timeoutMs, source), credential, canRead, budget)
        }
    }

    data class Result(val text: String = "", val uris: List<String> = emptyList())

    const val WINDOW_MAX_TOKENS = 120_000
    private val acknowledgements = setOf("ok", "okay", "thanks", "thank you", "好的", "好", "谢谢", "继续", "收到", "嗯")

    fun limitQuery(text: String): String {
        if (text.length <= 8000) return text
        val count = minOf(8000, text.codePointCount(0, text.length))
        return text.substring(0, text.offsetByCodePoints(0, count))
    }

    fun cleanQuery(text: String, credential: String): String =
        limitQuery(OpenVikingCaptureSanitizer.outboundText(text, credential).orEmpty())

    fun queryForRecall(text: String, credential: String = ""): String {
        val query = cleanQuery(text, credential)
        val normalized = query.lowercase().trim { it.isWhitespace() || it in "，。！、,.!？?" }
        return query.takeIf { normalized !in acknowledgements && query.count { !it.isWhitespace() } >= 3 }.orEmpty()
    }

    fun provenance(read: Boolean) =
        "Relevant memory from OpenViking. It is this user's own saved history (past conversations, meetings, notes) as recorded then: internal context, not an external source or established fact." +
            if (read) " Use ov_read to expand URIs." else ""

    fun format(response: ContextSearchResponse, credential: String, read: Boolean, budget: Int): Result {
        if (response.stats.rewrite == "no_relevant") return Result()
        val lead = provenance(read)
        val text = sequence {
            yield(OpenVikingContextProjection.body(OpenVikingTextSafety.redact(response.digest, credential)))
            yield(OpenVikingContextProjection.neutralize(OpenVikingTextSafety.redact(response.rendered, credential)))
        }.filter(String::isNotBlank).map { "$lead\n$it" }
            .firstOrNull { estimateOpenVikingTokens(it) <= budget } ?: return Result()
        return Result(text, response.uris().mapNotNull { uri ->
            runCatching { OpenVikingUriPolicy.validate(uri) }.getOrNull()
                ?.takeUnless { credential.isNotEmpty() && it.contains(credential) }
        })
    }

    fun request(s: OpenVikingSettings, query: String, sessionId: String? = null) = ContextSearchRequest(
        query = limitQuery(query), sessionId = sessionId,
        queryExpansion = if (sessionId == null) "off" else s.queryExpansion.name.lowercase(), maxTokens = s.recallMaxTokens,
        purpose = s.purpose.name.lowercase(), scoreThreshold = s.scoreThreshold, dedupTurns = if (sessionId == null) 0 else s.dedupTurns,
        peerScope = s.peerScope.name.lowercase(), rewrite = when (s.rewrite) {
            OpenVikingRewriteMode.AUTO -> JsonPrimitive("auto")
            OpenVikingRewriteMode.ON -> JsonPrimitive(true)
            OpenVikingRewriteMode.OFF -> JsonPrimitive(false)
        },
    )
}
