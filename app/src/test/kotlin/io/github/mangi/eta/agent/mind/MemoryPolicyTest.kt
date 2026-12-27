package io.github.mangi.eta.agent.mind

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.mangi.eta.agent.memory.AgentMemoryContext
import io.github.mangi.eta.agent.memory.AgentMemoryContextBuilder
import io.github.mangi.eta.agent.model.AgentPromptBuilder
import io.github.mangi.eta.agent.model.catalog.AgentMindToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentOpenVikingToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentToolDirectory
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.skill.SkillContext
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.mind.MindVaultRepository
import io.github.mangi.eta.data.mind.MindVolume
import io.github.mangi.eta.data.mind.MindWriteResult
import io.github.mangi.eta.data.model.MemoryBackend
import io.github.mangi.eta.data.model.MemoryPolicy
import io.github.mangi.eta.data.repository.AgentMemoryRepository
import io.github.mangi.eta.ui.model.AgentMemoryUiState
import io.github.mangi.eta.ui.state.AgentMemoryStore
import io.github.mangi.eta.ui.state.composer.ComposerQueryContext
import io.github.mangi.eta.ui.state.composer.MindVaultReferenceProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MemoryPolicyTest {
    private lateinit var context: Context
    private val secret = "private-local-sentinel"
    private val original = "# 核心记忆\n- $secret"

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        AgentMemoryRepository.init(context)
        AgentMemoryRepository.replaceAll(original)
    }

    @After fun cleanUp() {
        AgentMemoryRepository.replaceAll("")
        File(context.filesDir, "mind").deleteRecursively()
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
    }

    @Test fun bothLegacyFlagsAreReadTogetherAndFailureNeverSelectsLocal() {
        val old = booleanPreferencesKey("memory_enabled")
        val selection = stringPreferencesKey("memory_backend")
        val config = stringPreferencesKey("openviking_settings_v1")
        with(SettingsDataStore) {
            val prefs = mutablePreferencesOf()
            assertEquals(MemoryBackend.LOCAL, prefs.memoryBackend())
            for (master in listOf(false, true)) for (remote in listOf(false, true)) {
                prefs[old] = master
                prefs[config] = """{"enabled":$remote,"scoreThreshold":0.35,"baseUrl":"https://invalid.example"}"""
                val expected = when {
                    !master -> MemoryBackend.OFF
                    remote -> MemoryBackend.OPENVIKING
                    else -> MemoryBackend.LOCAL
                }
                assertEquals(expected, prefs.memoryBackend())
                assertEquals(expected == MemoryBackend.OPENVIKING, prefs.openVikingSettings().enabled)
                assertEquals(0.10, prefs.openVikingSettings().scoreThreshold, 0.0)
            }
            prefs[config] = "malformed"
            assertEquals(MemoryBackend.OFF, prefs.memoryBackend())
            prefs[selection] = "unknown"
            assertEquals(MemoryBackend.OFF, prefs.memoryBackend())
            prefs[selection] = MemoryBackend.OPENVIKING.name
            assertTrue(prefs.openVikingSettings().enabled)
            assertTrue(AgentOpenVikingToolCatalog.allowedNames(prefs.openVikingSettings()).isEmpty())
            assertFalse(MemoryPolicy(prefs.memoryBackend(), true).local)
        }
    }

    @Test fun invalidMindConfigurationDoesNotEnableBackgroundOrForegroundFeatures() {
        val key = stringPreferencesKey("mind_settings_v1")
        with(SettingsDataStore) {
            val prefs = mutablePreferencesOf(key to "bad config")
            assertFalse(prefs.mindSettingsSnapshot().enabled)
            prefs[key] = """{"enabled":true}"""
            assertTrue(prefs.mindSettingsSnapshot().enabled)
            prefs[key] = """{"enabled":false}"""
            assertFalse(prefs.mindSettingsSnapshot().enabled)
        }
    }

    @Test fun backendAndMindMatrixControlsSchemasPromptsAndComposerReferences() = runBlocking {
        for (backend in MemoryBackend.entries) for (mind in listOf(false, true)) {
            val policy = MemoryPolicy(backend, mind)
            val local = backend == MemoryBackend.LOCAL
            val remote = backend == MemoryBackend.OPENVIKING
            val tools = AgentToolCatalog.build(
                terminalTools = false, browserTools = false, memoryTools = policy.local, mindTools = policy.mindEnabled,
                openVikingTools = if (policy.openViking) AgentOpenVikingToolCatalog.names else emptySet(),
            )
            val schemas = AgentToolDirectory.schemas(tools)
            for (name in listOf("memory_get", "memory_write")) assertEquals(local, name in schemas)
            for (name in AgentOpenVikingToolCatalog.names) assertEquals(remote, name in schemas)
            for (name in AgentMindToolCatalog.names) assertEquals(mind, name in schemas)
            if (mind) for (name in listOf(AgentMindToolCatalog.READ, AgentMindToolCatalog.UPDATE)) {
                val schema = schemas.getValue(name).getJSONObject("function")
                val volumes = schema.getJSONObject("parameters").getJSONObject("properties").getJSONObject("volume")
                assertEquals(local, volumes.getJSONArray("enum").toString().contains("\"memory\""))
                assertEquals(local, schema.toString().contains("MEMORY.md"))
            }
            val memory = if (local) AgentMemoryContextBuilder.build(AgentMemoryRepository.snapshot(), null)
                else AgentMemoryContext.DISABLED
            val prompt = AgentPromptBuilder.buildSystemMessages(
                config = AgentModelClient.ModelConfig(baseUrl = "https://test.invalid", apiKey = "test", model = "test", systemPrompt = ""),
                skillContext = SkillContext.EMPTY, memoryContext = memory, rootAvailable = false,
                visibleToolNames = schemas.keys, openVikingEnabled = remote,
                openVikingToolNames = schemas.keys.intersect(AgentOpenVikingToolCatalog.names),
            ).joinToString("\n") { it.content }
            assertEquals(local, secret in prompt)
            assertEquals(local, "memory_get" in prompt)
            assertEquals(mind, "mind_read" in prompt)
            assertEquals(mind, "RAPPORT.md" in prompt)
            val provider = MindVaultReferenceProvider(policy = { policy }) {
                check(mind) { "Must not read brief metadata while Mind is disabled" }
                emptyList()
            }
            val suggestions = provider.suggest("", ComposerQueryContext()).map { it.item.id }
            assertEquals(local && mind, "mind:memory:" in suggestions)
            assertEquals(mind, "mind:focus:" in suggestions)
            assertEquals(mind, "mind:rapport:" in suggestions)
            for (next in MemoryBackend.entries) {
                val reduced = policy.restrictedTo(MemoryPolicy(next, true))
                assertEquals(if (backend == next) backend else MemoryBackend.OFF, reduced.backend)
                assertEquals(mind, reduced.mindEnabled)
                assertFalse(policy.restrictedTo(MemoryPolicy(next, false)).mindEnabled)
            }
        }
    }

    @Test fun disabledOrReadOnlyToolsAreAbsentFromSchemasAndPrompts() {
        val localTools = setOf("memory_get", "memory_write")
        val snapshot = AgentMemoryContextBuilder.build(AgentMemoryRepository.snapshot(), null)
        for (remote in listOf(false, true)) {
            val ovTools = if (remote) AgentOpenVikingToolCatalog.names else emptySet()
            val names = AgentMindToolCatalog.names + if (remote) ovTools else localTools
            for (disabled in names.map { setOf(it) } + listOf(emptySet())) {
                val readOnly = disabled.isEmpty()
                val removed = if (readOnly) AgentMindToolCatalog.writeNames + AgentOpenVikingToolCatalog.writes + "memory_write"
                    else disabled
                val tools = AgentToolCatalog.build(
                    terminalTools = false, browserTools = false, memoryTools = !remote, mindTools = true,
                    memoryWritable = !readOnly, disabledTools = disabled, openVikingTools = ovTools,
                )
                val schemas = AgentToolDirectory.schemas(tools)
                val prompt = AgentPromptBuilder.buildSystemMessages(
                    config = AgentModelClient.ModelConfig(baseUrl = "https://test.invalid", apiKey = "test", model = "test", systemPrompt = ""),
                    skillContext = SkillContext.EMPTY, memoryContext = if (remote) AgentMemoryContext.DISABLED else snapshot,
                    rootAvailable = false, visibleToolNames = schemas.keys, openVikingEnabled = remote,
                    openVikingToolNames = schemas.keys.intersect(ovTools),
                ).joinToString("\n") { it.content }
                assertEquals(names - removed, schemas.keys.intersect(names))
                for (tool in names) {
                    assertEquals(tool, tool !in removed, tool in prompt)
                    if (tool in removed) assertFalse(tool, tool in tools.toString())
                }
            }
        }
    }

    @Test fun previewReadsBothMemoryOptionsFromOnePreferencesSnapshot() = runBlocking {
        SettingsDataStore.init(context)
        val before = SettingsDataStore.memoryConfigurationFlow().first()
        try {
            for (backend in MemoryBackend.entries) for (mind in listOf(false, true)) {
                SettingsDataStore.setMemoryBackend(backend)
                SettingsDataStore.setMindEnabled(mind)
                val config = SettingsDataStore.memoryConfigurationFlow().first()
                assertEquals(MemoryPolicy(backend, mind), config.policy)
                assertEquals(backend == MemoryBackend.OPENVIKING, config.openViking.enabled)
            }
        } finally {
            SettingsDataStore.setMindEnabled(before.policy.mindEnabled)
            SettingsDataStore.setMemoryBackend(before.policy.backend)
        }
    }

    @Test fun onlyManualFileManagementMayLoadInactiveLocalMemory() {
        for (backend in MemoryBackend.entries) {
            for (volume in listOf(null, MindVolume.FOCUS, MindVolume.RAPPORT, MindVolume.MEMORY)) {
                val refresh = AgentMemoryStore.volumesToRefresh(backend, volume)
                assertEquals(backend == MemoryBackend.LOCAL || volume == MindVolume.MEMORY, MindVolume.MEMORY in refresh)
                assertTrue(MindVolume.FOCUS in refresh && MindVolume.RAPPORT in refresh)
            }
        }
    }

    @Test fun staleMindCallsRespectEveryAliasAllUpdatesAndCascadeForget() {
        var policy = MemoryPolicy(MemoryBackend.LOCAL, true)
        val tools = MindToolsExecutor(context, { policy }, writable = true)
        fun call(name: String, args: JSONObject) = JSONObject(tools.execute(name, args))
        for (backend in listOf(MemoryBackend.LOCAL, MemoryBackend.OFF, MemoryBackend.OPENVIKING)) {
            policy = MemoryPolicy(backend, true)
            for (volume in listOf("memory", " MEMORY.MD ", "MeMoRy.md")) {
                val args = JSONObject().put("volume", volume)
                val result = call(AgentMindToolCatalog.READ, args)
                assertEquals(policy.local, result.getBoolean("ok"))
                assertEquals(policy.local, secret in result.toString())
                if (!policy.local) {
                    args.put("action", "add").put("content", "forbidden")
                    assertEquals("LOCAL_MEMORY_DISABLED", call(AgentMindToolCatalog.UPDATE, args).getString("code"))
                }
            }
            val all = call(AgentMindToolCatalog.READ, JSONObject().put("volume", "all")).getJSONObject("volumes")
            assertEquals(policy.local, all.has("memory"))
            assertTrue(all.has("focus") && all.has("rapport"))
            if (!policy.local) {
                val outcome = call(AgentMindToolCatalog.FORGET, JSONObject().put("query", secret))
                assertEquals(0, outcome.getInt("removed_memory_items"))
                assertEquals(original, AgentMemoryRepository.snapshot().content)
            }
            policy = policy.copy(mindEnabled = false)
            for (name in AgentMindToolCatalog.names) assertEquals("MIND_DISABLED", call(name, JSONObject()).getString("code"))
        }
    }

    @Test fun briefDeletionNeverMatchesByTitleAndNonLatinSlugsRemainStable() = runBlocking {
        val first = MindVaultRepository.sanitizeBriefSlug("北京行程")
        val second = MindVaultRepository.sanitizeBriefSlug("上海行程")
        assertTrue(first != second)
        assertEquals(first, MindVaultRepository.sanitizeBriefSlug(" 北京行程 "))
        val title = "# $secret"
        for (slug in listOf(first, second)) MindVaultRepository.writeBrief(context, slug, title, topicKey = "same-topic")
        val outcome = MindVaultRepository.cascadeForget(context, briefSlug = first)
        assertEquals(1, outcome.deletedBriefs)
        assertEquals(null, MindVaultRepository.readBrief(context, first))
        assertEquals(title, MindVaultRepository.readBrief(context, second)?.content)
        assertEquals(original, AgentMemoryRepository.snapshot().content)
    }

    @Test fun staleManualDeletionLeavesAllRelatedEntriesIntactAndDormantEditsAreLocalOnly() = runBlocking {
        val volume = MindVolume.MEMORY
        val initial = MindVaultRepository.snapshot(context, volume)
        val item = AgentMemoryStore.projectVolumeState(initial).sections.flatMap { it.items }.single { secret in it.text }
        val title = "# $secret"
        MindVaultRepository.writeBrief(context, "related", title)
        val next = "$original\n- duplicate: $secret"
        AgentMemoryRepository.replaceAll(next)
        val stale = AgentMemoryStore.forgetItemIfCurrent(context, volume, item, initial.revision, includeLocalMemory = true)
        assertTrue(stale is MindWriteResult.Conflict)
        assertEquals(next, AgentMemoryRepository.snapshot().content)
        assertEquals(title, MindVaultRepository.readBrief(context, "related")?.content)

        val current = MindVaultRepository.snapshot(context, volume)
        val exact = AgentMemoryStore.forgetItemIfCurrent(context, volume, item, current.revision, includeLocalMemory = false)
        assertTrue(exact is MindWriteResult.Success)
        assertTrue("duplicate: $secret" in AgentMemoryRepository.snapshot().content)
        assertEquals(title, MindVaultRepository.readBrief(context, "related")?.content)
    }

    @Test fun refreshingDuringAnEditRequiresResolvingChangesToTheOriginalRevision() {
        val initial = MindVaultRepository.snapshot(context, MindVolume.MEMORY)
        val draft = AgentMemoryStore.projectVolumeState(initial, draftOverride = "my version")
        assertFalse(AgentMemoryStore.mergeRefreshedVolume(initial, draft).hasConflict)
        AgentMemoryRepository.replaceAll("concurrent edit")
        val current = MindVaultRepository.snapshot(context, MindVolume.MEMORY)
        val conflict = AgentMemoryStore.mergeRefreshedVolume(current, draft)
        assertTrue(conflict.hasConflict)
        assertEquals("my version", conflict.draft)
        val state = AgentMemoryUiState(
            backend = MemoryBackend.LOCAL, activeVolume = initial.volume,
            draft = conflict.draft, savedContent = conflict.savedContent,
            volumes = mapOf(initial.volume to conflict), isLoading = false,
        )
        assertFalse(state.canSave)
        assertTrue(state.copy(volumes = mapOf(initial.volume to conflict.copy(hasConflict = false))).canSave)
        AgentMemoryRepository.replaceAll(draft.draft)
        val unchanged = AgentMemoryStore.mergeRefreshedVolume(MindVaultRepository.snapshot(context, initial.volume), conflict)
        assertFalse(unchanged.hasConflict)
        assertFalse(unchanged.hasUnsavedChanges)
    }

    @Test fun colorOsReadsNativeColumnsAndIgnoresPasscodes() {
        val item = JSONObject().put("scene_name", "火车").put("data_abstract", "明天到站")
            .put("data_text", "旧文本").put("notes", "检票")
        assertEquals("火车：明天到站：检票", MindSignalCollector.colorOsMemorySummary(item))
        item.remove("data_abstract")
        item.put("data_text_cleanup", "清理后")
        assertEquals("火车：清理后：检票", MindSignalCollector.colorOsMemorySummary(item))
        item.put("data_text_cleanup", "验证码 123456")
        assertEquals("", MindSignalCollector.colorOsMemorySummary(item))
    }
}
