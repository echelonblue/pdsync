package nl.pdsync.sync

import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FilterTest {
    private val root = Files.createTempDirectory("pdsync").toFile()
    private val remote = FakeRemote()
    private val store = MemoryStore()

    @AfterTest fun cleanUp() { root.deleteRecursively() }

    private fun sync(vararg filters: Filter, emptyFolders: Boolean = true) = runBlocking {
        SyncEngine(remote, store, root, "root", filters = filters.toList(), emptyFolders = emptyFolders).sync()
    }
    private fun write(path: String, text: String) = File(root, path).apply { parentFile!!.mkdirs() }.writeText(text)
    private fun exists(path: String) = File(root, path).exists()
    private fun names() = remote.nodes.values.map { it.name }.toSet()

    private val noMusic = Filter(false, FilterCondition.FOLDER_NAME_EQUALS, "muziek")
    private val onlyJpg = Filter(true, FilterCondition.FILE_NAME_ENDS_WITH, ".jpg")

    @Test fun excludedFolderIsNotCopiedInEitherDirection() {
        write("Muziek/a.mp3", "a")
        write("note.txt", "n")
        val cloud = remote.put("muziek", null)
        remote.put("b.mp3", "b", cloud)
        val report = sync(noMusic)
        assertEquals(1, report.uploaded)
        assertEquals(0, report.downloaded)
        assertEquals(emptyList(), report.problems)
        assertFalse(exists("Muziek/b.mp3"))
        assertFalse("a.mp3" in names())
    }

    @Test fun addingAFilterToSyncedFilesDeletesNothing() {
        write("Muziek/a.mp3", "a")
        write("note.txt", "n")
        sync()
        File(root, "Muziek").deleteRecursively()
        assertEquals(Report(), sync(noMusic))
        assertTrue("a.mp3" in names())
    }

    @Test fun removingAFilterAfterAOneSidedDeleteCopiesBackInsteadOfDeleting() {
        write("Muziek/a.mp3", "a")
        write("note.txt", "n")
        sync()
        sync(noMusic)
        File(root, "Muziek/a.mp3").delete()
        val report = sync()
        assertEquals(0, report.trashed)
        assertTrue(exists("Muziek/a.mp3"))
    }

    @Test fun includeFilterCreatesOnlyTheFoldersThatLeadToAMatch() {
        write("trip/day1/photo.JPG", "p")
        write("trip/day1/notes.txt", "n")
        write("empty/readme.txt", "r")
        val report = sync(onlyJpg)
        assertEquals(1, report.uploaded)
        assertEquals(emptyList(), report.problems)
        assertEquals(setOf("trip", "day1", "photo.JPG"), names())
        assertEquals(Report(), sync(onlyJpg))
    }

    @Test fun deletedFolderThatHoldsFilteredContentStaysOnTheOtherSide() {
        write("album/photo.jpg", "p")
        write("album/notes.txt", "n")
        write("keep.jpg", "k")
        sync()
        val filter = Filter(false, FilterCondition.FILE_NAME_ENDS_WITH, ".txt")
        sync(filter)
        File(root, "album").deleteRecursively()
        val report = sync(filter)
        assertEquals(1, report.trashed)
        assertTrue("notes.txt" in names())
        assertTrue("album" in names())
        assertEquals(Report(), sync(filter))
    }

    private fun oneWay(mode: SyncMode, vararg filters: Filter) = runBlocking {
        SyncEngine(remote, store, root, "root", mode = mode, filters = filters.toList()).sync()
    }
    private val noText = Filter(false, FilterCondition.FILE_NAME_ENDS_WITH, ".txt")

    @Test fun uploadOnlyPutsBackAFolderRemovedOnDriveWithoutTheFilteredFile() {
        write("album/photo.jpg", "p")
        write("album/notes.txt", "n")
        write("keep.jpg", "k")
        oneWay(SyncMode.UPLOAD, noText)
        remote.remove(remote.uid("album"))
        val report = oneWay(SyncMode.UPLOAD, noText)
        assertEquals(emptyList(), report.problems)
        assertTrue("photo.jpg" in names())
        assertFalse("notes.txt" in names())
    }

    @Test fun downloadOnlyPutsBackAFolderRemovedOnThePhoneWithoutTheFilteredFile() {
        val album = remote.put("album", null)
        remote.put("photo.jpg", "p", album)
        remote.put("notes.txt", "n", album)
        remote.put("keep.jpg", "k")
        oneWay(SyncMode.DOWNLOAD, noText)
        File(root, "album").deleteRecursively()
        val report = oneWay(SyncMode.DOWNLOAD, noText)
        assertEquals(emptyList(), report.problems)
        assertTrue(exists("album/photo.jpg"))
        assertFalse(exists("album/notes.txt"))
    }

    @Test fun anIllegalNameInAnExcludedFolderIsNotReported() {
        val music = remote.put("Muziek", null)
        remote.put("What?.mp3", "x", music)
        assertEquals(Report(), sync(noMusic))
    }

    @Test fun renamingIntoAnExcludedNameTrashesTheOtherCopy() {
        write("a.txt", "a")
        write("keep.txt", "k")
        sync()
        File(root, "a.txt").renameTo(File(root, "a.part"))
        val report = sync(Filter(false, FilterCondition.FILE_NAME_ENDS_WITH, ".part"))
        assertEquals(1, report.trashed)
        assertEquals(0, report.uploaded)
    }

    @Test fun excludeBeatsInclude() {
        val paths = mapOf("a" to true, "a/x.jpg" to false, "b.jpg" to false)
        val skip = filteredPaths(paths, listOf(onlyJpg, Filter(false, FilterCondition.FOLDER_NAME_EQUALS, "a")))
        assertEquals(setOf("a", "a/x.jpg"), skip)
    }

    @Test fun emptyFoldersCanBeLeftOut() {
        File(root, "hollow/inner").mkdirs()
        write("full/a.txt", "a")
        remote.put("cloudempty", null)
        sync(emptyFolders = false)
        assertEquals(setOf("cloudempty", "full", "a.txt"), names())
        assertFalse(exists("cloudempty"))
    }
}
