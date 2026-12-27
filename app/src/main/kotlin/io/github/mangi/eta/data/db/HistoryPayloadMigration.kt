package io.github.mangi.eta.data.db

import androidx.sqlite.db.SupportSQLiteDatabase

/** 旧大字段按 SQL 子串搬迁，迁移本身也不把整行装入 CursorWindow。 */
internal object HistoryPayloadMigration {
    fun migrate(database: SupportSQLiteDatabase) {
        move(database, "conversations", "id", mapOf("applied_runtime_run_ids_json" to "runs"))
        move(database, "conversation_context_checkpoints", "conversation_id", mapOf("history_json" to "history", "journal_json" to "journal"))
        move(database, "conversation_messages", "id", mapOf("content" to "content", "images_json" to "images"))
        val resultFields = mapOf("content" to "content", "reasoning_content" to "reasoningContent",
            "transcript_json" to "transcriptJson", "context_snapshot_json" to "contextSnapshotJson")
        move(database, "runtime_results", "run_id", resultFields)
        move(database, "runtime_archive_runs", "archive_run_id", resultFields + ("user_image_previews_json" to "userImagePreviewsJson"))
        move(database, "runtime_inflight_runs", "run_id", mapOf("context_snapshot_json" to "contextSnapshotJson", "transcript_json" to "transcriptJson"))
    }

    /** Catch unchunked imports or legacy direct writes that skipped the v20 DAO. Existing
     * chunk references are short and never rewritten. Only fields restored by a DAO belong here. */
    fun repairLegacyInlineFields(database: SupportSQLiteDatabase) {
        migrate(database)
        move(database, "conversation_context_checkpoints", "conversation_id", mapOf("runtime_state_json" to "runtime"))
        move(database, "mcp_servers", "id", mapOf("tools_json" to "tools", "enabled_tool_names_json" to "enabled_tools"))
        moveEvents(database, "inflight", "run_id")
        moveEvents(database, "archive", "archive_run_id")
        with(SubagentSessionEntity) {
            move(database, TABLE_NAME, "id", listOf(FIELD_TRANSCRIPT, FIELD_STEPS, FIELD_OUTPUT).associateWith { it })
        }
    }

    private fun move(db: SupportSQLiteDatabase, table: String, key: String, fields: Map<String, String>) {
        fields.forEach { (column, field) ->
            val owners = db.query("SELECT $key FROM $table WHERE length(CAST($column AS BLOB)) > 16384").use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            owners.forEach { id -> moveValue(db, table, key, id, column, table, id, field) }
        }
    }

    // Room loads events with their parent on startup. Each event is addressed by
    // its row id, but the chunks belong to the run and follow its cleanup trigger.
    private fun moveEvents(db: SupportSQLiteDatabase, kind: String, runKey: String) {
        val table = "runtime_${kind}_events"
        val events = db.query(
            "SELECT id, $runKey, sort_index FROM $table WHERE length(CAST(event_json AS BLOB)) > 16384",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(Triple(cursor.getLong(0), cursor.getString(1), cursor.getInt(2)))
            }
        }
        events.forEach { (id, owner, index) ->
            moveValue(db, table, "id", id, "event_json", "runtime_${kind}_runs", owner, "event:$index")
        }
    }

    private fun moveValue(
        db: SupportSQLiteDatabase,
        table: String,
        key: String,
        id: Any,
        column: String,
        chunkTable: String,
        owner: String,
        field: String,
    ) {
        // Only a large inline value reaches here. It supersedes stale chunks left
        // by a direct import. A short, live chunk reference is never re-chunked.
        db.execSQL(
            "DELETE FROM agent_text_chunks WHERE owner_table = ? AND owner_id = ? AND field = ?",
            arrayOf(chunkTable, owner, field),
        )
        // SQLite length(TEXT) and substr(TEXT) stop at U+0000. Split the UTF-8
        // bytes in SQLite. Halving bounds the work for a multi-MiB value, unlike
        // slicing the entire original value again for every 8 KiB output row.
        val midpoint = "max(8192, length(raw) / 2)"
        // A UTF-8 code point can have at most three continuation bytes.
        val cut = """($midpoint - CASE
            WHEN substr(raw, $midpoint + 1, 1) NOT BETWEEN X'80' AND X'BF' THEN 0
            WHEN substr(raw, $midpoint, 1) NOT BETWEEN X'80' AND X'BF' THEN 1
            WHEN substr(raw, $midpoint - 1, 1) NOT BETWEEN X'80' AND X'BF' THEN 2
            ELSE 3 END)"""
        db.execSQL(
            """INSERT INTO agent_text_chunks (owner_table, owner_id, field, chunk_index, content)
               WITH RECURSIVE halves(side) AS (VALUES(0),(1)),
               pieces(pos, raw) AS (
                   SELECT 0, CAST($column AS BLOB) FROM $table WHERE $key = ?
                   UNION ALL
                   SELECT CASE side WHEN 0 THEN pos ELSE pos + $cut END,
                          CASE side WHEN 0 THEN substr(raw, 1, $cut) ELSE substr(raw, $cut + 1) END
                   FROM pieces CROSS JOIN halves WHERE length(raw) > 8192
               )
               SELECT ?, ?, ?, row_number() OVER (ORDER BY pos) - 1, CAST(raw AS TEXT)
               FROM pieces WHERE length(raw) <= 8192""",
            arrayOf(id, chunkTable, owner, field),
        )
        var index = 0
        var length = 0
        var bytes = 0L
        db.query(
            """SELECT chunk_index, content, length(CAST(content AS BLOB)) FROM agent_text_chunks
               WHERE owner_table = ? AND owner_id = ? AND field = ? ORDER BY chunk_index""",
            arrayOf(chunkTable, owner, field),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                check(cursor.getInt(0) == index++)
                length += cursor.getString(1).length
                bytes += cursor.getLong(2)
            }
        }
        db.query("SELECT length(CAST($column AS BLOB)) FROM $table WHERE $key = ?", arrayOf(id)).use {
            check(it.moveToFirst() && index > 0 && bytes == it.getLong(0)) { "Incomplete SQLite text migration" }
        }
        val reference = "${ChunkedTextDao.REFERENCE_PREFIX}$index:$length"
        db.execSQL("UPDATE $table SET $column = ? WHERE $key = ?", arrayOf(reference, id))
    }
}
