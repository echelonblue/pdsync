package nl.pdsync.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.media.ExifInterface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.proton.drive.sdk.entity.ThumbnailType
import nl.pdsync.app.proton.fingerprint
import nl.pdsync.app.proton.thumbnails
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Random

@RunWith(AndroidJUnit4::class)
class ThumbnailTest {
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "thumbs")
        .apply { mkdirs() }

    private val busy get() = File(dir, "busy")

    private fun make(file: File, mediaType: String) = thumbnails(file, mediaType, busy)

    @After fun cleanUp() { dir.deleteRecursively() }

    private fun picture(name: String, width: Int, height: Int, format: Bitmap.CompressFormat, noise: Boolean = false): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        if (noise) {
            val random = Random(1)
            val pixels = IntArray(width * height) { random.nextInt() or Color.BLACK }
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        } else {
            bitmap.eraseColor(Color.RED)
        }
        return File(dir, name).apply { outputStream().use { bitmap.compress(format, 95, it) } }
    }

    private fun size(bytes: ByteArray) = BitmapFactory.decodeByteArray(bytes, 0, bytes.size).let { it.width to it.height }

    @Test fun largePhotoGetsThumbnailAndPreview() {
        val result = make(picture("a.jpg", 4000, 3000, Bitmap.CompressFormat.JPEG), "image/jpeg")
        assertEquals(512 to 384, size(result.getValue(ThumbnailType.THUMBNAIL)))
        assertEquals(1920 to 1440, size(result.getValue(ThumbnailType.PREVIEW)))
    }

    @Test fun smallJpegGetsNoPreviewButSmallPngDoes() {
        val jpeg = make(picture("b.jpg", 300, 200, Bitmap.CompressFormat.JPEG), "image/jpeg")
        assertEquals(setOf(ThumbnailType.THUMBNAIL), jpeg.keys)
        assertEquals(300 to 200, size(jpeg.getValue(ThumbnailType.THUMBNAIL)))
        val png = make(picture("c.png", 300, 200, Bitmap.CompressFormat.PNG), "image/png")
        assertEquals(setOf(ThumbnailType.THUMBNAIL, ThumbnailType.PREVIEW), png.keys)
    }

    @Test fun hardToCompressPhotoStaysWithinTheLimits() {
        val result = make(picture("d.png", 2400, 2400, Bitmap.CompressFormat.PNG, noise = true), "image/png")
        assertTrue(result.getValue(ThumbnailType.THUMBNAIL).size <= 64 * 1024 - 512)
        result[ThumbnailType.PREVIEW]?.let { assertTrue(it.size <= 1024 * 1024 - 512) }
    }

    @Test fun rotatedPhotoIsTurnedUpright() {
        val file = picture("e.jpg", 800, 600, Bitmap.CompressFormat.JPEG)
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        assertEquals(384 to 512, size(make(file, "image/jpeg").getValue(ThumbnailType.THUMBNAIL)))
    }

    @Test fun pdfShowsItsFirstPage() {
        val document = PdfDocument()
        document.finishPage(document.startPage(PdfDocument.PageInfo.Builder(595, 842, 1).create()))
        val file = File(dir, "f.pdf").apply { outputStream().use(document::writeTo) }
        document.close()
        val small = make(file, "application/pdf").getValue(ThumbnailType.THUMBNAIL)
        assertEquals(361 to 512, size(small))
        // White paper, not the transparent black a new bitmap starts as.
        assertEquals(Color.WHITE, BitmapFactory.decodeByteArray(small, 0, small.size).getPixel(10, 10))
    }

    @Test fun videoGetsAThumbnail() {
        val file = File(dir, "g.mp4")
        record(file)
        val result = make(file, "video/mp4")
        assertEquals(setOf(ThumbnailType.THUMBNAIL), result.keys)
    }

    @Test fun unreadableFilesGoWithout() {
        val broken = File(dir, "h.jpg").apply { writeText("not a picture") }
        listOf("image/jpeg", "video/mp4", "application/pdf", "text/plain").forEach {
            assertTrue(it, make(broken, it).isEmpty())
        }
    }

    @Test fun aFileThatWasBeingReadWhenTheAppDiedIsLeftAlone() {
        val file = picture("i.jpg", 100, 100, Bitmap.CompressFormat.JPEG)
        busy.writeText(fingerprint(file) + "\n")
        assertTrue(make(file, "image/jpeg").isEmpty())
        // A changed file gets a new chance.
        file.setLastModified(file.lastModified() - 10_000)
        assertEquals(setOf(ThumbnailType.THUMBNAIL), make(file, "image/jpeg").keys)
    }

    @Test fun nothingStaysNotedAfterANormalRun() {
        make(picture("j.jpg", 100, 100, Bitmap.CompressFormat.JPEG), "image/jpeg")
        make(File(dir, "k.pdf").apply { writeText("broken") }, "application/pdf")
        assertEquals("", busy.readText())
    }

    /** A few blank frames, encoded here so that no test file has to be shipped. */
    private fun record(file: File) {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 320, 240).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 200_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 10)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()
        val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        repeat(10) {
            val canvas = surface.lockCanvas(null)
            canvas.drawColor(Color.BLUE)
            surface.unlockCanvasAndPost(canvas)
            Thread.sleep(100)
        }
        codec.signalEndOfInputStream()
        val info = MediaCodec.BufferInfo()
        var track = -1
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 1_000_000)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(codec.outputFormat)
                muxer.start()
            } else if (index >= 0) {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    muxer.writeSampleData(track, codec.getOutputBuffer(index)!!, info)
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            } else {
                error("The encoder gave nothing")
            }
        }
        muxer.stop()
        muxer.release()
        codec.stop()
        codec.release()
        surface.release()
    }
}
