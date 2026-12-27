package io.github.mangi.eta.data.db

import androidx.sqlite.db.SupportSQLiteDatabase

/** Reconcile official and fork schemas inside Room's upgrade transaction. */
internal object ForkSchemaMigration {
    private fun SupportSQLiteDatabase.columns(table: String): Set<String> =
        query("PRAGMA table_info($table)").use { cursor ->
            val name = cursor.getColumnIndexOrThrow("name")
            buildSet { while (cursor.moveToNext()) add(cursor.getString(name)) }
        }

    fun ensureSources(db: SupportSQLiteDatabase) {
        if ("sources_json" !in db.columns("conversation_messages")) {
            db.execSQL("ALTER TABLE conversation_messages ADD COLUMN sources_json TEXT NOT NULL DEFAULT '[]'")
        }
    }

    fun ensureProjects(db: SupportSQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS projects (
                id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, instructions TEXT NOT NULL,
                working_dir_kind TEXT NOT NULL DEFAULT 'none', working_dir_path TEXT,
                created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)"""
        )
        if ("project_id" !in db.columns("conversations")) {
            db.execSQL("ALTER TABLE conversations ADD COLUMN project_id TEXT")
        }
        db.execSQL("CREATE INDEX IF NOT EXISTS index_conversations_project_id ON conversations (project_id)")
    }

    fun ensureOutputOverride(db: SupportSQLiteDatabase) {
        if ("max_output_tokens_override" !in db.columns("provider_models")) {
            db.execSQL("ALTER TABLE provider_models ADD COLUMN max_output_tokens_override INTEGER")
        }
    }

    fun migrateToV39(db: SupportSQLiteDatabase) {
        // The v4.0.1 fork already used user_version 37 and skips the official 36 -> 37 step.
        ensureOutputOverride(db)
        val hadKind = "kind" in db.columns("conversations")
        val messageColumns = db.columns("conversation_messages")
        val hadRuntimeState = "runtime_state_json" in db.columns("conversation_context_checkpoints")
        val fork31 = "sources_json" !in messageColumns && hadRuntimeState

        ensureSources(db)
        ensureProjects(db)
        OpenVikingSchema.create(db)
        if (!hadRuntimeState) {
            db.execSQL("ALTER TABLE conversation_context_checkpoints ADD COLUMN runtime_state_json TEXT NOT NULL DEFAULT ''")
        }
        // Existing model windows, including custom limits on built-ins, are user data.
        // Only a fresh catalog entry receives the upstream default.
        db.execSQL("DROP TABLE IF EXISTS proactive_runs")
        db.execSQL("DROP TABLE IF EXISTS proactive_goals")
        val retired = listOf("origin", "origin_label", "proactive_meta_json")
        val resultColumns = db.columns("runtime_results")
        if (hadKind || fork31 || retired.any { it in messageColumns || it in resultColumns }) {
            val obsolete = "id = 'personal-assistant'" + if (hadKind) " OR kind = 'personal_assistant'" else ""
            val ids = "SELECT id FROM conversations WHERE $obsolete"
            // Explicit deletes also work with foreign_keys off. Cleanup triggers own the chunks.
            db.execSQL("DELETE FROM conversation_state WHERE selected_conversation_id IN ($ids)")
            db.execSQL("DELETE FROM conversation_messages WHERE conversation_id IN ($ids)")
            db.execSQL("DELETE FROM conversation_context_checkpoints WHERE conversation_id IN ($ids)")
            db.execSQL("DELETE FROM conversations WHERE $obsolete")
        }

        // Keep displayed messages as plain history. Do not feed old fictional dialogue into
        // Mind or replay a saved system prefix containing an obsolete binding.
        if ("roleplay_json" in db.columns("conversations")) {
            val bound = "SELECT id FROM conversations WHERE roleplay_json != ''"
            db.execSQL(
                """INSERT OR IGNORE INTO mind_ingest_watermarks
                   (source_key,source_kind,conversation_id,last_timestamp_ms,last_sort_index,
                    last_record_id,digest_sha256,updated_at)
                   SELECT 'conv:' || c.id,'conversation',c.id,c.updated_at,
                          COALESCE(m.sort_index,-1),COALESCE(m.id,''),'backup_fast_forward',c.updated_at
                   FROM conversations c LEFT JOIN conversation_messages m ON m.conversation_id=c.id
                     AND m.sort_index=(SELECT MAX(sort_index) FROM conversation_messages WHERE conversation_id=c.id)
                   WHERE c.roleplay_json != ''"""
            )
            db.execSQL("UPDATE conversation_context_checkpoints SET runtime_state_json='' WHERE conversation_id IN ($bound)")
            db.execSQL("DELETE FROM agent_text_chunks WHERE owner_table='conversation_context_checkpoints' " +
                "AND field='runtime' AND owner_id IN ($bound)")
        }
        db.execSQL("DELETE FROM agent_text_chunks WHERE owner_table IN ('roleplay_characters','roleplay_user_persona') " +
            "OR (owner_table='conversations' AND field IN ('roleplay','revisions'))")
        db.execSQL("DROP TABLE IF EXISTS roleplay_characters")
        db.execSQL("DROP TABLE IF EXISTS roleplay_user_persona")
        db.dropColumns("conversations", "kind", "roleplay_json", "revisions_json")
        db.dropColumns("conversation_messages", "origin", "origin_label", "proactive_meta_json")
        db.dropColumns("runtime_results", "origin", "origin_label", "proactive_meta_json")
        for (table in listOf("runtime_results", "runtime_archive_runs", "runtime_inflight_runs")) {
            db.execSQL("DELETE FROM $table WHERE operation='rewrite_reply'")
            db.dropColumns(table, "rewrite_target_message_id")
        }
        HistoryPayloadMigration.repairLegacyInlineFields(db)
    }

    // Android 14+ ships SQLite with DROP COLUMN. SQLite copies only retained fields internally,
    // preserving row ids, dependent rows, triggers and indices without a CursorWindow round-trip.
    private fun SupportSQLiteDatabase.dropColumns(table: String, vararg retired: String) {
        val present = columns(table)
        retired.filter { it in present }.forEach { execSQL("ALTER TABLE $table DROP COLUMN $it") }
    }
}
