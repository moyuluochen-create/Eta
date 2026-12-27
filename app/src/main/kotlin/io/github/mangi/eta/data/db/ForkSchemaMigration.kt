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

    fun reconcile(db: SupportSQLiteDatabase) {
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
        // Foreign key cascades may be disabled until Room finishes opening the file.
        for ((table, key) in listOf("runtime_archive" to "archive_run_id", "runtime_inflight" to "run_id")) {
            db.execSQL(
                "DELETE FROM ${table}_events WHERE $key IN " +
                    "(SELECT $key FROM ${table}_runs WHERE operation='rewrite_reply')"
            )
        }
        for (table in listOf("runtime_results", "runtime_archive_runs", "runtime_inflight_runs")) {
            db.execSQL("DELETE FROM $table WHERE operation='rewrite_reply'")
        }
        removeRetiredColumns(db)
    }

    private fun removeRetiredColumns(db: SupportSQLiteDatabase) {
        val provenance = setOf("origin", "origin_label", "proactive_meta_json")
        val rewrite = setOf("rewrite_target_message_id")
        val conversation = setOf("kind", "roleplay_json", "revisions_json")
        if (db.columns("conversations").any { it in conversation }) {
            db.rebuild(
                "conversations" to conversation,
                "conversation_context_checkpoints" to emptySet(),
                "conversation_messages" to provenance,
            )
        } else if (db.columns("conversation_messages").any { it in provenance }) {
            db.rebuild("conversation_messages" to provenance)
        }
        if (db.columns("runtime_results").any { it in provenance || it in rewrite }) {
            db.rebuild("runtime_results" to provenance + rewrite)
        }
        for (kind in listOf("archive", "inflight")) {
            val runs = "runtime_${kind}_runs"
            if (db.columns(runs).any { it in rewrite }) {
                db.rebuild(runs to rewrite, "runtime_${kind}_events" to emptySet())
            }
        }
    }

    // Keep parent and children together so foreign key cascades cannot remove
    // live data. Copy only retained columns in SQLite, even on older engines
    // without DROP COLUMN. Install indexes and triggers after the copy.
    private fun SupportSQLiteDatabase.rebuild(vararg tables: Pair<String, Set<String>>) {
        val objects = tables.flatMap { (table, _) ->
            query(
                "SELECT sql FROM sqlite_master WHERE tbl_name=? AND type IN ('index','trigger') " +
                    "AND sql IS NOT NULL ORDER BY rowid",
                arrayOf(table),
            ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        }
        for ((table, _) in tables.reversed()) {
            execSQL("ALTER TABLE $table RENAME TO eta_old_$table")
        }
        for ((table, retired) in tables) {
            execSQL("CREATE TABLE $table (${RETAINED_SCHEMA.getValue(table)})")
            val retained = columns(table)
            check(columns("eta_old_$table") - retired == retained) { "Unexpected columns in $table" }
            val events = table.endsWith("_events")
            val fields = if (events) retained.joinToString() else "rowid, " + retained.joinToString()
            execSQL("INSERT INTO $table ($fields) SELECT $fields FROM eta_old_$table")
            if (events) {
                // An event id can be higher than the largest row still present.
                execSQL(
                    "UPDATE sqlite_sequence SET seq = max(seq, coalesce(" +
                        "(SELECT seq FROM sqlite_sequence WHERE name='eta_old_$table'), 0)) WHERE name='$table'"
                )
            }
        }
        for ((table, _) in tables.reversed()) execSQL("DROP TABLE eta_old_$table")
        objects.forEach { execSQL(it) }
    }

    // Frozen target definitions for the v38/v39 layouts. Any unrecognised
    // columns abort the transaction rather than being discarded during a copy.
    private val RETAINED_SCHEMA = mapOf(
        "conversations" to """id TEXT NOT NULL, title TEXT NOT NULL, thinking_enabled INTEGER NOT NULL,
            reasoning_effort TEXT NOT NULL DEFAULT 'default', history_json TEXT NOT NULL,
            applied_runtime_run_ids_json TEXT NOT NULL, created_at INTEGER NOT NULL,
            updated_at INTEGER NOT NULL, model_id TEXT, is_pinned INTEGER NOT NULL DEFAULT 0,
            project_id TEXT, PRIMARY KEY(id)""",
        "conversation_context_checkpoints" to """conversation_id TEXT NOT NULL, history_json TEXT NOT NULL,
            journal_json TEXT NOT NULL DEFAULT '', runtime_state_json TEXT NOT NULL DEFAULT '',
            PRIMARY KEY(conversation_id),
            FOREIGN KEY(conversation_id) REFERENCES conversations(id) ON UPDATE NO ACTION ON DELETE CASCADE""",
        "conversation_messages" to """id TEXT NOT NULL, conversation_id TEXT NOT NULL, sort_index INTEGER NOT NULL,
            type TEXT NOT NULL, content TEXT NOT NULL, images_json TEXT NOT NULL,
            is_edited INTEGER NOT NULL DEFAULT 0, render_markdown INTEGER, context_tokens INTEGER,
            input_tokens INTEGER, output_tokens INTEGER, reasoning_tokens INTEGER, cached_tokens INTEGER,
            cache_write_tokens INTEGER, compaction_archive_id TEXT, step_count INTEGER, llm_ms INTEGER,
            tool_ms INTEGER, ttft_ms INTEGER, ttft_steps INTEGER, decode_ms INTEGER, decode_tokens INTEGER,
            elapsed_seconds INTEGER, tool_name TEXT, tool_status TEXT, arguments_summary TEXT,
            result_summary TEXT, image_count INTEGER NOT NULL, tools_json TEXT NOT NULL,
            sources_json TEXT NOT NULL DEFAULT '[]', PRIMARY KEY(id),
            FOREIGN KEY(conversation_id) REFERENCES conversations(id) ON UPDATE NO ACTION ON DELETE CASCADE""",
        "runtime_results" to """run_id TEXT NOT NULL, handoff_id TEXT NOT NULL, handoff_source TEXT NOT NULL,
            handoff_payload TEXT NOT NULL, dismiss_entry_surface INTEGER NOT NULL, ok INTEGER NOT NULL,
            content TEXT NOT NULL, error TEXT, reasoning_content TEXT NOT NULL,
            transcript_json TEXT NOT NULL, context_snapshot_json TEXT NOT NULL DEFAULT '',
            operation TEXT NOT NULL DEFAULT 'chat', created_at INTEGER NOT NULL, PRIMARY KEY(run_id)""",
        "runtime_archive_runs" to """archive_run_id TEXT NOT NULL, run_id TEXT NOT NULL, handoff_id TEXT NOT NULL,
            handoff_source TEXT NOT NULL, handoff_payload TEXT NOT NULL,
            dismiss_entry_surface INTEGER NOT NULL, ok INTEGER NOT NULL, content TEXT NOT NULL, error TEXT,
            reasoning_content TEXT NOT NULL, transcript_json TEXT NOT NULL,
            context_snapshot_json TEXT NOT NULL DEFAULT '', operation TEXT NOT NULL DEFAULT 'chat',
            user_image_previews_json TEXT NOT NULL, created_at INTEGER NOT NULL,
            PRIMARY KEY(archive_run_id)""",
        "runtime_archive_events" to """id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, archive_run_id TEXT NOT NULL,
            sort_index INTEGER NOT NULL, event_json TEXT NOT NULL,
            FOREIGN KEY(archive_run_id) REFERENCES runtime_archive_runs(archive_run_id) ON UPDATE NO ACTION ON DELETE CASCADE""",
        "runtime_inflight_runs" to """transcript_json TEXT NOT NULL DEFAULT '[]', run_id TEXT NOT NULL,
            owner_instance_id TEXT NOT NULL, context_snapshot_json TEXT NOT NULL DEFAULT '',
            operation TEXT NOT NULL DEFAULT 'chat', handoff_id TEXT NOT NULL, handoff_source TEXT NOT NULL,
            handoff_payload TEXT NOT NULL, dismiss_entry_surface INTEGER NOT NULL,
            created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL, PRIMARY KEY(run_id)""",
        "runtime_inflight_events" to """id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, run_id TEXT NOT NULL,
            sort_index INTEGER NOT NULL, event_json TEXT NOT NULL,
            FOREIGN KEY(run_id) REFERENCES runtime_inflight_runs(run_id) ON UPDATE NO ACTION ON DELETE CASCADE""",
    )
}
