package io.github.mangi.eta.ui.state

import android.content.Context
import io.github.mangi.eta.agent.model.AgentConversationCodec
import io.github.mangi.eta.agent.model.AgentContextSession
import io.github.mangi.eta.agent.model.AgentContextTokenBaseline
import io.github.mangi.eta.agent.model.AgentMessage
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentModelClient.ConversationMessage
import io.github.mangi.eta.agent.model.AgentTokenEstimator
import io.github.mangi.eta.agent.runtime.AgentConversationRuntimeState
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.FrozenPrefixState
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.data.db.ChunkedTextDao
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.ReasoningEffort
import io.github.mangi.eta.data.repository.ConversationBranchBoundary
import io.github.mangi.eta.data.repository.ConversationBranchUnavailable
import io.github.mangi.eta.ui.model.AgentChatHomeUiState
import io.github.mangi.eta.ui.model.AgentMessageUi
import io.github.mangi.eta.ui.model.PendingImageUi
import io.github.mangi.eta.ui.model.QueuedMessageUi
import io.github.mangi.eta.ui.model.UserMessageUi
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "zh-rCN")
class AgentConversationBranchPersistenceTest {
    private lateinit var context: Context
    private val dao get() = EtaDatabase.get(context).conversationDao()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
    }

    @After
    fun tearDown() = EtaDatabase.closeForTests()

    @Test
    fun branchCopiesUnloadedPrefixAndRebuildsHistoryWithoutFutureSummary() = runBlocking {
        val original = conversation(180).let { it.copy(history = listOf(ConversationMessage(
            "assistant", "含后续秘密的摘要", contextSummary = true, compactedUserTurns = 180, summaryThroughUserTurn = 180,
        ))) }
        val persistence = AgentConversationPersistence()
        persistence.save(context, snapshot(original))
        val source = AgentConversationStore.loadConversation(context, "source")!!
        assertTrue(source.hasEarlierMessages)
        assertFalse(source.messages.any { it.id == "assistant-30-0" })

        val child = persistence.branch(context, "source", "assistant-30-0", "child", "原对话 · 分支", 2L)
        val copied = AgentConversationStore.loadAllMessages(context, "child")
        assertEquals(62, copied.size)
        assertEquals("回答 30", (copied.last() as AgentMessageUi).content)
        assertEquals(original.journal.take(62).map { it.content }, child.history.map { it.content })
        assertEquals(child.history, child.journal)
        assertFalse(child.history.any { it.contextSummary || "秘密" in it.content })
        assertEquals(360, dao.messageCount("source"))
        assertEquals(original.history, AgentConversationStore.loadConversation(context, "source")!!.history)
        assertTrue(original.messages.map { it.id }.toSet().intersect(copied.map { it.id }.toSet()).isEmpty())
        assertTrue(child.appliedRuntimeRunIds.isEmpty())
        assertEquals("", child.input)
        assertTrue(child.pendingImages.isEmpty())
        assertTrue(child.queuedMessages.isEmpty())
        assertEquals("model-local", child.modelId)
        assertEquals(ReasoningEffort.HIGH, child.reasoningEffort)
        assertFalse(dao.conversation("child")!!.isPinned)
    }

    @Test
    fun branchAfterCompactionKeepsActiveSummaryHistoryAndRetainsFullJournalPrefix() = runBlocking {
        val base = conversation(5)
        val summary = ConversationMessage(
            role = "assistant",
            content = "前三轮摘要",
            contextSummary = true,
            compactedUserTurns = 3,
            summaryThroughUserTurn = 3,
            compactionArchiveId = "fold-1",
        )
        val compacted = base.copy(
            history = listOf(summary) + base.journal.drop(6),
        )
        val persistence = AgentConversationPersistence()
        persistence.save(context, snapshot(compacted))

        val child = persistence.branch(context, "source", "assistant-4-0", "child", "压缩后分支", 2L)
        assertEquals(10, child.journal.size)
        assertEquals(5, child.history.size)
        assertTrue(child.history.first().contextSummary)
        assertEquals("前三轮摘要", child.history.first().content)
        assertEquals(listOf("问题 3", "回答 3", "问题 4", "回答 4"), child.history.drop(1).map { it.content })

        val loaded = AgentConversationStore.loadConversation(context, "child")!!
        assertEquals(child.history, loaded.history)
        assertEquals(child.journal, loaded.journal)

        val earlier = persistence.branch(
            context,
            "child",
            ConversationBranchBoundary.remapId("child", "assistant-1-0"),
            "grandchild",
            "回退早期分支",
            3L,
        )
        assertFalse(earlier.history.any { it.contextSummary })
        assertEquals(base.journal.take(4).map { it.content }, earlier.history.map { it.content })
    }

    @Test
    fun branchAfterChunkedSummaryKeepsCompactedHistoryAndIndependentTrimmedJournal() = runBlocking {
        val full = conversation(10)
        val summary = ConversationMessage("assistant", "摘要事实".repeat(6_000), contextSummary = true,
            compactedUserTurns = 6, summaryThroughUserTurn = 6)
        val source = full.copy(history = listOf(summary) + full.journal.drop(12))
        val persistence = AgentConversationPersistence()
        persistence.save(context, snapshot(source))
        assertTrue(dao.contextCheckpointRow("source")!!.historyJson.startsWith(ChunkedTextDao.REFERENCE_PREFIX))

        val child = persistence.branch(context, "source", "assistant-8-0", "child", "分支", 2L)
        assertEquals(source.history.take(7).map { it.content }, child.history.map { it.content })
        assertEquals(full.journal.take(18).map { it.content }, child.journal.map { it.content })
        assertTrue(child.history.first().contextSummary)
        assertFalse(child.history.any { it.content == "回答 0" || it.content == "回答 9" })
        assertEquals(ConversationBranchBoundary.remapId("child", "assistant-8"), child.history.last().messageId)
        assertEquals(source.history, AgentConversationStore.loadConversation(context, "source")!!.history)
        dao.deleteConversation("source")
        EtaDatabase.closeForTests()
        assertEquals(child.history, AgentConversationStore.loadConversation(context, "child")!!.history)
        assertEquals(child.journal, AgentConversationStore.loadConversation(context, "child")!!.journal)
    }

    @Test
    fun branchCopiesRuntimeUsageAndReanchorsFingerprintAfterMessageIdRemapping() = runBlocking {
        val source = conversation(10)
        val config = AgentModelClient.ModelConfig(baseUrl = "https://example.invalid", apiKey = "fixture",
            model = "fixture", systemPrompt = "", contextWindow = 256_000)
        val baseline = AgentContextTokenBaseline(77_655, source.history.size,
            AgentTokenEstimator.fingerprint(source.history), AgentTokenEstimator.json(JSONArray()),
            AgentTokenEstimator.modelKey(config), estimateScale = 0.7, compactionNoProgressCount = 2,
            compactionCooldownRemaining = 16)
        val runtime = AgentConversationRuntimeState(
            tokenBaseline = baseline,
            frozenPrefix = FrozenPrefixState(
                epoch = FrozenPrefixState.Epoch("m", "r", "c"),
                capabilities = AgentToolCapabilities(rootAvailable = false),
                prompt = FrozenPrefixState.Prompt("[]"),
                publishedToolsJson = "[\"x\"]" + " ".repeat(24_000),
            ),
        )
        val persistence = AgentConversationPersistence()
        persistence.save(context, snapshot(source))
        dao.updateRuntimeState("source", runtime.encode())
        assertTrue(dao.contextCheckpointRow("source")!!.runtimeStateJson.startsWith(ChunkedTextDao.REFERENCE_PREFIX))

        val child = persistence.branch(context, "source", "assistant-8-0", "child", "分支", 2L)
        val checkpoint = dao.contextCheckpoint("child")!!
        assertTrue(checkpoint.runtimeStateJson.isNotBlank())
        val copiedRuntime = AgentConversationRuntimeState.decode(checkpoint.runtimeStateJson)
        assertNull(copiedRuntime.frozenPrefix)
        val copied = copiedRuntime.tokenBaseline!!
        assertTrue(copied.lastContextTokens in 1..77_655)
        assertEquals(child.history.size, copied.messageCount)
        assertEquals(baseline.prefixTokens, copied.prefixTokens)
        assertEquals(baseline.modelKey, copied.modelKey)
        assertEquals(0.7, copied.estimateScale, 0.0)
        assertEquals(16, copied.compactionCooldownRemaining)
        assertNotEquals(baseline.fingerprint, copied.fingerprint)
        assertTrue(copied.matches(child.history, config))
        val messages = child.history.mapNotNullTo(mutableListOf(), AgentConversationCodec::toAgentMessage)
        messages.add(AgentMessage.userText("分支首条新消息"))
        val expected = copied.lastContextTokens + AgentTokenEstimator.messages(
            AgentConversationCodec.transcript(messages, 0).drop(copied.messageCount),
        )
        val session = AgentContextSession(config, messages, 0, "branch", io.github.mangi.eta.agent.model.provider.openai.OpenAiChatCompletionsProvider,
            AgentRunController(), {}, {}, initialTokenBaseline = copied)
        session.prepareRequest(emptyList())
        assertEquals(expected, session.effectiveTokens())
        assertTrue(session.effectiveTokens() > AgentTokenEstimator.messages(AgentConversationCodec.transcript(messages, 0)))
        dao.deleteConversation("source")
        EtaDatabase.closeForTests()
        assertEquals(copiedRuntime, AgentConversationRuntimeState.decode(dao.contextCheckpoint("child")!!.runtimeStateJson))
    }

    @Test
    fun queuedOldSnapshotsPreserveCommittedBranchUntilPublicationThenAllowDeletion() = runBlocking {
        val initial = snapshot(conversation(100))
        val persistence = AgentConversationPersistence()
        persistence.save(context, initial)
        val child = persistence.branch(context, "source", "assistant-99-0", "child", "分支", 2L)
        assertTrue(child.hasEarlierMessages)
        repeat(2) { persistence.save(context, initial) }
        assertEquals(200, dao.messageCount("child"))

        val published = initial.copy(conversationsById = initial.conversationsById + ("child" to child),
            titles = initial.titles + ("child" to "分支"), updatedAt = initial.updatedAt + ("child" to 2L))
        persistence.save(context, published)
        persistence.save(context, initial)
        assertNull(dao.conversation("child"))
        assertEquals(200, dao.messageCount("source"))
    }

    @Test
    fun longBodiesImagesAndCheckpointChunksSurviveDeletingSourceAndRestarting() = runBlocking {
        val longText = "长正文😀".repeat(30_000)
        val image = "data:image/png;base64," + "A".repeat(180_000)
        val original = conversation(1).copy(
            messages = listOf(UserMessageUi("user-0", "图片", images = listOf(image)), AgentMessageUi("assistant-0-0", longText)),
            history = listOf(ConversationMessage("user", "图片", messageId = "user-0"),
                ConversationMessage("assistant", longText, messageId = "assistant-0")),
            journal = emptyList(),
        )
        val persistence = AgentConversationPersistence()
        persistence.save(context, snapshot(original))
        persistence.branch(context, "source", "assistant-0-0", "child", "分支", 2L)
        dao.deleteConversation("source")
        EtaDatabase.closeForTests()

        val copied = AgentConversationStore.loadAllMessages(context, "child")
        assertEquals(image, (copied.first() as UserMessageUi).images.single())
        assertEquals(longText, (copied.last() as AgentMessageUi).content)
        assertEquals(longText, AgentConversationStore.loadConversation(context, "child")!!.journal.last().content)
        val rows = dao.messageRowsPage("child", 10, 0)
        assertTrue(rows.last().content.startsWith(ChunkedTextDao.REFERENCE_PREFIX))
        assertTrue(dao.textChunks("conversation_messages", copied.last().id, "content", 100, 0).isNotEmpty())
    }

    @Test
    fun failedWriteRollsBackWholeBranchAndCanBeRetried() = runBlocking {
        val initial = snapshot(conversation(3))
        val persistence = AgentConversationPersistence()
        persistence.save(context, initial)
        val database = EtaDatabase.get(context)
        database.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_branch BEFORE INSERT ON conversation_messages " +
            "WHEN NEW.conversation_id = 'child' AND NEW.sort_index = 1 BEGIN SELECT RAISE(ABORT, 'branch_test_failure'); END")
        var failed = false
        try { persistence.branch(context, "source", "assistant-2-0", "child", "分支", 2L) } catch (_: android.database.SQLException) { failed = true }
        assertTrue(failed)
        assertNull(dao.conversation("child"))
        assertNull(dao.contextCheckpointRow("child"))
        assertEquals(0, dao.messageCount("child"))
        assertEquals(6, dao.messageCount("source"))
        persistence.save(context, initial)
        assertNull(dao.conversation("child"))
        database.openHelper.writableDatabase.execSQL("DROP TRIGGER reject_branch")
        persistence.branch(context, "source", "assistant-2-0", "child", "分支", 2L)
        assertEquals(6, dao.messageCount("child"))
    }

    @Test
    fun missingLegacyHistoryRefusesBranchWithoutChangingSource() = runBlocking {
        val source = conversation(3).copy(journal = listOf(ConversationMessage("assistant", "已丢失旧历史",
            contextSummary = true, compactedUserTurns = 3, summaryThroughUserTurn = 3)))
        val persistence = AgentConversationPersistence()
        persistence.save(context, snapshot(source))
        var refused = false
        try { persistence.branch(context, "source", "assistant-0-0", "child", "分支", 2L) }
        catch (_: ConversationBranchUnavailable) { refused = true }
        assertTrue(refused)
        assertEquals(1, dao.conversationIdentities().size)
        assertEquals(6, dao.messageCount("source"))
        assertEquals(source.journal, AgentConversationCodec.decodeTranscript(dao.contextCheckpoint("source")!!.journalJson))
    }

    private fun conversation(turns: Int): AgentChatHomeUiState {
        val history = (0 until turns).flatMap { listOf(ConversationMessage("user", "问题 $it", messageId = "user-$it"),
            ConversationMessage("assistant", "回答 $it", messageId = "assistant-$it")) }
        return AgentChatHomeUiState(
            messages = (0 until turns).flatMap { listOf(UserMessageUi("user-$it", "问题 $it"), AgentMessageUi("assistant-$it-0", "回答 $it")) },
            history = history, journal = history, input = "源草稿", isStreaming = false, thinkingEnabled = true,
            reasoningEffort = ReasoningEffort.HIGH, modelId = "model-local", appliedRuntimeRunIds = listOf("old-run"),
            pendingImages = listOf(PendingImageUi("pending", "uri", "data", "image/png")),
            queuedMessages = listOf(QueuedMessageUi(id = "queued", content = "待发送")),
        )
    }

    private fun snapshot(source: AgentChatHomeUiState) = AgentConversationStore.Snapshot(
        "source", mapOf("source" to source), mapOf("source" to "原对话"), mapOf("source" to 1L), pinnedIds = setOf("source"),
    )
}
