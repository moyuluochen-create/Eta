package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

/** The only choice for real-world long-term memory. Connection health never changes it. */
@Serializable
enum class MemoryBackend { OFF, LOCAL, OPENVIKING }

/**
 * Mind owns attention, reminders and briefs. Its optional MEMORY volume is a view of
 * the local file, so the model may access that volume only when both features allow it.
 * Direct, user-initiated file management stays separate from model access.
 */
internal data class MemoryPolicy(
    val backend: MemoryBackend,
    val mindEnabled: Boolean,
) {
    val local: Boolean get() = backend == MemoryBackend.LOCAL
    val openViking: Boolean get() = backend == MemoryBackend.OPENVIKING
    val mindMemory: Boolean get() = mindEnabled && local

    /** A running task may lose a permission, but never inherits a newly selected backend. */
    fun restrictedTo(current: MemoryPolicy) = MemoryPolicy(
        backend = if (backend == current.backend) backend else MemoryBackend.OFF,
        mindEnabled = mindEnabled && current.mindEnabled,
    )

    companion object {
        val NONE = MemoryPolicy(MemoryBackend.OFF, mindEnabled = false)
    }
}

/** Read together so UI projections cannot combine different settings generations. */
internal data class MemoryConfiguration(val policy: MemoryPolicy, val openViking: OpenVikingSettings)
