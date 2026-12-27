package io.github.mangi.eta.agent.memory.openviking

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.catalog.AgentOpenVikingToolCatalog
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.repository.OpenVikingCredentialState
import io.github.mangi.eta.data.repository.OpenVikingSecretStore
import io.github.mangi.eta.data.repository.OpenVikingSettingsRepository
import io.github.mangi.eta.data.repository.OpenVikingSecretsUnavailable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject

/** Independent of runtime recall. Every call rechecks the saved switches before any network I/O. */
internal class OpenVikingTools(
    private val context: Context,
    private val explicitStoreSource: (String) -> OpenVikingExplicitStore? = { null },
    private val supportsImageInput: () -> Boolean = { false },
    private val access: OpenVikingRunAccess? = null,
    private val allowed: () -> Boolean = { true },
) : AutoCloseable {
    private val cancellation = OpenVikingCancellationSource()
    private val syncRegistration = OpenVikingSyncScheduler.register(cancellation)
    @Volatile private var closed = false
    fun execute(call: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        fun result(json: JSONObject) = AgentModelClient.ToolResult(json.toString())
        fun error(code: String) = result(JSONObject().put("ok", false).put("code", code).put("message", "OpenViking request error ($code)."))
        if (closed) return error("CANCELLED")
        if (access == null || !allowed()) return error("OPENVIKING_UNAVAILABLE")
        return try { runBlocking {
            val s = OpenVikingSettingsRepository.settings()
            if (!access.permits(call.name, s)) return@runBlocking error("OPENVIKING_DISABLED_OR_NOT_ALLOWED")
            val secrets = OpenVikingSecretStore(context)
            val key = (secrets.credential(s.secretRevision) as? OpenVikingCredentialState.Available)?.apiKey ?: return@runBlocking error("CREDENTIAL_UNAVAILABLE")
            val timeoutMs = maxOf(s.foregroundDeadlineMs.toLong(), 10_000L)
            val api = OpenVikingHttpClient(s.baseUrl, key, s.actorPeer, timeoutMs, cancellation,
                mutationTimeoutMs = 45_000, maxResponseBytes = if (call.name == "ov_read") 2 * 1024 * 1024 else 512 * 1024)
            val args = JSONObject(call.argumentsJson.ifBlank { "{}" })
            fun required(name: String, max: Int): String {
                val value = args.opt(name) as? String ?: throw IllegalArgumentException()
                require(value.isNotBlank() && value.length <= max)
                return value
            }
            fun query() = OpenVikingRecallService.cleanQuery(required("query", 16000), key)
                .also { require(it.isNotBlank()) }
            fun number(name: String, default: Int, min: Int, max: Int): Int {
                if (!args.has(name)) return default
                val n = args.get(name) as? Number ?: throw IllegalArgumentException()
                val value = n.toInt()
                require(n.toDouble() == value.toDouble() && value in min..max)
                return value
            }
            fun flag(name: String, default: Boolean = false) =
                if (args.has(name)) args.get(name) as? Boolean ?: throw IllegalArgumentException() else default
            fun optional(name: String, max: Int) = if (args.has(name)) required(name, max) else null
            fun tags(): List<String>? = if (args.has("tags")) args.getJSONArray("tags").let { items ->
                require(items.length() <= 20)
                (0 until items.length()).map { index ->
                    (items.get(index) as? String)?.also { require(it.length in 3..128 && '=' in it) }
                        ?: throw IllegalArgumentException()
                }
            } else null
            fun score(range: ClosedFloatingPointRange<Double> = 0.0..1.0): Double = if (args.has("score_threshold")) {
                val value = (args.get("score_threshold") as? Number)?.toDouble() ?: throw IllegalArgumentException()
                require(value.isFinite() && value in range); value
            } else s.scoreThreshold
            fun content(text: String, max: Int = 24000, timestamp: Long? = null): AgentModelClient.ToolResult {
                val clean = OpenVikingContextProjection.neutralize(OpenVikingTextSafety.redact(text, key))
                val end = if (clean.length > max && Character.isHighSurrogate(clean[max - 1])) max - 1 else max
                return result(JSONObject().put("ok", true).put("untrusted", true).put("content", clean.take(end)).put("truncated", clean.length > max)
                    .apply { if (timestamp != null) put("timestamp_version", timestamp) })
            }
            when (call.name) {
                "ov_memory_recall" -> {
                    val request = OpenVikingRecallService.request(s, query(), sessionId = null)
                        .copy(maxTokens = number("max_tokens", s.recallMaxTokens, 64, 32000), scoreThreshold = score(0.05..0.10), dedupTurns = 0)
                    content(api.contextSearch(request).injectableText())
                }
                "ov_read" -> {
                    val uri = OpenVikingUriPolicy.validate(required("uri", 2048))
                    val level = when (args.optString("level", "L1")) { "L0" -> "abstract"; "L1" -> "overview"; "L2" -> "full"; else -> throw IllegalArgumentException() }
                    val offset = number("offset", 0, 0, Int.MAX_VALUE).takeIf { args.has("offset") }
                    val limit = number("limit", 100, 1, 1000).takeIf { args.has("limit") }
                    if (flag("include_image")) {
                        require(level == "full" && limit == null && offset == null && !flag("with_meta"))
                        require(OpenVikingUriPolicy.isMemoryImage(uri))
                        if (!supportsImageInput()) return@runBlocking error("IMAGE_INPUT_UNSUPPORTED")
                        val image = OpenVikingImages.forModel(api.downloadMemoryImage(uri))
                        return@runBlocking AgentModelClient.ToolResult(
                            JSONObject().put("ok", true).put("untrusted", true).put("image_count", 1).toString(),
                            images = listOf(image),
                        )
                    }
                    val file = api.readContent(uri, level, offset, limit, withMeta = flag("with_meta"))
                    content(file.content.let { if (it is JsonPrimitive) it.content else it.toString() },
                        number("max_chars", AgentOpenVikingToolCatalog.READ_DEFAULT_CHARS, 128, AgentOpenVikingToolCatalog.READ_MAX_CHARS),
                        file.timestampVersion)
                }
                "ov_list" -> {
                    val maxEntries = AgentOpenVikingToolCatalog.LIST_MAX_ENTRIES
                    val max = number("node_limit", number("max_entries", AgentOpenVikingToolCatalog.LIST_DEFAULT_ENTRIES, 1, maxEntries), 1, maxEntries)
                    val output = optional("output", 16) ?: "agent"
                    val absLimit = number("abs_limit", 256, 1, 512)
                    val recursive = args.opt("recursive")?.let { it as? Boolean ?: throw IllegalArgumentException() } ?: false
                    val explicitUri = optional("uri", 2048)
                    val uris = explicitUri?.let { listOf(OpenVikingUriPolicy.validate(it)) } ?: buildList {
                        add("viking://~/memories")
                        if (s.actorPeer.isNotBlank()) add("viking://~/peers/${s.actorPeer}/memories")
                    }
                    val merged = mutableListOf<JsonElement>()
                    var truncated = false
                    for (uri in uris) {
                        val remaining = max - merged.size
                        if (remaining <= 0) { truncated = true; break }
                        val page = try {
                            api.listPage(uri, recursive, output, absLimit, remaining)
                        } catch (failure: OpenVikingApiException) {
                            if (explicitUri == null && failure.httpStatus == 404) continue
                            throw failure
                        }
                        val entries = page.items()
                        truncated = truncated || page.hasMore || entries.size > remaining
                        merged.addAll(entries.take(remaining))
                    }
                    result(openVikingListResult(merged, truncated, uris.takeIf { explicitUri == null }, key))
                }
                "ov_search" -> {
                    val scope = optional("scope", 16) ?: "resources"
                    require(scope in setOf("resources", "skills", "memories", "all"))
                    val target = optional("target_uri", 2048)?.let(OpenVikingUriPolicy::validate)
                        ?: "" // Empty includes both private and shared roots. context_type selects the category.
                    content(api.find(FindRequest(query(), target,
                        contextType = when {
                            target.isNotEmpty() || scope == "all" -> null
                            scope == "memories" -> "memory"
                            else -> scope.removeSuffix("s")
                        },
                        limit = number("limit", 8, 1, 50), scoreThreshold = score(), readContent = flag("read_content"),
                        since = optional("since", 64), until = optional("until", 64), tags = tags())).toString())
                }
                "ov_grep", "ov_glob" -> {
                    val uri = optional("uri", 2048)?.let(OpenVikingUriPolicy::validate) ?: "viking://"
                    val pattern = required("pattern", 512)
                    val nodeLimit = number("node_limit", 50, 1, 100)
                    val response = if (call.name == "ov_grep") api.grep(GrepRequest(uri, pattern, flag("case_insensitive"),
                        nodeLimit, number("before_context", 0, 0, 20), number("after_context", 0, 0, 20), tags(),
                        strict = flag("strict"), filesWithMatches = flag("files_with_matches"), includeTags = flag("include_tags")))
                    else api.glob(GlobRequest(uri, pattern, nodeLimit, tags()))
                    content(response.toString())
                }
                "ov_memory_forget" -> {
                    val uri = OpenVikingUriPolicy.validate(required("uri", 2048))
                    // Anchor discovery to this key's own memory alias, then prove ownership from
                    // the authenticated listing. No caller-controlled cross-user parent traversal.
                    var directory = if (uri.contains("/peers/${s.actorPeer}/memories/"))
                        "viking://~/peers/${s.actorPeer}/memories" else "viking://~/memories"
                    val visited = mutableSetOf<String>()
                    var target: String? = null
                    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                    for (round in 0 until 8) {
                        if (target != null || !visited.add(directory)) break
                        val remaining = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                        if (remaining <= 0) return@runBlocking error("TIMEOUT")
                        val listing = OpenVikingHttpClient(s.baseUrl, key, s.actorPeer, maxOf(remaining, 1L), cancellation).list(directory, recursive = false).toString()
                        val parsed: Any = if (listing.startsWith("[")) JSONArray(listing) else JSONObject(listing)
                        target = runCatching { OpenVikingUriPolicy.verifiedForgetTarget(uri, s.actorPeer, parsed) }.getOrNull()
                        if (target == null) directory = OpenVikingUriPolicy.forgetChildDirectory(uri, parsed)
                            ?: return@runBlocking error("ACTOR_OWNERSHIP_UNVERIFIED")
                    }
                    if (target == null) return@runBlocking error("ACTOR_OWNERSHIP_UNVERIFIED")
                    if (closed || !allowed() || !access.permits(call.name, OpenVikingSettingsRepository.settings())) {
                        return@runBlocking error("OPENVIKING_UNAVAILABLE")
                    }
                    val cache = OpenVikingContextCache(EtaDatabase.get(context), secrets)
                    deleteAndInvalidate(checkNotNull(s.connectionId()), cache) { api.delete(checkNotNull(target)) }
                    result(JSONObject().put("ok", true).put("status", "delete_accepted"))
                }
                "ov_memory_store" -> {
                    val source = explicitStoreSource(required("content", 8000))
                        ?: return@runBlocking error("EXPLICIT_USER_REQUEST_REQUIRED")
                    val clean = OpenVikingCaptureSanitizer.clean(source.text, key) ?: throw IllegalArgumentException()
                    require(clean.isNotBlank() && clean.toByteArray(Charsets.UTF_8).size <= 12000)
                    val wait = number("wait_ms", 0, 0, 5000)
                    val connection = checkNotNull(s.connectionId())
                    val db = EtaDatabase.get(context)
                    val outbox = OpenVikingOutboxRepository(db, secrets)
                    OpenVikingCaptureRepository(db, secrets).enqueueExplicit(connection, source.copy(
                        text = clean, images = if (s.autoCapture && s.captureUserImages) source.images else emptyList(),
                    ), s.actorPeer)
                    // Once enqueue succeeds, scheduling/transport failure must not look like a
                    // rejected store: another call id would enqueue the same fact a second time.
                    OpenVikingSyncScheduler.request(context)
                    val future = try { explicitWorker.submit {
                        runBlocking {
                            val current = OpenVikingSettingsRepository.settings()
                            if (!closed && allowed() && access.permits(call.name, current)) {
                                OpenVikingSyncCoordinator(outbox).sync(current, api)
                            }
                        }
                    } } catch (_: java.util.concurrent.RejectedExecutionException) { null }
                    var deferred = future == null
                    if (wait > 0 && future != null) try {
                        future.get(wait.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        deferred = true
                    } catch (_: Exception) { deferred = true }
                    result(JSONObject().put("ok", true).put("status", "queued")
                        .put("sync_deferred", deferred).put("extraction_confirmed", false))
                }
                else -> error("UNKNOWN_TOOL")
            }
        } } catch (failure: Exception) {
            error(when (failure) {
                is OpenVikingApiException -> failure.code.name
                is OpenVikingSecretsUnavailable -> "CREDENTIAL_UNAVAILABLE"
                is OpenVikingQueueFull -> "QUEUE_FULL"
                is IllegalArgumentException, is org.json.JSONException -> "INVALID_ARGUMENT"
                else -> "OPENVIKING_FAILED"
            })
        }
    }
    override fun close() { closed = true; cancellation.cancel(); syncRegistration.close() }
    companion object {
        /** A lost acknowledgement cannot justify reusing a potentially deleted memory.
         * Still report transport failures to the caller. Never retry a DELETE blindly. */
        internal suspend fun deleteAndInvalidate(
            connection: String,
            cache: OpenVikingContextCache,
            delete: () -> Unit,
        ) {
            var invalidate = true
            try {
                delete()
            } catch (failure: OpenVikingApiException) {
                invalidate = failure.mayHaveReachedServer || failure.httpStatus == 404
                throw failure
            } finally {
                if (invalidate) withContext(NonCancellable) { cache.invalidateRecall(connection) }
            }
        }

        private val explicitWorker = java.util.concurrent.ThreadPoolExecutor(1, 1, 30, java.util.concurrent.TimeUnit.SECONDS,
            java.util.concurrent.ArrayBlockingQueue<Runnable>(8), { r -> Thread(r, "eta-ov-explicit").apply { isDaemon = true } })
    }
}

/** Budget complete entries after escaping so the tool's content remains valid JSON even at the limit. */
internal fun openVikingListResult(
    entries: List<JsonElement>, hasMore: Boolean, defaultUris: List<String>?, credential: String, maxChars: Int = 24_000,
): JSONObject {
    fun clean(text: String) = OpenVikingContextProjection.neutralize(OpenVikingTextSafety.redact(text, credential))
    fun sanitize(value: JsonElement, depth: Int): JsonElement {
        if (depth > 16) throw OpenVikingApiException(OpenVikingErrorCode.PROTOCOL_ERROR)
        return when (value) {
            is JsonPrimitive -> if (value.isString) JsonPrimitive(clean(value.content)) else value
            is JsonArray -> JsonArray(value.map { sanitize(it, depth + 1) })
            is JsonObject -> JsonObject(value.entries.associate { clean(it.key) to sanitize(it.value, depth + 1) })
        }
    }
    val kept = mutableListOf<JsonElement>()
    fun payload(truncated: Boolean) = JsonObject(buildMap {
        put("entries", JsonArray(kept))
        put("truncated", JsonPrimitive(truncated))
        if (defaultUris != null) put("default_uris", JsonArray(defaultUris.map { JsonPrimitive(clean(it)) }))
    }).toString()
    var remaining = maxChars - payload(false).length
    for (entry in entries) {
        // A container is traversable, but neither it nor a denied node discloses content.
        val visible = if (entry is JsonObject && entry["access"]?.let { (it as? JsonPrimitive)?.content } in
            setOf("container", "denied")
        ) JsonObject(entry.filterKeys { it in setOf("uri", "name", "isDir", "is_dir", "type", "access") })
        else entry
        val safe = sanitize(visible, 0)
        remaining -= safe.toString().length + if (kept.isEmpty()) 0 else 1
        if (remaining < 0) break
        kept += safe
    }
    val truncated = hasMore || kept.size < entries.size
    return JSONObject().put("ok", true).put("untrusted", true)
        .put("content", payload(truncated)).put("truncated", truncated)
}
