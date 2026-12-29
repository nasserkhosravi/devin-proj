package com.khosravi.devin.present.session

import android.media.MediaCodec
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * Encodes what the projection shows into an MP4 file, without sound. Android does the encoding
 * through [capture]; this class decides when the stream ends and what to tell the controller.
 *
 * All work runs on one dedicated thread: the encoder's output is polled there, and Android's
 * projection callbacks arrive there too. A stop request only marks the end of the stream. The
 * file is closed on that thread, once, whichever path asked for the stop.
 *
 * Frame times come from the encoder. With a surface as its input, the encoder stamps each
 * frame with the moment the screen compositor handed it over, on the monotonic clock that
 * [SessionRecord.recordingStartedNanos] also uses.
 */
internal class ScreenRecorder(
    private val controller: SessionController,
    private val record: SessionRecord,
    private val capture: ScreenCapture,
    /** Called on the recorder thread once the video file is closed and the controller was told. */
    private val onEnded: () -> Unit,
) : SessionRecorder {

    override val sessionId: String = record.sessionId

    private val thread = HandlerThread("DevinScreenRecorder").also { it.start() }
    private val handler = Handler(thread.looper)

    private var trackIndex = -1
    private var fileStarted = false

    private var frameCount = 0
    private var firstFramePtsUs: Long? = null
    private var lastFramePtsUs: Long? = null
    private var firstFrameUtcMs: Long? = null
    private var lastFrameUtcMs: Long? = null
    private var lastProgressSaveAt = 0L
    private var firstFrameSaved = false

    /** How long the encoder took with each frame it wrote; kept to explain the timing of the report. */
    private val encoderLag = EncoderLagMeasure()

    /** The fields below belong to the recorder thread. */
    private var endOfStreamSignaled = false
    private var endOfStreamDeadline = 0L
    private var finished = false

    fun start() = handler.post {
        try {
            capture.start(handler)
            lastProgressSaveAt = SystemClock.elapsedRealtime()
            handler.post(::drain)
        } catch (exception: Exception) {
            // Whatever was started is released, and the session ends with the reason.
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
                capture.signalEndOfStream()
            } catch (exception: Exception) {
                // The encoder will not write the last frame, so the recording is not the one the
                // tester asked for: the file is closed with what it holds, and the session says so.
                Log.w(TAG, "The encoder did not take the end of the stream", exception)
                finish("The encoder did not take the end of the stream: ${exception.message}")
            }
        }
    }

    /** The service is going away: close the file now, as incomplete. */
    fun shutdown() = handler.post { if (!finished) finish(SERVICE_ENDED) }

    /** Writes what the encoder has produced so far, then asks to be run again. */
    private fun drain() {
        if (finished) return
        val bufferInfo = MediaCodec.BufferInfo()
        try {
            // A short wait keeps the thread free for a stop request; a longer one once the end nears.
            val index = capture.dequeueOutput(bufferInfo, if (endOfStreamSignaled) 20_000L else 100_000L)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    trackIndex = capture.startFile(capture.outputFormat())
                    fileStarted = true
                }
                index >= 0 -> {
                    // The codec configuration is already in the track; it is not a frame.
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) bufferInfo.size = 0
                    // A frame that comes before the file is started has no track to go to.
                    val hasFrame = fileStarted && bufferInfo.size > 0
                    val written = hasFrame && capture.writeSample(trackIndex, index, bufferInfo)
                    if (!hasFrame) capture.releaseOutput(index)
                    if (written) {
                        val nowUtc = System.currentTimeMillis()
                        // The frame's presentation time and this reading are both on the device's
                        // monotonic clock: their difference is how long the encoder took with it.
                        encoderLag.add(System.nanoTime() / 1_000 - bufferInfo.presentationTimeUs)
                        if (firstFramePtsUs == null) {
                            firstFramePtsUs = bufferInfo.presentationTimeUs
                            firstFrameUtcMs = nowUtc
                        }
                        lastFramePtsUs = bufferInfo.presentationTimeUs
                        lastFrameUtcMs = nowUtc
                        frameCount++
                    }
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return finish(null)
                }
            }
        } catch (exception: Exception) {
            // The encoder or the file failed. What was written is closed and kept, and the session says what went wrong.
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
     * Ends the capture, closes the file and hands the result to the controller. It runs once,
     * whichever path asks for it first: a stop, an error, or the service going away.
     *
     * The capture stops here: this moment is E, and it closes the report window of the session.
     * A file that was started is closed, so that what was written of it plays; when that fails,
     * the recording is reported as failed, since a file without its index does not play.
     */
    private fun finish(failure: String?) {
        if (finished) return
        finished = true
        val captureStoppedAtUtcMs = System.currentTimeMillis()
        val captureStoppedNanos = System.nanoTime()
        capture.stopCapture()
        val fileFailure = if (fileStarted) {
            runCatching { capture.closeFile() }
                .onFailure { Log.e(TAG, "The video file was not closed", it) }
                .exceptionOrNull()
        } else {
            null
        }
        val result = RecordingResult(
            frameCount,
            firstFramePtsUs,
            lastFramePtsUs,
            firstFrameUtcMs,
            lastFrameUtcMs,
            captureStoppedAtUtcMs,
            captureStoppedNanos,
            encoderLag.toLag(),
        )
        controller.onRecorderDetached(this)
        controller.onRecordingFinished(sessionId, result, failure ?: fileFailure?.let { "The video file was not closed, so it cannot play: ${it.message}" })
        controller.onRecordingNotificationCancelled()
        thread.quitSafely()
        onEnded()
    }

    private companion object {
        private const val TAG = "ScreenRecorder"

        private const val PROGRESS_INTERVAL_MS = 5_000L
        private const val MAX_DURATION_NS = 10L * 60 * 1_000_000_000L
        private const val END_OF_STREAM_TIMEOUT_MS = 1_500L
        private const val SERVICE_ENDED = "The recording service was stopped before the session ended"
    }
}

/** The recorder Devin's recording service uses: Android encodes what [projection] shows into [videoFile]. */
internal fun screenRecorderOf(
    service: RecordingService,
    controller: SessionController,
    videoFile: File,
    projection: android.media.projection.MediaProjection,
    record: SessionRecord,
    onEnded: () -> Unit,
): ScreenRecorder {
    val capture = AndroidScreenCapture(service, projection, videoFile)
    val recorder = ScreenRecorder(controller, record, capture, onEnded)
    // The system ended the capture: the tester used its "Stop sharing" control, or Android revoked it.
    capture.onCaptureStopped = { controller.requestStop(record.sessionId, StopReason.SYSTEM_REVOKED) }
    return recorder
}
