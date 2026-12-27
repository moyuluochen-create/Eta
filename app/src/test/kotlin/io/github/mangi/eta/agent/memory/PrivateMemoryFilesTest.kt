package io.github.mangi.eta.agent.memory

import io.github.mangi.eta.agent.terminal.files.FileToolBackend
import io.github.mangi.eta.agent.terminal.files.FileToolException
import io.github.mangi.eta.agent.terminal.files.FileToolSearchBackend
import io.github.mangi.eta.agent.terminal.files.FileToolSearchRequest
import io.github.mangi.eta.agent.terminal.files.LocalFileToolBackend
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrivateMemoryFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun privateVaultIsExcludedFromGenericModelToolsButSameNamedProjectFilesWork() {
        val files = temp.newFolder("files")
        val secret = File(files, "memory/MEMORY.md").apply { parentFile!!.mkdirs(); writeText("private") }
        val focus = File(files, "mind/FOCUS.md").apply { parentFile!!.mkdirs(); writeText("attention") }
        val workspace = File(files, "workspace").apply { mkdirs() }
        Files.createSymbolicLink(File(workspace, "shortcut").toPath(), secret.toPath())
        val paths = PrivateMemoryFiles(files, "test.eta")
        val backend = paths.guard(LocalFileToolBackend(workspace))
        for (target in listOf(secret.path, focus.path, "../memory/MEMORY.md", "shortcut")) {
            assertThrows(FileToolException::class.java) { backend.readBytes(target, 0, 10) }
            assertThrows(FileToolException::class.java) { backend.write(target, "oops".toByteArray(), false) }
        }
        assertTrue(paths.blocks(File(workspace, "shortcut")))
        assertTrue(paths.blocksCommand("cat shortcut", workspace.path))
        assertTrue(paths.blocksCommand("cat ./shortcut", workspace.path))
        assertTrue(paths.blocksCommand("cat '../memory/MEMORY.md'", workspace.path))
        assertTrue(paths.blocksCommand("cat /data/data/test.eta/files/memory/MEMORY.md"))
        assertTrue(paths.blocksCommand("ls", "/data/user/0/test.eta/files/mind"))
        assertFalse(paths.blocksCommand("git diff MEMORY.md", workspace.path))
        assertEquals("private", secret.readText())
        assertEquals("attention", focus.readText())
        assertEquals(listOf("workspace"), backend.list(files.path, 0, 100).entries.map { it.name })
        assertThrows(FileToolException::class.java) {
            (backend as FileToolSearchBackend).readSearchBatch(listOf(FileToolSearchRequest(secret.path, 0L, 20)))
        }
        val basic = paths.guard(object : FileToolBackend by LocalFileToolBackend(workspace) {})
        assertFalse(basic is FileToolSearchBackend)
        assertThrows(FileToolException::class.java) { basic.stat("shortcut") }
        backend.write("MEMORY.md", "project".toByteArray(), false)
        assertEquals("project", backend.readBytes("MEMORY.md", 0, 10).decodeToString())
    }
}
