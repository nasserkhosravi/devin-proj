package com.khosravi.devin.present.session

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.os.Handler
import android.util.Log
import android.view.Display
import android.view.Surface
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * What the screen recorder needs from Android to put the screen into a file: an encoder that
 * takes the screen on a surface, a file to write the frames to, and the projection's virtual
 * display.
 *
 * Devin's own is [AndroidScreenCapture]. A test supplies one that decides without a device, so
 * that the recorder's handling of a failing encoder or file can be tried.
 */
internal interface ScreenCapture {
    /** Starts the encoder, opens the video file and shows the screen to the encoder. Throws when any of it fails. */
    fun start(callbackThread: Handler)

    /**
     * Asks the encoder for what it has produced since the last call, waiting up to [timeoutUs]
     * for it. Returns what [MediaCodec.dequeueOutputBuffer] returns, and fills [info].
     */
    fun dequeueOutput(info: MediaCodec.BufferInfo, timeoutUs: Long): Int

    /** The encoder's output format, which becomes the format of the file's video track. */
    fun outputFormat(): MediaFormat

    /** Adds a video track to the file and starts writing to the file. Returns the track's index. */
    fun startFile(format: MediaFormat): Int

    /**
     * Writes the encoder's output buffer at [index] to [trackIndex], then gives the buffer back
     * to the encoder. Returns whether a frame was written: the buffer holds no frame when it is
     * empty, or when the file is not started.
     */
    fun writeSample(trackIndex: Int, index: Int, info: MediaCodec.BufferInfo): Boolean

    /** Gives the encoder's output buffer at [index] back without writing it. */
    fun releaseOutput(index: Int)

    /** Asks the encoder to end the stream. Throws when the encoder does not take the request. */
    fun signalEndOfStream()

    /**
     * Ends the capture and releases the encoder. Nothing of the screen reaches the encoder after
     * it. Each part is released on its own, since one failure must not leave the rest unreleased.
     */
    fun stopCapture()

    /**
     * Writes the index of the video file, without which it does not play, and closes it. Throws
     * when the file was not closed.
     */
    fun closeFile()
}

/**
 * [ScreenCapture] as Devin's recording service uses it: Android's encoder for H.264 takes the
 * screen on the surface of a virtual display of [projection], and writes to [videoFile].
 *
 * Every method is called on the recorder's thread. When the system ends the projection, as by
 * the tester's "Stop sharing" control or a revocation, [onCaptureStopped] is called there.
 */
internal class AndroidScreenCapture(
    private val service: RecordingService,
    private val projection: MediaProjection,
    private val videoFile: File,
) : ScreenCapture {

    private var codec: MediaCodec? = null
    private var codecStarted = false
    private var muxer: MediaMuxer? = null
    private var muxerStarted = false
    private var virtualDisplay: VirtualDisplay? = null
    private var inputSurface: Surface? = null
    private var callbackRegistered = false
    private var projectionStopped = false

    /** Ends the capture when Android ends the projection, on the thread the capture was started with. */
    private val callback = object : MediaProjection.Callback() {
        override fun onStop() = onCaptureStopped()
    }

    /** What the recorder does when the system ends the capture. Set before [start]. */
    var onCaptureStopped: () -> Unit = {}

    override fun start(callbackThread: Handler) {
        try {
            projection.registerCallback(callback, callbackThread)
            callbackRegistered = true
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
            codecStarted = true
            muxer = MediaMuxer(videoFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            virtualDisplay = projection.createVirtualDisplay(
                "DevinSession",
                width,
                height,
                service.resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                callbackThread,
            ) ?: throw IllegalStateException("Android created no virtual display")
        } catch (exception: Exception) {
            stopCapture()
            throw exception
        }
    }

    override fun dequeueOutput(info: MediaCodec.BufferInfo, timeoutUs: Long): Int =
        codec?.dequeueOutputBuffer(info, timeoutUs) ?: MediaCodec.INFO_TRY_AGAIN_LATER

    override fun outputFormat(): MediaFormat = codec!!.outputFormat

    override fun startFile(format: MediaFormat): Int {
        val activeMuxer = muxer ?: throw IllegalStateException("The video muxer is not open")
        val trackIndex = activeMuxer.addTrack(format)
        activeMuxer.start()
        muxerStarted = true
        return trackIndex
    }

    override fun writeSample(trackIndex: Int, index: Int, info: MediaCodec.BufferInfo): Boolean {
        val buffer = codec!!.getOutputBuffer(index)
        val written = buffer != null && info.size > 0
        if (written) {
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            muxer!!.writeSampleData(trackIndex, buffer, info)
        }
        codec!!.releaseOutputBuffer(index, false)
        return written
    }

    override fun releaseOutput(index: Int) {
        codec?.releaseOutputBuffer(index, false)
    }

    override fun signalEndOfStream() {
        codec?.signalEndOfInputStream()
    }

    override fun stopCapture() {
        // Nothing of the screen reaches the encoder after the virtual display is released.
        virtualDisplay?.let { display ->
            virtualDisplay = null
            runCatching { display.release() }.onFailure { Log.w(TAG, "The virtual display was not released", it) }
        }
        if (callbackRegistered) {
            callbackRegistered = false
            runCatching { projection.unregisterCallback(callback) }
        }
        if (!projectionStopped) {
            projectionStopped = true
            runCatching { projection.stop() }
        }
        codec?.let { activeCodec ->
            codec = null
            if (codecStarted) {
                codecStarted = false
                runCatching { activeCodec.stop() }.onFailure { Log.w(TAG, "The encoder did not stop", it) }
            }
            runCatching { activeCodec.release() }.onFailure { Log.w(TAG, "The encoder was not released", it) }
        }
        inputSurface?.let { surface ->
            inputSurface = null
            runCatching { surface.release() }.onFailure { Log.w(TAG, "The encoder surface was not released", it) }
        }
        // If setup failed or recording stopped before startFile(), closeFile() will not run; release the unstarted muxer here once.
        if (!muxerStarted) {
            muxer?.let { unstartedMuxer ->
                muxer = null
                runCatching { unstartedMuxer.release() }.onFailure { Log.w(TAG, "The muxer was not released", it) }
            }
        }
    }

    override fun closeFile() {
        val activeMuxer = muxer ?: return
        muxer = null
        try {
            // Stopping the muxer writes the file's index. Without it the file does not play.
            if (muxerStarted) {
                muxerStarted = false
                activeMuxer.stop()
            }
        } finally {
            runCatching { activeMuxer.release() }.onFailure { Log.w(TAG, "The muxer was not released", it) }
        }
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
        private const val TAG = "ScreenCapture"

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
    }
}
