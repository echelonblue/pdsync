package nl.pdsync.sync

import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModeTest {
    private val root = Files.createTempDirectory("pdsync").toFile()
    private val remote = FakeRemote()
    private val store = MemoryStore()

    @AfterTest fun cleanUp() { root.deleteRecursively() }

    private fun sync(mode: SyncMode, deletions: Boolean) = runBlocking {
        SyncEngine(remote, store, root, "root", mode = mode, propagateDeletions = deletions).sync()
    }
    private fun write(path: String, text: String) = File(root, path).apply { parentFile!!.mkdirs() }.writeText(text)
    private fun read(path: String) = File(root, path).readText()
    private fun has(path: String) = File(root, path).exists()
    private fun onDrive(name: String) = remote.nodes.values.any { it.name == name }

    @Test fun uploadOnlyNeverWritesToThePhone() {
        write("dir/a.txt", "a")
        write("keep.txt", "k")
        remote.put("cloud.txt", "c")
        sync(SyncMode.UPLOAD, true)
        assertFalse(has("cloud.txt"))
        assertEquals("a", remote.text("a.txt"))
        // Changed only on Drive: left alone. Removed on Drive: put back.
        remote.put("keep.txt", "edited on drive")
        remote.remove(remote.uid("dir"))
        val report = sync(SyncMode.UPLOAD, true)
        assertEquals(emptyList(), report.problems)
        assertEquals("k", read("keep.txt"))
        assertEquals("a", remote.text("a.txt"))
        assertTrue(has("dir/a.txt"))
        // Both changed: the phone wins.
        write("keep.txt", "phone wins")
        sync(SyncMode.UPLOAD, true)
        assertEquals("phone wins", remote.text("keep.txt"))
        assertEquals("phone wins", read("keep.txt"))
    }

    @Test fun downloadOnlyNeverWritesToDrive() {
        write("phone.txt", "p")
        remote.put("a.txt", "a")
        remote.put("b.txt", "b")
        sync(SyncMode.DOWNLOAD, true)
        assertFalse(onDrive("phone.txt"))
        File(root, "a.txt").delete()
        write("b.txt", "local edit")
        sync(SyncMode.DOWNLOAD, true)
        assertEquals("a", read("a.txt"))
        assertEquals("local edit", read("b.txt"))
        remote.put("b.txt", "drive wins here")
        val report = sync(SyncMode.DOWNLOAD, true)
        assertEquals(emptyList(), report.problems)
        assertEquals("drive wins here", read("b.txt"))
        assertEquals(listOf("local edit"), File(root, TRASH_DIR).walk().filter { it.isFile }.map { it.readText() }.toList())
        assertTrue(remote.trashed.isEmpty())
        assertFalse(onDrive("phone.txt"))
    }

    @Test fun withoutDeletionsNothingIsRemovedOrCopiedBack() {
        write("a.txt", "a")
        write("b.txt", "b")
        write("dir/c.txt", "c")
        sync(SyncMode.BIDIRECTIONAL, false)
        File(root, "a.txt").delete()
        File(root, "dir").deleteRecursively()
        remote.remove(remote.uid("b.txt"))
        repeat(2) {
            val report = sync(SyncMode.BIDIRECTIONAL, false)
            assertEquals(Report(), report)
        }
        assertTrue(onDrive("a.txt") && onDrive("c.txt"))
        assertFalse(has("a.txt") || has("dir"))
        assertEquals("b", read("b.txt"))
    }

    @Test fun withoutDeletionsARenameIsStillAMove() {
        write("a.txt", "content")
        sync(SyncMode.UPLOAD, false)
        File(root, "a.txt").renameTo(File(root, "b.txt"))
        assertEquals(1, sync(SyncMode.UPLOAD, false).moved)
        assertTrue(onDrive("b.txt") && !onDrive("a.txt"))
    }

    @Test fun withoutDeletionsARefusedMoveTrashesNothing() {
        write("a.txt", "content")
        sync(SyncMode.BIDIRECTIONAL, false)
        remote.refuseMoves = true
        File(root, "a.txt").renameTo(File(root, "b.txt"))
        sync(SyncMode.BIDIRECTIONAL, false)
        assertTrue(onDrive("a.txt") && onDrive("b.txt"))
        assertTrue(remote.trashed.isEmpty())
        sync(SyncMode.BIDIRECTIONAL, false)
        assertFalse(has("a.txt"))
    }

    private fun conflictWith(policy: ConflictPolicy): Report {
        write("a.txt", "base")
        sync(SyncMode.BIDIRECTIONAL, true)
        write("a.txt", "phone edit")
        remote.put("a.txt", "drive edit!!")
        return runBlocking { SyncEngine(remote, store, root, "root", conflictPolicy = policy).sync() }
    }

    private fun kept() = File(root, TRASH_DIR).walk().filter { it.isFile }.map { it.readText() }.toList()

    @Test fun phoneLeadsAConflict() {
        val report = conflictWith(ConflictPolicy.PHONE_WINS)
        assertEquals(1, report.conflicts)
        assertEquals("phone edit", remote.text("a.txt"))
        assertEquals("phone edit", read("a.txt"))
        assertEquals(listOf("a.txt"), root.list()!!.toList())
    }

    @Test fun driveLeadsAConflictAndThePhoneVersionIsKept() {
        val report = conflictWith(ConflictPolicy.DRIVE_WINS)
        assertEquals(emptyList(), report.problems)
        assertEquals(1, report.conflicts)
        assertEquals("drive edit!!", read("a.txt"))
        assertEquals("drive edit!!", remote.text("a.txt"))
        assertEquals(listOf("phone edit"), kept())
    }

    @Test fun oneWayDeletionsFollowTheSource() {
        write("a.txt", "a")
        write("keep.txt", "k")
        sync(SyncMode.UPLOAD, true)
        File(root, "a.txt").delete()
        sync(SyncMode.UPLOAD, true)
        assertEquals(listOf("a.txt"), remote.trashed)

        remote.remove(remote.uid("keep.txt"))
        remote.put("other.txt", "o")
        sync(SyncMode.DOWNLOAD, true)
        assertFalse(has("keep.txt"))
    }
}
