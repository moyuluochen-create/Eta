package io.github.mangi.eta.agent.memory

import android.content.Context
import io.github.mangi.eta.agent.terminal.files.FileToolBackend
import io.github.mangi.eta.agent.terminal.files.FileToolDirectoryPage
import io.github.mangi.eta.agent.terminal.files.FileToolException
import io.github.mangi.eta.agent.terminal.files.FileToolSearchBackend
import io.github.mangi.eta.agent.terminal.files.FileToolSearchRequest
import io.github.mangi.eta.agent.terminal.files.FileToolStat
import java.io.File

/**
 * Only the dedicated memory tools understand volume permissions, read-only runs,
 * revisions and history. Do not let generic model tools directly open these private
 * directories, even when a terminal or a recipe was enabled independently.
 * This is a file-tool boundary, not a sandbox for arbitrary user-granted root code.
 */
internal class PrivateMemoryFiles(filesDir: File, packageName: String) {
    constructor(context: Context) : this(context.filesDir, context.packageName)

    private val roots = buildSet {
        add(filesDir.absolutePath)
        add(filesDir.canonicalPath)
        add("/data/data/$packageName/files")
        add("/data/user/0/$packageName/files")
    }.flatMap { listOf("$it/memory", "$it/mind") }

    private fun protected(path: String): Boolean {
        val normalized = File(path).normalize().path
        return roots.any { normalized == it || normalized.startsWith("$it/") }
    }

    fun blocks(file: File): Boolean = protected(file.path) || runCatching { protected(file.canonicalPath) }.getOrDefault(true)

    /** Reject direct path requests in shell and daemon arguments as well as recipe templates. */
    fun blocksCommand(command: String, cwd: String? = null): Boolean {
        if (!cwd.isNullOrBlank() && blocks(File(cwd))) return true
        val plain = command.replace("'", "").replace("\"", "").replace("\\", "")
        if (roots.any { plain.contains("$it/") || plain.endsWith(it) }) return true
        return pathToken.findAll(plain).any { match ->
            val token = match.value
            val target = if (token.startsWith('/')) File(token) else File(cwd ?: return@any false, token)
            protected(target.path) || runCatching {
                // Check literal links without interpreting the command or expanding variables.
                (token.contains('/') || java.nio.file.Files.isSymbolicLink(target.toPath())) &&
                    protected(target.canonicalPath)
            }.getOrDefault(false)
        }
    }

    fun guard(backend: FileToolBackend): FileToolBackend = when (backend) {
        is FileToolSearchBackend -> GuardedSearchBackend(backend, backend)
        else -> GuardedBackend(backend)
    }

    private open inner class GuardedBackend(private val backend: FileToolBackend) : FileToolBackend by backend {
        protected fun checked(path: String): String {
            if (protected(path)) throw FileToolException(CODE, MESSAGE)
            return path
        }

        // Resolve symlinks in the selected namespace, including Android aliases seen from root.
        override fun resolve(path: String) = checked(backend.resolve(path))
        override fun stat(path: String) = backend.stat(resolve(path))
        override fun readBytes(path: String, offset: Long, limit: Int) = backend.readBytes(resolve(path), offset, limit)
        override fun write(path: String, bytes: ByteArray, append: Boolean, expectedRevision: String?, expectedSha256: String?) =
            backend.write(resolve(path), bytes, append, expectedRevision, expectedSha256)

        override fun list(path: String, offset: Int, limit: Int, expectedRevision: String?): FileToolDirectoryPage {
            val page = backend.list(resolve(path), offset, limit, expectedRevision)
            return page.copy(entries = page.entries.filterNot { protected(it.path) })
        }
    }

    private inner class GuardedSearchBackend(
        backend: FileToolBackend,
        private val search: FileToolSearchBackend,
    ) : GuardedBackend(backend), FileToolSearchBackend {
        override fun readSearchBatch(requests: List<FileToolSearchRequest>) =
            search.readSearchBatch(requests.onEach { checked(it.path) })

        override fun verifySearchBatch(stats: List<FileToolStat>) =
            search.verifySearchBatch(stats.onEach { checked(it.path) })
    }

    companion object {
        const val CODE = "PRIVATE_MEMORY_PATH"
        const val MESSAGE = "通用工具无法访问应用的私有记忆目录"
        private val pathToken = Regex("""[^\s;|&<>()\[\]$]+""")
    }
}
