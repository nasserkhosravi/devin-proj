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

    private fun nonEmptyFile(name: String = "sample.mp4"): File =
        File(app.cacheDir, name).apply { writeBytes(ByteArray(128) { 0x42 }) }

    @Test
    fun `rejects missing or empty video files without opening an extractor`() {
        val missing = File(app.cacheDir, "missing.mp4").apply { delete() }
        val empty = File(app.cacheDir, "empty.mp4").apply { writeBytes(ByteArray(0)) }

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
}

@Implements(MediaExtractor::class)
class ControllableMediaExtractorShadow {

    private var selectedTrack: Int = -1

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
    protected fun getSampleTime(): Long = sampleTimeUs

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
        var sampleBehavior: (ByteBuffer) -> Int = { 256 }

        fun reset() {
            opened.set(0)
            released.set(0)
            dataSourceFailure = null
            tracks = emptyList()
            sampleTimeUs = 0L
            sampleBehavior = { 256 }
        }
    }
}
