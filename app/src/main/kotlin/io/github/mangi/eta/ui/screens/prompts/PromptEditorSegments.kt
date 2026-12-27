package io.github.mangi.eta.ui.screens.prompts

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.agent.device.AgentDeviceProfile
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.memory.AgentMemoryContextBuilder
import io.github.mangi.eta.agent.memory.openviking.OpenVikingContextCache
import io.github.mangi.eta.agent.memory.openviking.OpenVikingOpening
import io.github.mangi.eta.agent.model.AgentProgressiveTools
import io.github.mangi.eta.agent.model.AgentPromptBuilder
import io.github.mangi.eta.agent.model.catalog.AgentOpenVikingToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolDirectory
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.prompt.SystemPromptDefault
import io.github.mangi.eta.agent.remote.RemoteDevices
import io.github.mangi.eta.agent.remote.RemoteToolCatalog
import io.github.mangi.eta.agent.runtime.AgentRuntimePolicy
import io.github.mangi.eta.agent.scheduler.ScheduledTaskToolCatalog
import io.github.mangi.eta.agent.skill.SkillCompatibilityChecker
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.subagent.AgentSubagentToolCatalog
import io.github.mangi.eta.agent.terminal.TerminalExecutionContext
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.RecipeRunSnapshot
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.MemoryConfiguration
import io.github.mangi.eta.data.model.selectedOrFirstModel
import io.github.mangi.eta.data.repository.AgentMemoryException
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.data.repository.AgentToolRecipeRepository
import io.github.mangi.eta.data.repository.OpenVikingCredentialState
import io.github.mangi.eta.data.repository.OpenVikingSecretStore
import io.github.mangi.eta.data.repository.OpenVikingSecretsUnavailable
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import org.json.JSONArray

/** A preview belongs only to this visible page and the current account and memory permissions. */
@Composable
internal fun rememberPromptEditorSegments(): List<SystemPromptDefault> {
    val context = LocalContext.current.applicationContext
    val root by RootAccess.state.collectAsStateWithLifecycle()
    var segments by remember(context, root.isGranted) { mutableStateOf<List<SystemPromptDefault>>(emptyList()) }
    PromptResumeEffect(context, root.isGranted) {
        try {
            SettingsDataStore.memoryConfigurationFlow().collectLatest { access ->
                segments = emptyList()
                segments = withContext(Dispatchers.IO) {
                    try {
                        loadEnvironment(context, access)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            }
        } finally {
            segments = emptyList()
        }
    }
    return segments
}

private suspend fun loadEnvironment(context: Context, access: MemoryConfiguration): List<SystemPromptDefault> {
    val permissions = AgentRuntimePolicy.permissions(Prefs.localAgentPreferences())
    val selection = ProviderRepository.settings()
    val selected = selection.selectedProviderId?.let { ProviderRepository.providerById(it) }
    val runtimeConfig = selected?.takeIf { it.isEnabled }?.let { provider ->
        provider.selectedOrFirstModel(selection.selectedModelId)?.let { model ->
            RuntimeConfigRepository.buildRuntimeConfig(provider, model)
        }
    }
    val config = (runtimeConfig ?: AgentModelClient.loadConfig()).copy(
        apiKey = "",
        customHeaders = emptyList(),
        customBody = emptyList(),
        extraBodyJson = "",
        terminalTools = permissions.terminalTools,
        browserTools = permissions.browserTools,
        deviceDirectTools = permissions.deviceDirectTools,
        deviceSensitiveReadTools = permissions.deviceSensitiveReadTools,
        deviceSensitiveActionTools = permissions.deviceSensitiveActionTools,
        subagentTools = permissions.subagentTools,
    )
    val capabilities = AgentToolCapabilities.capture(context)
    val (policy, openViking) = access
    val openVikingActive = policy.openViking && openViking.enabled &&
        runCatching { openViking.validate(); openViking.connectionId() }.getOrNull() != null &&
        OpenVikingSecretStore(context).credential(openViking.secretRevision) is OpenVikingCredentialState.Available
    val memoryContext = if (policy.local) {
        if (SettingsDataStore.memoryPolicy() != policy) return emptyList()
        try {
            AgentMemoryContextBuilder.build(AgentMemoryRepository.snapshot(readOnly = true), config.contextWindow)
        } catch (_: AgentMemoryException) {
            AgentMemoryContextBuilder.empty(config.contextWindow)
        }
    } else AgentMemoryContext.DISABLED
    val skillContext = SkillContext(
        installedSkills = SkillRuntime.createIndexService(context).listInstalledSkills(readOnly = true)
            .filter { SkillCompatibilityChecker.evaluate(it).available },
    )
    val mode = Prefs.toolLoadingMode()
    val progressiveEnabled = mode != Prefs.Keys.TOOL_LOADING_MODE_OFF
    val mcp = McpRunSnapshot.loadCached()
    val deferMcp = progressiveEnabled && Prefs.mcpToolExposureDeferred()
    val recipesEnabled = Prefs.isEnabled(Prefs.Keys.AGENT_SELF_AUTHOR_TOOLS)
    val recipes = if (recipesEnabled) RecipeRunSnapshot.load(
        AgentToolRecipeRepository.get(context), capabilities.rootAvailable,
    ) else RecipeRunSnapshot.EMPTY
    val directory = AgentToolDirectory.buildForRun(
        config = config,
        capabilities = capabilities,
        localMemoryEnabled = memoryContext.enabled,
        mindEnabled = policy.mindEnabled,
        openVikingTools = if (openVikingActive) AgentOpenVikingToolCatalog.allowedNames(openViking) else emptySet(),
        additionalTools = JSONArray().also { tools ->
            if (deferMcp) mcp.appendTools(tools, null) else mcp.appendModelTools(tools)
            if (config.subagentTools) AgentSubagentToolCatalog.appendSchemas(tools)
            ScheduledTaskToolCatalog.appendManageTool(tools)
            val devices = runCatching { RemoteDevices.all(context) }.getOrDefault(emptyList())
            RemoteToolCatalog.append(tools, RemoteToolCatalog.allowed(devices, config.terminalTools))
        },
        recipeGroupsDeferred = progressiveEnabled,
        recipesEnabled = recipesEnabled,
        recipeTools = JSONArray().also { recipes.appendTools(it, null) },
        memoryWritable = true,
    )
    val progressive = if (progressiveEnabled) AgentProgressiveTools(
        mode = mode,
        dynamicGroups = mcp.deferredGroups().takeIf { deferMcp }.orEmpty() + recipes.deferredGroups(),
        nativeGroups = emptySet(),
        initialOpened = emptySet(),
        liveRecipeSchema = if (recipesEnabled) recipes::schema else null,
    ) else null
    val publishedTools = progressive?.project(directory) ?: directory
    val openVikingTools = AgentToolDirectory.schemas(publishedTools).keys.intersect(AgentOpenVikingToolCatalog.names)
    val promptConnection = if (openVikingActive) openViking.connectionId() else null
    val openVikingPrompt = if (promptConnection != null) {
        val cache = OpenVikingContextCache(EtaDatabase.get(context), OpenVikingSecretStore(context))
        try {
            OpenVikingOpening.SystemPrompt(
                soul = cache.cachedPromptFile(promptConnection, OpenVikingOpening.PromptFile.SOUL).orEmpty(),
                identity = cache.cachedPromptFile(promptConnection, OpenVikingOpening.PromptFile.IDENTITY).orEmpty(),
            )
        } catch (_: OpenVikingSecretsUnavailable) {
            OpenVikingOpening.SystemPrompt()
        }
    } else OpenVikingOpening.SystemPrompt()

    val prefix = AgentPromptBuilder.snapshotPrompt(
        config = config,
        skillContext = skillContext,
        memoryContext = memoryContext,
        rootAvailable = capabilities.rootAvailable,
        executionContext = if (config.terminalTools) TerminalExecutionContext.capture(context) else null,
        deviceProfile = AgentDeviceProfile.current(),
        visibleToolNames = AgentToolDirectory.schemas(publishedTools).keys,
        deferredToolIndex = progressive?.indexMessage(),
        openVikingPrompt = openVikingPrompt,
    )
    return AgentPromptBuilder.editableSegments(
        config = config,
        localMemoryEnabled = memoryContext.enabled,
        rootAvailable = capabilities.rootAvailable,
        openVikingEnabled = openVikingActive,
        openVikingToolNames = openVikingTools,
        prefix = prefix,
    )
}
