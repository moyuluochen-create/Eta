package io.github.mangi.eta.agent.memory

import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelFailure
import io.github.mangi.eta.agent.model.provider.AgentModelRetry
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.EndpointKind
import io.github.mangi.eta.agent.model.provider.ProviderCapabilities
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.MemoryBackend
import io.github.mangi.eta.data.model.MemoryPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class MemoryBoundProviderTest {
    @Test fun staleMemoryCannotBeResentDuringRetryCompactionOrChildStartup() {
        var sent = 0
        val delegate = object : AgentProviderClient {
            override val id = "test"
            override val capabilities = ProviderCapabilities(EndpointKind.CHAT_COMPLETIONS)
            override fun complete(
                request: ProviderRequest,
                runController: AgentRunController,
                onEvent: (ProviderEvent) -> Unit,
            ): ProviderResponse {
                sent++
                throw AgentModelFailure.incompleteStream("retry")
            }
        }
        val request = ProviderRequest(
            config = AgentModelClient.ModelConfig(baseUrl = "https://test.invalid", apiKey = "test", model = "test", systemPrompt = ""),
            messages = listOf(AgentMessage.System("private memory")),
        )
        val initial = MemoryPolicy(MemoryBackend.LOCAL, mindEnabled = true)
        var current = initial
        val provider = MemoryBoundProvider(delegate) { initial.restrictedTo(current) == initial }
        val controller = AgentRunController()
        val retry = AgentModelRetry { _, _ -> current = MemoryPolicy(MemoryBackend.OPENVIKING, true) }
        val failure = assertThrows(AgentModelFailure::class.java) {
            retry.complete(1, request, provider, controller, {}, { _, _ -> }, {})
        }
        assertEquals("MEMORY_ACCESS_CHANGED", failure.code)
        assertFalse(failure.retryable)
        current = initial.copy(mindEnabled = false)
        for (purpose in listOf(ProviderRequestPurpose.CHAT, ProviderRequestPurpose.COMPACTION)) {
            assertEquals("MEMORY_ACCESS_CHANGED", assertThrows(AgentModelFailure::class.java) {
                provider.complete(request.copy(purpose = purpose), controller)
            }.code)
        }
        assertEquals(1, sent)
    }
}
