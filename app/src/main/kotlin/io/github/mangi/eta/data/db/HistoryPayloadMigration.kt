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
        with(SubagentSessionEntity) {
            move(database, TABLE_NAME, "id", listOf(FIELD_TRANSCRIPT, FIELD_STEPS, FIELD_OUTPUT).associateWith { it })
        }
    }

    private fun move(db: SupportSQLiteDatabase, table: String, key: String, fields: Map<String, String>) {
        fields.forEach { (column, field) ->
            val owners = db.query("SELECT $key FROM $table WHERE length(CAST($column AS BLOB)) > 16384").use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            owners.forEach { owner ->
                // SQLite substr counts code points. Move whole code points in SQLite and
                // compute the DAO's UTF-16 reference length from bounded chunks only.
                db.execSQL(
                    """INSERT INTO agent_text_chunks (owner_table, owner_id, field, chunk_index, content)
                       WITH RECURSIVE offsets(i, last) AS (
                           SELECT 0, (length($column) - 1) / 8192 FROM $table WHERE $key = ?
                           UNION ALL SELECT i + 1, last FROM offsets WHERE i < last
                       )
                       SELECT ?, ?, ?, i, substr($column, i * 8192 + 1, 8192)
                       FROM $table CROSS JOIN offsets WHERE $key = ?""",
                    arrayOf(owner, table, owner, field, owner),
                )
                var index = 0
                var length = 0
                var bytes = 0L
                db.query(
                    """SELECT chunk_index, content, length(CAST(content AS BLOB)) FROM agent_text_chunks
                       WHERE owner_table = ? AND owner_id = ? AND field = ? ORDER BY chunk_index""",
                    arrayOf(table, owner, field),
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        check(cursor.getInt(0) == index++)
                        length += cursor.getString(1).length
                        bytes += cursor.getLong(2)
                    }
                }
                db.query("SELECT length(CAST($column AS BLOB)) FROM $table WHERE $key = ?", arrayOf(owner)).use {
                    check(it.moveToFirst() && index > 0 && bytes == it.getLong(0)) { "Incomplete SQLite text migration" }
                }
                val reference = "${ChunkedTextDao.REFERENCE_PREFIX}$index:$length"
                db.execSQL("UPDATE $table SET $column = ? WHERE $key = ?", arrayOf(reference, owner))
            }
        }
    }
}
