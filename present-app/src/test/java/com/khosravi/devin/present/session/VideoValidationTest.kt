package com.khosravi.devin.present.session

import android.app.Application
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ControllableMediaExtractorShadow::class])
class VideoValidationTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        ControllableMediaExtractorShadow.reset()
    }

    private fun nonEmptyFile(name: String = "sample.mp4", size: Int = 128): File =
        File(app.cacheDir, name).apply { writeBytes(ByteArray(size) { 0x42 }) }

    @Test
    fun `rejects missing or empty video files without opening an extractor`() {
        val missing = File(app.cacheDir, "missing.mp4").apply { delete() }
        val empty = nonEmptyFile("empty.mp4", 0)

        assertFalse(VideoValidation.hasVideoTrack(missing))
        assertFalse(VideoValidation.hasVideoTrack(empty))
        assertEquals(0, ControllableMediaExtractorShadow.opened.get())
    }

    @Test
    fun `rejects nonempty truncated file when setDataSource fails or has no video track`() {
        val corrupt = nonEmptyFile("corrupt.mp4")
        ControllableMediaExtractorShadow.dataSourceFailure = IOException("moov atom missing")
        assertFalse(VideoValidation.hasVideoTrack(corrupt))
        assertEquals(1, ControllableMediaExtractorShadow.released.get())

        ControllableMediaExtractorShadow.reset()
        ControllableMediaExtractorShadow.tracks = listOf(
            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 44_100, 1),
        )
        assertFalse(VideoValidation.hasVideoTrack(corrupt))
        assertEquals(1, ControllableMediaExtractorShadow.released.get())
    }

    @Test
    fun `rejects valid video track when sample read hits end of stream or empty sample`() {
        val file = nonEmptyFile("track-without-sample.mp4")
        ControllableMediaExtractorShadow.tracks = listOf(
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 720, 1280),
        )
        ControllableMediaExtractorShadow.sampleBehavior = { -1 }
        assertFalse(VideoValidation.hasVideoTrack(file))

        ControllableMediaExtractorShadow.sampleBehavior = { 0 }
        assertFalse(VideoValidation.hasVideoTrack(file))
    }

    @Test
    fun `rejects valid video track followed by a sample-read exception`() {
        val file = nonEmptyFile("truncated-sample.mp4")
        ControllableMediaExtractorShadow.tracks = listOf(
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 720, 1280),
        )
        ControllableMediaExtractorShadow.sampleBehavior = {
            throw IOException("Truncated H.264 sample payload")
        }

        assertFalse(
            "A nonempty file whose first video sample throws on read must be rejected",
            VideoValidation.hasVideoTrack(file),
        )
        assertEquals(1, ControllableMediaExtractorShadow.released.get())
    }

    @Test
    fun `retries with max sample buffer when default buffer is too small and rejects if still unreadable`() {
        val file = nonEmptyFile("large-keyframe.mp4")
        ControllableMediaExtractorShadow.tracks = listOf(
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1080, 1920),
        )
        ControllableMediaExtractorShadow.sampleBehavior = { buffer ->
            if (buffer.capacity() < 8 * 1024 * 1024) {
                throw IllegalArgumentException("Sample exceeds 4 MB default buffer")
            }
            buffer.put(ByteArray(1024))
            1024
        }

        assertTrue(VideoValidation.hasVideoTrack(file))

        ControllableMediaExtractorShadow.sampleBehavior = {
            throw IllegalArgumentException("Corrupt sample size larger than maximum buffer")
        }
        assertFalse(VideoValidation.hasVideoTrack(file))
    }

    @Test
    fun `accepts valid video track with readable sample and non-negative timestamp`() {
        val file = nonEmptyFile("playable.mp4")
        ControllableMediaExtractorShadow.tracks = listOf(
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 720, 1280).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65_536)
            },
        )
        ControllableMediaExtractorShadow.sampleTimeUs = 0L
        ControllableMediaExtractorShadow.sampleBehavior = { buffer ->
            buffer.put(ByteArray(512))
            512
        }

        assertTrue(VideoValidation.hasVideoTrack(file))
        assertEquals(1, ControllableMediaExtractorShadow.released.get())
    }

    // --- APP-03: byte-count parity and all later samples must be checked ---

    private fun videoFormat(): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 720, 1280)

    @Test
    fun `rejects valid first sample when a later sample throws an IOException`() {
        val file = nonEmptyFile("later-read-error.mp4", 4096)
        ControllableMediaExtractorShadow.tracks = listOf(videoFormat())
        val cursor = AtomicInteger(0)
        ControllableMediaExtractorShadow.sampleBehavior = { buffer ->
            when (cursor.get()) {
                0 -> {
                    buffer.put(ByteArray(512))
                    512
                }
                1 -> throw IOException("Later H.264 sample payload unreadable")
                else -> -1
            }
        }
        ControllableMediaExtractorShadow.advanceBehavior = {
            cursor.incrementAndGet()
            cursor.get() <= 1
        }
        ControllableMediaExtractorShadow.sampleTimeSupplier = {
            if (cursor.get() <= 1) cursor.get() * 33_333L else -1L
        }

        assertFalse(
            "A file with a valid first sample and an exception on sample 2 must be rejected",
            VideoValidation.hasVideoTrack(file, file.length(), 2),
        )
        assertEquals(1, ControllableMediaExtractorShadow.released.get())
    }

    @Test
    fun `rejects short tail when file byte count differs from finalized byte count`() {
        val file = nonEmptyFile("short-tail.mp4", 3000)
        ControllableMediaExtractorShadow.tracks = listOf(videoFormat())
        ControllableMediaExtractorShadow.sampleBehavior = { buffer ->
            buffer.put(ByteArray(256))
            256
        }

        assertFalse(
            "Truncated byte count must be rejected even when the first sample is readable",
            VideoValidation.hasVideoTrack(file, 8192L, 30),
        )
        assertEquals(1, ControllableMediaExtractorShadow.released.get())
    }

    @Test
    fun `rejects same-size corruption when a later sample fails to read`() {
        val file = nonEmptyFile("same-size-corrupt.mp4", 8192)
        ControllableMediaExtractorShadow.tracks = listOf(videoFormat())
        val cursor = AtomicInteger(0)
        ControllableMediaExtractorShadow.sampleBehavior = {
            if (cursor.get() < 3) {
                256
            } else {
                throw IllegalArgumentException("Corrupt access unit at sample 3")
            }
        }
        ControllableMediaExtractorShadow.advanceBehavior = {
            cursor.incrementAndGet()
            cursor.get() <= 3
        }
        ControllableMediaExtractorShadow.sampleTimeSupplier = {
            if (cursor.get() <= 3) cursor.get() * 33_333L else -1L
        }

        assertFalse(
            "Same-size corruption in a later sample must be detected by the reader",
            VideoValidation.hasVideoTrack(file, file.length(), 10),
        )
        assertEquals(1, ControllableMediaExtractorShadow.released.get())
    }

    @Test
    fun `rejects premature end of samples before clean EOF when expected frames are not reached`() {
        val file = nonEmptyFile("premature-end.mp4", 8192)
        ControllableMediaExtractorShadow.tracks = listOf(videoFormat())
        val cursor = AtomicInteger(0)
        ControllableMediaExtractorShadow.sampleBehavior = { 512 }
        ControllableMediaExtractorShadow.advanceBehavior = {
            cursor.incrementAndGet()
            cursor.get() < 3 // only 3 samples exist, while 30 were recorded
        }
        ControllableMediaExtractorShadow.sampleTimeSupplier = {
            if (cursor.get() < 3) cursor.get() * 33_333L else -1L
        }

        assertFalse(
            "Premature end with fewer readable samples than recorded frames must be rejected",
            VideoValidation.hasVideoTrack(file, 0L, 30),
        )
        assertEquals(1, ControllableMediaExtractorShadow.released.get())
    }

    @Test
    fun `rejects advance returning false while sampleTime still reports a valid timestamp`() {
        val file = nonEmptyFile("stalled-reader.mp4", 8192)
        ControllableMediaExtractorShadow.tracks = listOf(videoFormat())
        ControllableMediaExtractorShadow.sampleBehavior = { 512 }
        ControllableMediaExtractorShadow.advanceBehavior = { false }
        ControllableMediaExtractorShadow.stalledTimeUs = 12_345L

        assertFalse(VideoValidation.hasVideoTrack(file, file.length(), 1))
        assertEquals(1, ControllableMediaExtractorShadow.released.get())
    }

    @Test
    fun `accepts valid short media and legacy unknown byte count through clean EOF`() {
        val file = nonEmptyFile("short-valid.mp4", 4096)
        ControllableMediaExtractorShadow.tracks = listOf(videoFormat())
        val cursor = AtomicInteger(0)
        ControllableMediaExtractorShadow.sampleBehavior = { 512 }
        ControllableMediaExtractorShadow.advanceBehavior = {
            cursor.incrementAndGet()
            cursor.get() < 2
        }
        ControllableMediaExtractorShadow.sampleTimeSupplier = {
            if (cursor.get() < 2) cursor.get() * 33_333L else -1L
        }

        assertTrue(VideoValidation.hasVideoTrack(file, file.length(), 2))
        cursor.set(0)
        assertTrue("Legacy unknown size must accept a clean full read", VideoValidation.hasVideoTrack(file, 0L, 0))
        assertEquals("Extractor must be released on every validation path", ControllableMediaExtractorShadow.opened.get(), ControllableMediaExtractorShadow.released.get())
    }

    // --- Focused fix 4: Maximum sample buffer exhaustion is a resource limit (Inconclusive) ---

    @Test
    fun `returns inconclusive when initial max sample buffer cannot read a sample`() {
        val maxBuffer = 16 * 1024 * 1024
        val file = nonEmptyFile("initial-max-buffer.mp4", 2048)
        ControllableMediaExtractorShadow.tracks = listOf(
            videoFormat().apply { setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxBuffer) },
        )
        val seenCapacities = ArrayList<Int>()
        ControllableMediaExtractorShadow.sampleBehavior = { buffer ->
            seenCapacities.add(buffer.capacity())
            throw IllegalArgumentException("Sample exceeds 16 MiB ceiling")
        }

        val outcome = VideoValidation.validate(file, file.length(), 1)
        assertTrue("Exhausting initial max buffer must be Inconclusive, was $outcome", outcome is VideoValidationResult.Inconclusive)
        assertEquals("Must not resize or retry when already at max buffer", listOf(maxBuffer), seenCapacities)
        assertEquals(1, ControllableMediaExtractorShadow.released.get())
    }

    @Test
    fun `returns inconclusive when sample remains unreadable after resizing to max buffer`() {
        val maxBuffer = 16 * 1024 * 1024
        val file = nonEmptyFile("resized-max-buffer.mp4", 2048)
        ControllableMediaExtractorShadow.tracks = listOf(videoFormat())
        val seenCapacities = ArrayList<Int>()
        ControllableMediaExtractorShadow.sampleBehavior = { buffer ->
            seenCapacities.add(buffer.capacity())
            throw IllegalArgumentException("Sample exceeds buffer capacity ${buffer.capacity()}")
        }

        val outcome = VideoValidation.validate(file, file.length(), 1)
        assertTrue("Exhausting resized max buffer must be Inconclusive, was $outcome", outcome is VideoValidationResult.Inconclusive)
        assertEquals("Must retry exactly once at the 16 MiB cap", listOf(4 * 1024 * 1024, maxBuffer), seenCapacities)
        assertEquals(1, ControllableMediaExtractorShadow.released.get())
    }

    @Test
    fun `returns invalid for proven truncation as negative control`() {
        val file = nonEmptyFile("proven-truncated.mp4", 2048)
        ControllableMediaExtractorShadow.tracks = listOf(videoFormat())
        ControllableMediaExtractorShadow.sampleBehavior = { -1 }

        val outcome = VideoValidation.validate(file, file.length(), 1)
        assertTrue("Empty/truncated sample sequence must remain Invalid, was $outcome", outcome is VideoValidationResult.Invalid)
        assertEquals(1, ControllableMediaExtractorShadow.released.get())
    }
}

@Implements(MediaExtractor::class)
class ControllableMediaExtractorShadow {

    private var selectedTrack: Int = -1
    private var reachedCleanEnd: Boolean = false

    @Implementation
    protected fun setDataSource(path: String) {
        opened.incrementAndGet()
        dataSourceFailure?.let { throw it }
    }

    @Implementation
    protected fun getTrackCount(): Int = tracks.size

    @Implementation
    protected fun getTrackFormat(index: Int): MediaFormat = tracks[index]

    @Implementation
    protected fun selectTrack(index: Int) {
        selectedTrack = index
    }

    @Implementation
    protected fun readSampleData(byteBuf: ByteBuffer, offset: Int): Int {
        check(selectedTrack >= 0) { "No track selected" }
        return sampleBehavior(byteBuf)
    }

    @Implementation
    protected fun advance(): Boolean {
        val hasNext = advanceBehavior()
        if (!hasNext) reachedCleanEnd = true
        return hasNext
    }

    @Implementation
    protected fun getSampleTime(): Long {
        if (reachedCleanEnd && stalledTimeUs == null) return -1L
        return sampleTimeSupplier?.invoke() ?: (stalledTimeUs ?: sampleTimeUs)
    }

    @Implementation
    protected fun release() {
        released.incrementAndGet()
    }

    companion object {
        val opened = AtomicInteger()
        val released = AtomicInteger()
        var dataSourceFailure: Exception? = null
        var tracks: List<MediaFormat> = emptyList()
        var sampleTimeUs: Long = 0L
        var stalledTimeUs: Long? = null
        var sampleTimeSupplier: (() -> Long)? = null
        var sampleBehavior: (ByteBuffer) -> Int = { 256 }
        var advanceBehavior: () -> Boolean = { false }

        fun reset() {
            opened.set(0)
            released.set(0)
            dataSourceFailure = null
            tracks = emptyList()
            sampleTimeUs = 0L
            stalledTimeUs = null
            sampleTimeSupplier = null
            sampleBehavior = { 256 }
            advanceBehavior = { false }
        }
    }
}
