package nl.pdsync.app.proton

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.media.ThumbnailUtils
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.Size
import me.proton.drive.sdk.entity.ThumbnailType
import nl.pdsync.sync.hex
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.max

// The sizes Proton's own command line client uploads.
private const val SMALL_SIDE = 512
private const val SMALL_BYTES = 64 * 1024 - 512
private const val PREVIEW_SIDE = 1920
private const val PREVIEW_BYTES = 1024 * 1024 - 512

/**
 * The small pictures Drive shows for a file, made here because Proton cannot read the content. Photos get a
 * thumbnail and, when large or in a format browsers may not show, a preview; videos and PDFs a thumbnail.
 *
 * A file that cannot be read this way goes up without pictures. A decoder can also take the whole process down,
 * which nothing can catch: the file is noted in [busy] while it is read, and a file still noted there is left
 * alone, so that one bad file cannot stop every later sync.
 */
fun thumbnails(file: File, mediaType: String, busy: File): Map<ThumbnailType, ByteArray> {
    if (!(mediaType.startsWith("image/") || mediaType.startsWith("video/") || mediaType == "application/pdf")) {
        return emptyMap()
    }
    val mark = fingerprint(file)
    fun marks() = if (busy.exists()) busy.readLines() else emptyList()
    if (mark in marks()) return emptyMap()
    busy.parentFile!!.mkdirs()
    busy.appendText("$mark\n")
    return try {
        decode(file, mediaType)
    } finally {
        busy.writeText(marks().filterNot { it == mark }.joinToString("") { "$it\n" })
    }
}

/** Changes with the file, and does not give away its name. */
fun fingerprint(file: File): String =
    MessageDigest.getInstance("SHA-256")
        .digest("${file.path}\n${file.length()}\n${file.lastModified()}".toByteArray()).hex()

private fun decode(file: File, mediaType: String): Map<ThumbnailType, ByteArray> =
    runCatching {
        when {
            mediaType.startsWith("image/") -> photo(file, mediaType)
            mediaType.startsWith("video/") -> small(ThumbnailUtils.createVideoThumbnail(file, Size(SMALL_SIDE, SMALL_SIDE), null))
            else -> small(firstPage(file))
        }
    }.getOrElse {
        // Also an OutOfMemoryError. Not the message: it can hold the file's name.
        Log.w("PDSync", "No thumbnail: ${it.javaClass.simpleName}")
        emptyMap()
    }

private fun photo(file: File, mediaType: String): Map<ThumbnailType, ByteArray> {
    var longest = 0
    // Scales while decoding, so a huge photo does not have to fit in memory. Also turns it upright.
    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        longest = max(info.size.width, info.size.height)
        val target = fit(info.size.width, info.size.height, PREVIEW_SIDE)
        decoder.setTargetSize(target.width, target.height)
    }
    val result = small(bitmap).toMutableMap()
    if (longest > PREVIEW_SIDE || mediaType != "image/jpeg" && mediaType != "image/webp") {
        encode(bitmap, PREVIEW_BYTES)?.let { result[ThumbnailType.PREVIEW] = it }
    }
    return result
}

private fun small(bitmap: Bitmap): Map<ThumbnailType, ByteArray> {
    val size = fit(bitmap.width, bitmap.height, SMALL_SIDE)
    val scaled = Bitmap.createScaledBitmap(bitmap, size.width, size.height, true)
    return encode(scaled, SMALL_BYTES)?.let { mapOf(ThumbnailType.THUMBNAIL to it) } ?: emptyMap()
}

/** Within [side] by [side], never enlarged. */
private fun fit(width: Int, height: Int, side: Int): Size {
    val scale = minOf(1f, side.toFloat() / max(width, height))
    return Size(max(1, (width * scale).toInt()), max(1, (height * scale).toInt()))
}

private fun encode(bitmap: Bitmap, limit: Int): ByteArray? {
    for (quality in intArrayOf(90, 70, 50, 30, 10)) {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, out)
        if (out.size() <= limit) return out.toByteArray()
    }
    return null
}

private fun firstPage(file: File): Bitmap =
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
        PdfRenderer(descriptor).use { pdf ->
            pdf.openPage(0).use { page ->
                // A page is measured in points, so it is drawn at the wanted size, not at its own.
                val scale = SMALL_SIDE.toFloat() / max(page.width, page.height)
                val bitmap = Bitmap.createBitmap(
                    max(1, (page.width * scale).toInt()), max(1, (page.height * scale).toInt()), Bitmap.Config.ARGB_8888,
                )
                // Pages have no background of their own.
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            }
        }
    }
