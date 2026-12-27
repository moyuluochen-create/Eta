package io.github.mangi.eta.agent.memory.openviking

import io.github.mangi.eta.agent.media.AgentModelImageEncoder
import io.github.mangi.eta.agent.media.ModelImageBudget
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import java.util.Base64

/** The UI has already materialized its attachments. Never resolve an arbitrary URI
 * from a prompt, transcript, tool, external handoff or automatic screen capture. */
internal object OpenVikingImages {
    const val MAX_IMAGES = 2
    private const val JPEG_PREFIX = "data:image/jpeg;base64,"
    private const val MAX_JPEG_BYTES = 72 * 1024
    private val budget = ModelImageBudget(MAX_JPEG_BYTES, maxPixels = 640L * 640, maxEdgePx = 640, initialQuality = 85)
    private val readBudget = ModelImageBudget(512 * 1024, maxPixels = 1280L * 1280, maxEdgePx = 1280, initialQuality = 88)

    fun attachments(images: List<AgentModelClient.ModelImage>, optedIn: Boolean): List<String> {
        if (!optedIn) return emptyList()
        return images.asSequence()
            .filter { it.source == "user_attach" && !it.preserveOriginal && it.reference.startsWith(JPEG_PREFIX) }
            .take(MAX_IMAGES)
            .mapNotNull { image ->
                if (image.reference.length > JPEG_PREFIX.length + (ModelImageBudget.STANDARD_MAX_BYTES + 2) / 3 * 4) {
                    return@mapNotNull null
                }
                try {
                    val bytes = Base64.getDecoder().decode(image.reference.substring(JPEG_PREFIX.length))
                    AgentModelImageEncoder.attachment(bytes, "openviking_attachment", "image/jpeg", budget)
                        ?.reference?.takeIf(::isBoundedJpeg)
                } catch (_: Exception) { null } // Keep eligible text when an image cannot be decoded.
            }.toList()
    }

    fun isBoundedJpeg(url: String): Boolean = url.startsWith(JPEG_PREFIX) &&
        url.length in (JPEG_PREFIX.length + 4)..(JPEG_PREFIX.length + MAX_JPEG_BYTES / 3 * 4) &&
        url.startsWith("/9j/", JPEG_PREFIX.length)

    fun forModel(bytes: ByteArray): AgentModelClient.ModelImage =
        AgentModelImageEncoder.attachment(bytes, "openviking_memory", "image/jpeg", readBudget)
            ?.takeIf { it.bytes <= readBudget.maxEncodedBytes }
            ?: throw OpenVikingApiException(OpenVikingErrorCode.BINARY_CONTENT)
}
