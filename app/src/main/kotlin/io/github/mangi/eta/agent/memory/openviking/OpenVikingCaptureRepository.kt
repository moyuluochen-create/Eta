package io.github.mangi.eta.agent.memory.openviking

import androidx.room.withTransaction
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.OpenVikingCacheEntity
import io.github.mangi.eta.data.model.openVikingHash
import io.github.mangi.eta.data.repository.OpenVikingPayloadCipher
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class OpenVikingExplicitStore(
    val scope: String, val messageId: String, val text: String, val images: List<String> = emptyList(),
)

/** Durable, sanitized input ledger, independent of UI messages and transcript projection.
 * DRAFT records are never uploaded. A normal-completion transaction consumes them into outbox.
 * Receipts are independent of epoch so a retry after compaction cannot upload a source twice. */
internal class OpenVikingCaptureRepository(private val db: EtaDatabase, private val cipher: OpenVikingPayloadCipher,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Serializable internal data class Input(
        val messageId: String, val text: String, val images: List<String> = emptyList(), val receivedAt: Long? = null,
    ) {
        fun toMessage(role: String, actor: String, turn: String, receipt: String): AddMessageRequest {
            val parts = if (images.isEmpty()) null else buildList<OpenVikingMessagePart> {
                if (text.isNotBlank()) add(OpenVikingMessagePart("text", text = text))
                images.forEach { add(OpenVikingMessagePart("image_url", imageUrl = OpenVikingImageUrl(it))) }
            }
            return AddMessageRequest(
                role, text.takeIf { parts == null }, peerId = actor, turnId = turn,
                messageKind = if (role == "user") "user_query" else "assistant_step",
                sourceMessageIds = listOf(receipt), parts = parts,
                createdAt = receivedAt?.let { java.time.Instant.ofEpochMilli(it).toString() },
            )
        }
    }
    private val dao = db.openVikingDao()
    private val json = Json { ignoreUnknownKeys = true }
    private fun key(scope: String, run: String) = openVikingHash("$scope:$run")
    private fun aad(connection: String, kind: String, key: String) = "$connection:capture:$kind:$key:v1"

    suspend fun stage(connection: String, scope: String, run: String, inputs: List<Input>) {
        require(inputs.size <= 32)
        require(inputs.sumOf { it.images.size } <= OpenVikingImages.MAX_IMAGES)
        require(inputs.all { input ->
            input.messageId.isNotBlank() && input.images.all(OpenVikingImages::isBoundedJpeg) &&
                (OpenVikingCaptureSanitizer.clean(input.text) == input.text || input.text.isEmpty() && input.images.isNotEmpty())
        })
        val key = key(scope, run)
        val bytes = json.encodeToString(inputs).toByteArray(Charsets.UTF_8)
        require(bytes.size <= 768 * 1024)
        db.withTransaction {
            dao.deleteExpiredCaptureDrafts(connection, now())
            if (dao.cacheCount(connection, "capture_draft") >= 64 && dao.cache(connection, "capture_draft", key) == null) return@withTransaction
            dao.putCache(OpenVikingCacheEntity(connection, "capture_draft", key,
                cipher.encrypt(bytes, aad(connection, "draft", key)), now() + 24 * 60 * 60_000L))
        }
    }

    private fun receipt(scope: String, source: String) =
        openVikingHash("$scope:$source:v${OpenVikingCaptureSanitizer.VERSION}")

    private suspend fun markCaptured(connection: String, receipt: String) {
        dao.putCache(OpenVikingCacheEntity(connection, "capture_receipt", receipt,
            cipher.encrypt(byteArrayOf(1), aad(connection, "receipt", receipt)), Long.MAX_VALUE))
    }

    /** A dedicated explicit session can commit immediately. The same input must not
     * subsequently be re-enqueued by automatic capture or a retried tool call. */
    suspend fun enqueueExplicit(connection: String, source: OpenVikingExplicitStore, actor: String): Boolean =
        db.withTransaction {
            require(source.messageId.isNotBlank() && OpenVikingCaptureSanitizer.clean(source.text) == source.text)
            val receipt = receipt(source.scope, source.messageId)
            if (dao.cache(connection, "capture_receipt", receipt) != null) return@withTransaction false
            val id = "explicit:$receipt"
            val queued = OpenVikingOutboxRepository(db, cipher, now).enqueue(
                connection, "eta-explicit-stores", id, OpenVikingCaptureSanitizer.VERSION,
                Input(source.messageId, source.text, source.images, now()).toMessage("user", actor, id, receipt),
                estimateOpenVikingTokens(source.text), OpenVikingPriority.EXPLICIT,
            )
            markCaptured(connection, receipt)
            queued
        }

    suspend fun finish(connection: String, scope: String, run: String, epoch: Int, actor: String,
        assistant: String?, includeImages: Boolean = false,
    ): Int = db.withTransaction {
        val key = key(scope, run)
        val draft = dao.cache(connection, "capture_draft", key)?.takeIf { it.expiresAt > now() } ?: return@withTransaction 0
        val inputs = json.decodeFromString<List<Input>>(cipher.decrypt(draft.payloadCipher, aad(connection, "draft", key)).toString(Charsets.UTF_8))
        val outbox = OpenVikingOutboxRepository(db, cipher, now)
        var count = 0
        val messages = inputs.mapNotNull { input ->
            val eligible = if (includeImages) input else input.copy(images = emptyList())
            eligible.takeIf { it.text.isNotBlank() || it.images.isNotEmpty() }?.let { "user" to it }
        }.toMutableList()
        if (assistant != null && messages.isNotEmpty()) {
            require(OpenVikingCaptureSanitizer.clean(assistant, assistant = true) == assistant)
            messages += "assistant" to Input("assistant:${inputs.last().messageId}", assistant, receivedAt = now())
        }
        for ((role, input) in messages) {
            val source = input.messageId
            val receipt = receipt(scope, source)
            if (dao.cache(connection, "capture_receipt", receipt) != null) continue
            val turn = openVikingHash("$scope:${if (role == "assistant") inputs.last().messageId else source}")
            if (outbox.enqueue(connection, scope, source, OpenVikingCaptureSanitizer.VERSION,
                    input.toMessage(role, actor, turn, receipt),
                    estimateOpenVikingTokens(input.text) + 512 * input.images.size, epoch = epoch)) count++
            markCaptured(connection, receipt)
        }
        dao.deleteCache(connection, "capture_draft", key)
        count
    }

    suspend fun abort(connection: String, scope: String, run: String) = dao.deleteCache(connection, "capture_draft", key(scope, run))
}
