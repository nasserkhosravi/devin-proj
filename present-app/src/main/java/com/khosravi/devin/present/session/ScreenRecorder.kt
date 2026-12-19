package com.khosravi.devin.present.session

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Encodes what the projection shows into an MP4 file, without sound.
 *
 * All work runs on one dedicated thread: the encoder's output is polled there, and Android's
 * projection callbacks arrive there too. A stop request only marks the end of the stream. The
 * file is closed on that thread, once, whichever path asked for the stop.
 *
 * Frame times come from the encoder. With a surface as its input, the encoder stamps each
 * frame with the moment the screen compositor handed it over, on the monotonic clock that
 * [SessionRecord.recordingStartedNanos] also uses.
 */
class ScreenRecorder(
    private val service: RecordingService,
    private val controller: SessionController,
    private val videoFile: File,
    private val projection: MediaProjection,
    private val record: SessionRecord,
) : MediaProjection.Callback(), SessionRecorder {

    override val sessionId: String = record.sessionId

    private val thread = HandlerThread("DevinScreenRecorder").also { it.start() }
    private val handler = Handler(thread.looper)

    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var inputSurface: Surface? = null
    private var trackIndex = -1
    private var muxerStarted = false

    private var frameCount = 0
    private var firstFramePtsUs: Long? = null
    private var lastFramePtsUs: Long? = null
    private var firstFrameUtcMs: Long? = null
    private var lastFrameUtcMs: Long? = null
    private var lastProgressSaveAt = 0L
    private var firstFrameSaved = false

    /** The fields below belong to the recorder thread. */
    private var endOfStreamSignaled = false
    private var endOfStreamDeadline = 0L
    private var finished = false

    fun start() = handler.post {
        try {
            startRecording()
        } catch (exception: Exception) {
            Log.e(TAG, "The recording could not start", exception)
            finish("The recording could not start: ${exception.message}")
        }
    }

    /** Asks for the stream to end. Returns at once; the file closes later on the recorder thread. */
    override fun requestStop() {
        handler.post {
            if (endOfStreamSignaled || finished) return@post
            endOfStreamSignaled = true
            endOfStreamDeadline = SystemClock.elapsedRealtime() + END_OF_STREAM_TIMEOUT_MS
            try {
                codec?.signalEndOfInputStream()
            } catch (exception: Exception) {
                Log.w(TAG, "The encoder did not take the end of the stream", exception)
                finish(null)
            }
        }
    }

    /** The service is going away: close the file now, as incomplete. */
    fun shutdown() = handler.post { if (!finished) finish(SERVICE_ENDED) }

    private fun startRecording() {
        projection.registerCallback(this, handler)
        val (width, height) = outputSize()
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate(width, height))
            setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_FRAME_INTERVAL_SECONDS)
        }
        val newCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec = newCodec
        newCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = newCodec.createInputSurface() ?: throw IllegalStateException("The encoder gave no input surface")
        inputSurface = surface
        newCodec.start()
        val newMuxer = MediaMuxer(videoFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer = newMuxer
        virtualDisplay = projection.createVirtualDisplay(
            "DevinSession",
            width,
            height,
            service.resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surface,
            null,
            handler,
        )
        lastProgressSaveAt = SystemClock.elapsedRealtime()
        handler.post(::drain)
    }

    /** Writes what the encoder has produced so far, then asks to be run again. */
    private fun drain() {
        if (finished) return
        val currentCodec = codec ?: return finish(null)
        val currentMuxer = muxer ?: return finish(null)
        val bufferInfo = MediaCodec.BufferInfo()
        try {
            // A short wait keeps the thread free for a stop request; a longer one once the end nears.
            val index = currentCodec.dequeueOutputBuffer(bufferInfo, if (endOfStreamSignaled) 20_000L else 100_000L)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    trackIndex = currentMuxer.addTrack(currentCodec.outputFormat)
                    currentMuxer.start()
                    muxerStarted = true
                }
                index >= 0 -> {
                    val buffer = currentCodec.getOutputBuffer(index)
                    // The codec configuration is already in the track; it is not a frame.
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) bufferInfo.size = 0
                    if (buffer != null && bufferInfo.size > 0 && muxerStarted) {
                        buffer.position(bufferInfo.offset)
                        buffer.limit(bufferInfo.offset + bufferInfo.size)
                        currentMuxer.writeSampleData(trackIndex, buffer, bufferInfo)
                        val nowUtc = System.currentTimeMillis()
                        if (firstFramePtsUs == null) {
                            firstFramePtsUs = bufferInfo.presentationTimeUs
                            firstFrameUtcMs = nowUtc
                        }
                        lastFramePtsUs = bufferInfo.presentationTimeUs
                        lastFrameUtcMs = nowUtc
                        frameCount++
                    }
                    currentCodec.releaseOutputBuffer(index, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return finish(null)
                }
            }
        } catch (exception: Exception) {
            Log.e(TAG, "The recording stopped with an error", exception)
            return finish("The recording stopped with an error: ${exception.message}")
        }

        saveProgressIfNeeded()
        checkMaximumDuration()
        if (endOfStreamSignaled && SystemClock.elapsedRealtime() > endOfStreamDeadline) {
            // The encoder did not announce the last frame in time. What was written is kept.
            return finish("The last frames were not written before the recorder closed")
        }
        handler.post(::drain)
    }

    private fun saveProgressIfNeeded() {
        if (frameCount == 0) return
        val now = SystemClock.elapsedRealtime()
        // The first frame is saved as soon as it exists, since it opens the report window.
        if (firstFrameSaved && now - lastProgressSaveAt < PROGRESS_INTERVAL_MS) return
        firstFrameSaved = true
        lastProgressSaveAt = now
        controller.saveProgress(
            record.copy(
                frameCount = frameCount,
                firstFramePtsUs = firstFramePtsUs,
                lastFramePtsUs = lastFramePtsUs,
                firstFrameUtcMs = firstFrameUtcMs,
                lastFrameUtcMs = lastFrameUtcMs,
            )
        )
    }

    private fun checkMaximumDuration() {
        val startedNanos = record.recordingStartedNanos ?: return
        if (System.nanoTime() - startedNanos > MAX_DURATION_NS) {
            controller.requestStop(sessionId, StopReason.MAX_DURATION)
        }
    }

    /**
     * Releases everything in the reverse order of creation, then hands the result to the controller.
     * The capture stops here: this moment is E, and it closes the report window of the session.
     */
    private fun finish(failure: String?) {
        if (finished) return
        finished = true
        // Nothing of the screen reaches the encoder after the virtual display is released.
        val captureStoppedAtUtcMs = System.currentTimeMillis()
        val captureStoppedNanos = System.nanoTime()
        // Each release is attempted on its own, since one failure must not leave the rest unreleased.
        runCatching { virtualDisplay?.release() }.onFailure { Log.w(TAG, "The virtual display was not released", it) }
        runCatching { projection.unregisterCallback(this) }
        runCatching { projection.stop() }
        runCatching { codec?.stop() }.onFailure { Log.w(TAG, "The encoder did not stop", it) }
        runCatching { codec?.release() }.onFailure { Log.w(TAG, "The encoder was not released", it) }
        runCatching { inputSurface?.release() }.onFailure { Log.w(TAG, "The encoder surface was not released", it) }
        // Stopping the muxer writes the file's index. Without it the file does not play, so a
        // failure here is reported with the recording instead of only logged.
        val fileFailure = runCatching { if (muxerStarted) muxer?.stop() }.exceptionOrNull()
        if (fileFailure != null) Log.e(TAG, "The video file was not closed", fileFailure)
        runCatching { muxer?.release() }.onFailure { Log.w(TAG, "The muxer was not released", it) }

        val result = RecordingResult(
            frameCount,
            firstFramePtsUs,
            lastFramePtsUs,
            firstFrameUtcMs,
            lastFrameUtcMs,
            captureStoppedAtUtcMs,
            captureStoppedNanos,
        )
        controller.onRecorderDetached(this)
        controller.onRecordingFinished(sessionId, result, failure ?: fileFailure?.let { "The video file was not closed, so it cannot play: ${it.message}" })
        controller.onRecordingNotificationCancelled()
        thread.quitSafely()
        service.onRecordingEnded()
    }

    // Android's projection callbacks, on the recorder thread.

    override fun onStop() {
        // The system ended the capture: the tester used its "Stop sharing" control, or Android revoked it.
        controller.requestStop(sessionId, StopReason.SYSTEM_REVOKED)
    }

    /** The screen size in the video: the real display scaled down, with both sides a multiple of 16. */
    private fun outputSize(): Pair<Int, Int> {
        val display = service.getSystemService(DisplayManager::class.java)
            .getDisplay(Display.DEFAULT_DISPLAY)
        val width = display?.mode?.physicalWidth ?: DEFAULT_WIDTH
        val height = display?.mode?.physicalHeight ?: DEFAULT_HEIGHT
        val scale = min(1f, MAX_LONGER_SIDE.toFloat() / max(width, height))
        return align(width * scale) to align(height * scale)
    }

    private fun align(pixels: Float): Int = max(16, (pixels / 16).roundToInt() * 16)

    private fun bitRate(width: Int, height: Int): Int =
        (width.toLong() * height * FRAME_RATE * BITS_PER_PIXEL).roundToInt().coerceIn(MIN_BIT_RATE, MAX_BIT_RATE)

    private companion object {
        private const val TAG = "ScreenRecorder"

        private const val FRAME_RATE = 30
        private const val KEY_FRAME_INTERVAL_SECONDS = 2

        /** Longer side of the video. A larger screen is scaled down, with its layout unchanged. */
        private const val MAX_LONGER_SIDE = 1280
        private const val DEFAULT_WIDTH = 720
        private const val DEFAULT_HEIGHT = 1280

        /** Bits per pixel and frame: 0.12 keeps text readable in a mostly static screen. */
        private const val BITS_PER_PIXEL = 0.12
        private const val MIN_BIT_RATE = 1_500_000
        private const val MAX_BIT_RATE = 8_000_000

        private const val PROGRESS_INTERVAL_MS = 5_000L
        private const val MAX_DURATION_NS = 10L * 60 * 1_000_000_000L
        private const val END_OF_STREAM_TIMEOUT_MS = 1_500L
        private const val SERVICE_ENDED = "The recording service was stopped before the session ended"
    }
}
