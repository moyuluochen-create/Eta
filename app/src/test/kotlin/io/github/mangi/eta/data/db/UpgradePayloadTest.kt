package io.github.mangi.eta.data.db

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class UpgradePayloadTest {
    @Test
    fun inlineTextOverridesStaleChunksAndSurvivesNulAndUtf8Boundaries() {
        val text = "x".repeat(8191) + "🌐\u0000图😺".repeat(5000)
        upgrade(
            seed = { db ->
                db.execSQL(
                    "INSERT INTO conversations (id,title,thinking_enabled,history_json,applied_runtime_run_ids_json," +
                        "created_at,updated_at) VALUES ('c','kept',0,'[]','[]',1,1)"
                )
                db.execSQL(
                    "INSERT INTO conversation_messages " +
                        "(id,conversation_id,sort_index,type,content,images_json,image_count,tools_json) " +
                        "VALUES ('m','c',0,'user',CAST(? AS TEXT),'[]',0,'[]')",
                    arrayOf(text.encodeToByteArray()),
                )
                db.execSQL("INSERT INTO agent_text_chunks VALUES ('conversation_messages','m','content',0,'stale')")
                db.execSQL("INSERT INTO agent_text_chunks VALUES ('conversation_messages','m','content',999,'stale')")
            },
        ) { database ->
            assertEquals(text, database.conversationDao().messages().single().content)
            assertEquals(0, database.count("SELECT COUNT(*) FROM agent_text_chunks WHERE content='stale'"))
        }
    }

    @Test
    fun startupRestoresLargeEventsAndCleansChunksWhenRunsAreReplaced() {
        val json = """{"type":"checkpoint","payload":"${"图🌐".repeat(310_000)}"}"""
        upgrade(
            seed = { db ->
                db.execSQL(
                    "INSERT INTO runtime_inflight_runs (run_id,owner_instance_id,handoff_id,handoff_source," +
                        "handoff_payload,dismiss_entry_surface,created_at,updated_at) " +
                        "VALUES ('live','old','123','agent_ui','{}',0,1,2)"
                )
                db.execSQL(
                    "INSERT INTO runtime_archive_runs (archive_run_id,run_id,handoff_id,handoff_source,handoff_payload," +
                        "dismiss_entry_surface,ok,content,reasoning_content,transcript_json,user_image_previews_json," +
                        "created_at) VALUES ('saved','live','123','agent_ui','{}',0,1,'ok','','[]','[]',1)"
                )
                db.execSQL(
                    "INSERT INTO runtime_inflight_events (run_id,sort_index,event_json) VALUES ('live',4,?)",
                    arrayOf(json),
                )
                db.execSQL(
                    "INSERT INTO runtime_archive_events (archive_run_id,sort_index,event_json) VALUES ('saved',7,?)",
                    arrayOf(json),
                )
            },
        ) { database ->
            val dao = database.runtimeRunDao()
            val live = dao.inFlightRuns().single()
            val archived = dao.archivedRuns().single()
            assertEquals(json, live.events.single().eventJson)
            assertEquals(json, archived.events.single().eventJson)
            dao.replaceInFlightRun(live.run)
            dao.replaceArchivedRun(archived.run, emptyList())
            val chunks = "SELECT COUNT(*) FROM agent_text_chunks WHERE field LIKE 'event:%'"
            assertEquals(0, database.count(chunks))
            dao.appendInFlightEvent(RuntimeInFlightEventEntity(runId = "live", sortIndex = 0, eventJson = json), 3)
            assertEquals(json, dao.inFlightRuns().single().events.single().eventJson)
            dao.deleteInFlightRun("live")
            assertEquals(0, database.count(chunks))
        }
    }

    private fun EtaDatabase.count(sql: String): Int =
        openHelper.writableDatabase.query(sql).use { check(it.moveToFirst()); it.getInt(0) }

    // f38dfbad1's v39 already had the same entities as v40. Seed inline values
    // through SQLite to reproduce older writers that bypassed the chunking DAO.
    private fun upgrade(seed: (SupportSQLiteDatabase) -> Unit, verify: suspend (EtaDatabase) -> Unit) {
        val context = RuntimeEnvironment.getApplication() as Context
        val name = "payload-${UUID.randomUUID()}.db"
        try {
            val original = EtaDatabase.openDatabase(context, name)
            try {
                val db = original.openHelper.writableDatabase
                seed(db)
                db.version = 39
            } finally {
                original.close()
            }
            val upgraded = EtaDatabase.openDatabase(context, name)
            try {
                assertEquals(40, upgraded.openHelper.writableDatabase.version)
                runBlocking(Dispatchers.IO) { verify(upgraded) }
            } finally {
                upgraded.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
