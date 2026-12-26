package nl.pdsync.sync

import java.io.File
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrashTest {
    private val temp = Files.createTempDirectory("pdsync").toFile()

    @AfterTest fun cleanUp() {
        Files.walk(temp.toPath()).use { it.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }

    private fun folder(name: String) = File(temp, name).apply { mkdirs() }

    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    private fun stamp(daysAgo: Int) = SimpleDateFormat(TRASH_STAMP, Locale.ROOT).format(Date(now - daysAgo * day))

    private fun File.put(path: String) = File(this, path).apply {
        parentFile!!.mkdirs()
        writeText("x")
    }

    @Test
    fun removesOnlyWhatIsOlderThanTheLimit() {
        val root = folder("root")
        val old = root.put("$TRASH_DIR/${stamp(8)}/sub/a.txt")
        val recent = root.put("$TRASH_DIR/${stamp(6)}/b.txt")
        val synced = root.put("c.txt")
        purgeTrash(root, 7, now)
        assertFalse(File(root, "$TRASH_DIR/${stamp(8)}").exists())
        assertFalse(old.exists())
        assertTrue(recent.exists())
        assertTrue(synced.exists())
    }

    @Test
    fun zeroKeepsEverything() {
        val root = folder("root")
        val old = root.put("$TRASH_DIR/${stamp(5000)}/a.txt")
        purgeTrash(root, 0, now)
        assertTrue(old.exists())
    }

    @Test
    fun leavesWhatPdsyncDidNotName() {
        val root = folder("root")
        val other = root.put("$TRASH_DIR/holiday/a.txt")
        val invalid = root.put("$TRASH_DIR/20001399-000000/a.txt")
        val loose = root.put("$TRASH_DIR/20000101-000000")
        purgeTrash(root, 1, now)
        assertTrue(other.exists())
        assertTrue(invalid.exists())
        assertTrue(loose.exists())
    }

    @Test
    fun doesNotFollowLinks() {
        val root = folder("root")
        val outside = folder("outside")
        val kept = outside.put("keep.txt")
        val old = File(root, "$TRASH_DIR/${stamp(30)}").apply { mkdirs() }
        Files.createSymbolicLink(File(old, "link").toPath(), outside.toPath())
        Files.createSymbolicLink(File(root, "$TRASH_DIR/${stamp(40)}").toPath(), outside.toPath())
        purgeTrash(root, 7, now)
        assertTrue(kept.exists())
        assertFalse(old.exists())
    }
}
