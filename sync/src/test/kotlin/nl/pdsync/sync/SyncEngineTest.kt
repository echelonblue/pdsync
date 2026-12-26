package nl.pdsync.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class FakeRemote : Remote {
    val nodes = linkedMapOf<String, RemoteNode>()
    val content = mutableMapOf<String, ByteArray>()
    val trashed = mutableListOf<String>()
    val log = mutableListOf<RemoteEvent>()
    var listings = 0
    var onDownload: () -> Unit = {}
    var refuseMoves = false
    var onUploaded: () -> Unit = {}
    var onList: () -> Unit = {}
    var beforeMove: () -> Unit = {}
    var uploads = 0
    var downloads = 0
    private var next = 0

    fun put(name: String, text: String?, parent: String = "root"): String {
        val old = nodes.values.firstOrNull { it.parentUid == parent && it.name == name }
        val uid = old?.uid ?: "n${next++}"
        nodes[uid] = if (text == null) RemoteNode(uid, parent, name, true) else {
            val revision = "r${next++}"
            content[revision] = text.toByteArray()
            RemoteNode(uid, parent, name, false, revision, text.length.toLong(), hash(text.toByteArray()), 1_000_000)
        }
        log += RemoteEvent.Changed("${log.size + 1}", uid, parent)
        return uid
    }

    fun remove(uid: String) {
        nodes.values.filter { it.parentUid == uid }.map { it.uid }.forEach(::remove)
        nodes.remove(uid)
        log += RemoteEvent.Deleted("${log.size + 1}", uid)
    }

    fun text(name: String) = nodes.values.single { it.name == name }.let { String(content.getValue(it.revisionUid!!)) }

    private fun hash(bytes: ByteArray) = Files.createTempFile("h", "").toFile().run {
        writeBytes(bytes)
        sha1(this).hex().also { delete() }
    }

    override suspend fun scopeOf(folderUid: String) = "scope"
    override suspend fun latestCursor(scopeId: String) = "${log.size}"
    override suspend fun children(folderUid: String) =
        nodes.values.filter { it.parentUid == folderUid }.also { listings++; onList() }
    override suspend fun nodes(uids: List<String>) = uids.mapNotNull { nodes[it] }
    override suspend fun events(scopeId: String, cursor: String) = log.drop(cursor.toInt())
    override suspend fun createFolder(parentUid: String, name: String) = put(name, null, parentUid)
    override suspend fun upload(parentUid: String, name: String, file: File, sha1: ByteArray, onBytes: (Long) -> Unit): Uploaded {
        onBytes(file.length() / 2)
        check(nodes.values.none { it.parentUid == parentUid && it.name == name }) { "name taken" }
        uploads++
        val uid = put(name, file.readText(), parentUid)
        onUploaded()
        return Uploaded(uid, nodes.getValue(uid).revisionUid!!)
    }
    override suspend fun uploadRevision(revisionUid: String, file: File, sha1: ByteArray, onBytes: (Long) -> Unit): Uploaded {
        val node = nodes.values.single { it.revisionUid == revisionUid }
        put(node.name!!, file.readText(), node.parentUid)
        return Uploaded(node.uid, nodes.getValue(node.uid).revisionUid!!)
    }
    override suspend fun download(revisionUid: String, into: File, onBytes: (Long) -> Unit) {
        downloads++
        into.writeBytes(content.getValue(revisionUid))
        onDownload()
    }
    override suspend fun move(uid: String, parentUid: String, name: String, newParentUid: String, newName: String) {
        beforeMove()
        check(!refuseMoves) { "refused" }
        val node = nodes.getValue(uid)
        check(node.parentUid == parentUid && node.name == name) { "out of sync" }
        move(uid, newName, newParentUid)
    }
    /** A rename or move made on Drive itself. */
    fun move(uid: String, name: String, parent: String = nodes.getValue(uid).parentUid) {
        nodes[uid] = nodes.getValue(uid).copy(name = name, parentUid = parent)
        log += RemoteEvent.Changed("${log.size + 1}", uid, parent)
    }
    fun uid(name: String) = nodes.values.single { it.name == name }.uid
    override suspend fun trash(uid: String) {
        trashed += nodes.getValue(uid).name!!
        remove(uid)
    }
}

internal class MemoryStore : StateStore {
    var state = SyncState()
    override fun load() = state
    override fun save(state: SyncState) { this.state = state.copy(base = state.base.toMap(), remote = state.remote.toMap()) }
}

class SyncEngineTest {
    private val root = Files.createTempDirectory("pdsync").toFile()
    private val remote = FakeRemote()
    private val store = MemoryStore()
    private val engine = SyncEngine(remote, store, root, "root")

    @AfterTest fun cleanUp() { root.deleteRecursively() }

    private fun sync(allowMassDelete: Boolean = false) = runBlocking { engine.sync(allowMassDelete) }
    private fun write(path: String, text: String) = File(root, path).apply { parentFile!!.mkdirs() }.writeText(text)
    private fun read(path: String) = File(root, path).readText()
    private fun trashedLocally() = File(root, TRASH_DIR).walk().filter { it.isFile }.map { it.name }.toList()

    @Test fun cancelledReplaceDownloadsAgainAndDeletesNothing() {
        val wins = SyncEngine(remote, store, root, "root", conflictPolicy = ConflictPolicy.DRIVE_WINS)
        write("a.txt", "base")
        sync()
        write("a.txt", "phone edit")
        remote.put("a.txt", "cloud edit!!")
        remote.onDownload = { throw CancellationException() }
        assertFails { runBlocking { wins.sync() } }
        remote.onDownload = {}
        runBlocking { wins.sync() }
        assertEquals("cloud edit!!", read("a.txt"))
        assertTrue(remote.trashed.isEmpty())
    }

    @Test fun cancelledUploadLeavesNoDuplicate() {
        write("a.txt", "a")
        write("b.txt", "b")
        // Drive has the file, but the run stops before it can note that.
        remote.onUploaded = { throw CancellationException() }
        assertFails { sync() }
        remote.onUploaded = {}
        val report = sync()
        assertEquals(emptyList(), report.problems)
        assertEquals(2, remote.uploads)
        assertEquals(2, remote.nodes.size)
        assertEquals(Report(), sync())
    }

    @Test fun failureAfterACancelEndsTheRun() {
        remote.put("a.txt", "a")
        remote.put("b.txt", "b")
        runBlocking {
            lateinit var run: kotlinx.coroutines.Deferred<Report>
            remote.onDownload = { run.cancel(); error("connection closed") }
            run = async { engine.sync() }
            assertFails { run.await() }
        }
        assertEquals(1, remote.downloads)
    }

    @Test fun cancelWhileComparingChangesNothing() {
        write("phone.txt", "p")
        remote.put("cloud.txt", "c")
        // The failure is the one the remote threw: the app is what turns it into "cancelled".
        assertFails {
            runBlocking {
                lateinit var run: kotlinx.coroutines.Deferred<Report>
                remote.onList = { run.cancel(); error("connection closed") }
                run = async { engine.sync() }
                run.await()
            }
        }
        assertEquals(0, remote.uploads + remote.downloads)
    }

    @Test fun unverifiedSignaturesAreReportedAndStillSynced() {
        val uid = remote.put("shared.txt", "s")
        remote.nodes[uid] = remote.nodes.getValue(uid).copy(unverified = true)
        val report = sync()
        assertEquals(listOf("shared.txt"), report.unverified)
        assertEquals(emptyList(), report.problems)
        assertEquals("s", read("shared.txt"))
        // Still said on a later run that only reads events.
        assertEquals(listOf("shared.txt"), sync().unverified)
    }

    @Test fun cacheFromBeforeSignaturesIsListedAgain() {
        remote.put("a.txt", "a")
        sync()
        store.state = store.state.copy(signaturesNoted = false)
        val before = remote.listings
        assertEquals(Report(), sync())
        assertTrue(remote.listings > before)
    }

    @Test fun reservedNamesAreRefusedInAnyCase() {
        assertFalse(isUsableName(".PDSync-trash"))
        write(".PDSYNC-tmp/x", "x")
        sync()
        assertTrue(remote.nodes.isEmpty())
    }

    @Test fun firstSyncIsAUnionAndDeletesNothing() {
        write("phone.txt", "p")
        write("sub/deep.txt", "d")
        remote.put("cloud.txt", "c")
        val report = sync()
        assertEquals(emptyList(), report.problems)
        assertEquals("c", read("cloud.txt"))
        assertEquals("p", remote.text("phone.txt"))
        assertEquals("d", remote.text("deep.txt"))
        assertEquals(0, report.trashed)
        assertEquals(Report(), sync())
    }

    @Test fun reportAndProgressCountBytes() {
        write("up.txt", "12345")
        remote.put("down.txt", "123")
        val seen = mutableListOf<Progress>()
        val report = runBlocking { SyncEngine(remote, store, root, "root", onProgress = { seen += it }).sync() }
        assertEquals(5L, report.uploadedBytes)
        assertEquals(3L, report.downloadedBytes)
        // down.txt first, then up.txt, which also reports halfway.
        assertEquals(listOf(0 to 0L, 1 to 3L, 1 to 5L), seen.map { it.done to it.bytesDone })
        assertEquals(2, seen.first().total)
        assertEquals(8L, seen.first().bytesTotal)
    }

    @Test fun editsTravelBothWays() {
        write("a.txt", "one")
        remote.put("b.txt", "one")
        sync()
        write("a.txt", "two, longer")
        remote.put("b.txt", "two, longer")
        sync()
        assertEquals("two, longer", remote.text("a.txt"))
        assertEquals("two, longer", read("b.txt"))
    }

    @Test fun bothEditedKeepsBoth() {
        write("a.txt", "base")
        sync()
        write("a.txt", "phone edit")
        remote.put("a.txt", "cloud edit!!")
        val report = sync()
        assertEquals(1, report.conflicts)
        assertEquals(emptyList(), report.problems)
        assertEquals("cloud edit!!", read("a.txt"))
        val copy = root.list()!!.single { "conflict" in it }
        assertEquals("phone edit", read(copy))
        assertEquals("phone edit", remote.text(copy))
    }

    @Test fun deletionsGoToTrash() {
        write("a.txt", "a")
        write("keep.txt", "k")
        remote.put("b.txt", "b")
        sync()
        File(root, "a.txt").delete()
        remote.remove(remote.nodes.values.single { it.name == "b.txt" }.uid)
        sync()
        assertEquals(listOf("a.txt"), remote.trashed)
        assertEquals(listOf("b.txt"), trashedLocally())
        assertEquals("k", read("keep.txt"))
    }

    @Test fun editBeatsDelete() {
        write("a.txt", "a")
        write("b.txt", "b")
        sync()
        File(root, "a.txt").delete()
        remote.put("a.txt", "cloud wins")
        write("b.txt", "phone wins")
        remote.remove(remote.nodes.values.single { it.name == "b.txt" }.uid)
        sync()
        assertEquals("cloud wins", read("a.txt"))
        assertEquals("phone wins", remote.text("b.txt"))
        assertTrue(remote.trashed.isEmpty())
    }

    @Test fun deletedFolderThatGotANewFileSurvives() {
        write("dir/old.txt", "o")
        write("keep.txt", "k")
        sync()
        File(root, "dir").deleteRecursively()
        remote.put("new.txt", "n", remote.nodes.values.single { it.name == "dir" }.uid)
        val report = sync()
        assertEquals(emptyList(), report.problems)
        assertEquals("n", read("dir/new.txt"))
        assertEquals(listOf("old.txt"), remote.trashed)
    }

    @Test fun missingPhoneFolderAborts() {
        write("a.txt", "a")
        sync()
        root.deleteRecursively()
        assertFails { sync() }
        assertTrue(remote.trashed.isEmpty())
    }

    @Test fun emptiedPhoneFolderIsBlockedUntilAllowed() {
        write("a.txt", "a")
        sync()
        File(root, "a.txt").delete()
        assertEquals(1, sync().blockedDeletions)
        assertTrue(remote.trashed.isEmpty())
        sync(allowMassDelete = true)
        assertEquals(listOf("a.txt"), remote.trashed)
    }

    @Test fun clashingNamesAreSkippedNotDeleted() {
        write("keep.txt", "k")
        remote.put("note.txt", "lower")
        sync()
        remote.put("NOTE.txt", "upper")
        val report = sync()
        assertTrue(report.problems.isNotEmpty())
        assertEquals("lower", read("note.txt"))
        assertFalse(File(root, "NOTE.txt").exists() && read("NOTE.txt") == "upper")
        assertTrue(remote.trashed.isEmpty())
    }

    private fun rename(from: String, to: String) {
        File(root, to).parentFile!!.mkdirs()
        check(File(root, from).renameTo(File(root, to)))
    }

    private fun resetCounters() {
        remote.uploads = 0
        remote.downloads = 0
    }

    @Test fun renameAndMoveOnThePhoneTransferNothing() {
        write("a.txt", "content a")
        write("b.txt", "content bb")
        sync()
        val a = remote.uid("a.txt")
        resetCounters()
        rename("a.txt", "renamed.txt")
        rename("b.txt", "new/b.txt")
        val report = sync()
        assertEquals(emptyList(), report.problems)
        assertEquals(2, report.moved)
        assertEquals(0, remote.uploads + remote.downloads)
        assertEquals(a, remote.uid("renamed.txt"))
        assertEquals(remote.uid("new"), remote.nodes.getValue(remote.uid("b.txt")).parentUid)
        assertTrue(remote.trashed.isEmpty())
        assertEquals(Report(), sync())
    }

    @Test fun renamedFolderWithManyFilesIsNotAMassDelete() {
        repeat(20) { write("old/$it.txt", "file number $it") }
        sync()
        resetCounters()
        rename("old", "fresh")
        val report = sync()
        assertEquals(0, report.blockedDeletions)
        assertEquals(20, report.moved)
        assertEquals(0, remote.uploads + remote.downloads)
        assertEquals(listOf("old"), remote.trashed)
        assertEquals(Report(), sync())
    }

    @Test fun renameOnDriveRenamesOnThePhone() {
        remote.put("a.txt", "content")
        val dir = remote.put("dir", null)
        remote.put("inside.txt", "inner", dir)
        sync()
        resetCounters()
        remote.move(remote.uid("a.txt"), "z.txt")
        remote.move(dir, "moved")
        val report = sync()
        assertEquals(emptyList(), report.problems)
        assertEquals("content", read("z.txt"))
        assertEquals("inner", read("moved/inside.txt"))
        assertFalse(File(root, "a.txt").exists())
        assertFalse(File(root, "dir").exists())
        assertEquals(0, remote.uploads + remote.downloads)
        assertEquals(Report(), sync())
    }

    @Test fun refusedMoveFallsBackToUpload() {
        write("a.txt", "content a")
        write("keep.txt", "k")
        sync()
        remote.refuseMoves = true
        rename("a.txt", "b.txt")
        val report = sync()
        assertEquals(1, report.problems.size)
        assertEquals("content a", remote.text("b.txt"))
        assertEquals(listOf("a.txt"), remote.trashed)
        assertEquals(Report(), sync())
    }

    @Test fun renameOnDriveDuringTheRunTrashesNothing() {
        write("a.txt", "content a")
        write("keep.txt", "k")
        sync()
        val uid = remote.uid("a.txt")
        rename("a.txt", "b.txt")
        remote.beforeMove = { remote.move(uid, "elsewhere.txt") }
        val report = sync()
        assertTrue(report.problems.isNotEmpty())
        assertTrue(remote.trashed.isEmpty())
        assertEquals("content a", remote.text("elsewhere.txt"))
    }

    @Test fun renameWithEditIsNotTreatedAsAMove() {
        write("a.txt", "content a")
        write("keep.txt", "k")
        sync()
        rename("a.txt", "b.txt")
        write("b.txt", "something else")
        val report = sync()
        assertEquals(0, report.moved)
        assertEquals("something else", remote.text("b.txt"))
        assertEquals(listOf("a.txt"), remote.trashed)
    }

    @Test fun editDuringSyncIsNotSwallowed() {
        write("z.txt", "same")
        remote.put("z.txt", "same")
        remote.put("a.txt", "triggers a download first")
        remote.onDownload = { write("z.txt", "edited meanwhile") }
        sync()
        remote.onDownload = {}
        sync()
        assertEquals("edited meanwhile", remote.text("z.txt"))
    }

    @Test fun caseOnlyDifferenceIsSkipped() {
        write("Note.txt", "phone")
        remote.put("note.txt", "cloud")
        val report = sync()
        assertEquals(1, report.problems.size)
        assertEquals(0, report.uploaded + report.downloaded)
        assertEquals("phone", read("Note.txt"))
    }

    @Test fun unreadableNameBlocksLocalDeletes() {
        write("keep.txt", "k")
        remote.put("a.txt", "a")
        sync()
        val uid = remote.nodes.values.single { it.name == "a.txt" }.uid
        remote.nodes[uid] = remote.nodes.getValue(uid).copy(name = null)
        remote.log += RemoteEvent.Changed("${remote.log.size + 1}", uid, "root")
        sync()
        assertEquals("a", read("a.txt"))
    }

    @Test fun laterSyncsUseEventsInsteadOfListing() {
        remote.put("dir", null)
        sync()
        val listed = remote.listings
        sync()
        remote.put("x.txt", "x")
        sync()
        assertEquals(listed, remote.listings)
        assertEquals("x", read("x.txt"))
    }
}
