package io.github.mangi.eta.agent.memory

import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.core.AppStrings

/**
 * A request may have been built before a retry delay or before a child acquired a slot.
 * Its frozen prefix, tool results and expanded references cannot be safely edited in place.
 * Check again at the provider boundary, including compaction and transport retries.
 */
internal class MemoryBoundProvider(
    private val delegate: AgentProviderClient,
    private val stillAllowed: () -> Boolean,
) : AgentProviderClient by delegate {
    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        if (!stillAllowed()) throw AgentModelFailure(
            code = "MEMORY_ACCESS_CHANGED",
            retryable = false,
            message = AppStrings.get(R.string.memory_access_changed, "记忆权限已变更。请重新发送消息以使用当前设置。"),
        )
        return delegate.complete(request, runController, onEvent)
    }
}
