package nl.pdsync.sync

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale

const val TRASH_DIR = ".pdsync-trash"
const val TEMP_DIR = ".pdsync-tmp"

/** The name of each folder in the sync trash: when its content was moved there. */
const val TRASH_STAMP = "yyyyMMdd-HHmmss"

/** Throws rather than returning a partial listing: a missing entry would be read as a deletion. */
fun scanLocal(root: File): Map<String, LocalEntry> {
    if (!root.isDirectory) throw IOException("Phone folder is missing: $root")
    val result = mutableMapOf<String, LocalEntry>()
    fun walk(dir: File, prefix: String) {
        val files = dir.listFiles() ?: throw IOException("Cannot read $dir")
        for (file in files) {
            if (file.name.startsWith(".pdsync-", ignoreCase = true) || Files.isSymbolicLink(file.toPath())) continue
            val path = prefix + file.name
            if (file.isDirectory) {
                result[path] = LocalEntry(path, true)
                walk(file, "$path/")
            } else {
                result[path] = LocalEntry(path, false, file.length(), file.lastModified())
            }
        }
    }
    walk(root, "")
    return result
}

/**
 * Permanently removes what was moved to the sync trash more than [days] days before [now]; 0 removes nothing.
 * The age is the folder's name, not the file's own date: a trashed photo can be years old. Anything that is
 * not such a folder is left alone, and links are removed without being followed.
 */
fun purgeTrash(root: File, days: Int, now: Long) {
    val trash = File(root, TRASH_DIR)
    if (days <= 0 || Files.isSymbolicLink(trash.toPath())) return
    val format = SimpleDateFormat(TRASH_STAMP, Locale.ROOT).apply { isLenient = false }
    val limit = now - days * 86_400_000L
    for (folder in trash.listFiles().orEmpty()) {
        val name = folder.name
        if (!name.matches(Regex("\\d{8}-\\d{6}")) || Files.isSymbolicLink(folder.toPath()) || !folder.isDirectory) continue
        val trashed = runCatching { format.parse(name)!!.time }.getOrNull() ?: continue
        if (trashed >= limit) continue
        // Files.walk does not follow links. Deepest first, so that folders are empty when their turn comes.
        // What cannot be removed now is tried again at the next sync.
        runCatching {
            Files.walk(folder.toPath()).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { it.toFile().delete() }
            }
        }
    }
}

fun sha1(file: File): ByteArray {
    val digest = MessageDigest.getInstance("SHA-1")
    file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest()
}

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
