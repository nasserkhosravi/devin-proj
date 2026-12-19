package com.khosravi.devin.present.session

import android.app.Application
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import androidx.test.core.app.ApplicationProvider
import com.khosravi.devin.present.session.SessionContract.KEY_SESSION_ID
import com.khosravi.devin.present.session.SessionContract.KEY_STATUS
import com.khosravi.devin.present.testing.DevinDbFixture
import com.khosravi.devin.present.testing.FakeLogSource
import com.khosravi.devin.present.testing.MappedCallers
import com.khosravi.devin.present.testing.ProviderFixture
import com.khosravi.devin.present.testing.SessionFixture
import com.khosravi.devin.present.testing.SessionFixture.CLIENT
import com.khosravi.devin.present.testing.SessionFixture.CLIENT_UID
import com.khosravi.devin.present.testing.SessionFixture.await
import com.khosravi.devin.present.testing.SessionRequestFixture
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * How the screen recorder ends a recording when Android's encoder or the video file fails.
 *
 * Android's encoder and file are a stand-in whose output and failures a test decides, so the
 * recorder's own decisions are tried without a device: a recording that did not go as the
 * tester meant is never reported as one that did, whatever of it was started is released once,
 * and what was written is closed and kept.
 */
@RunWith(RobolectricTestRunner::class)
class ScreenRecorderTest {

    private lateinit var app: Application
    private lateinit var source: FakeLogSource
    private lateinit var controller: SessionController
    private lateinit var capture: FakeScreenCapture
    private var recorder: ScreenRecorder? = null

    /** How many times the recorder told its service that the file is closed. */
    private val endedNotifications = AtomicInteger()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        SessionFixture.forgetSharedController()
        ProviderFixture.register()
        DevinDbFixture.useInMemory(app)
        ProviderFixture.putClient(app, CLIENT)
        source = FakeLogSource()
        controller = SessionController(
            app,
            callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
            videoValidator = { true },
            reportDelayMs = 0L,
            reportLogSource = source,
        )
    }

    @After
    fun tearDown() {
        // A recorder whose file is still open is ended here, so that its thread goes with the test.
        recorder?.shutdown()
        DevinDbFixture.resetSingleton()
    }

    /** A session whose screen is being recorded, as the recorder, the tester and Devin see it. */
    private fun recording(): String {
        val started = controller.startFromRequest(SessionRequestFixture.request(), CLIENT_UID)
        assertEquals(SessionContract.STATUS_OK, started.getString(KEY_STATUS))
        val sessionId = started.getString(KEY_SESSION_ID)!!
        controller.onConsentGranted(controller.takeForConsent(requestId = null, sessionId = sessionId)!!.sessionId)
        assertEquals(SessionState.RECORDING, controller.session(sessionId)!!.state)
        return sessionId
    }

    /** The recorder of [sessionId], started, with the stand-in in place of Android's encoder and file. */
    private fun recorderFor(sessionId: String): ScreenRecorder {
        val newRecorder = ScreenRecorder(controller, controller.session(sessionId)!!, capture) { endedNotifications.incrementAndGet() }
        recorder = newRecorder
        controller.onRecorderAttached(newRecorder)
        newRecorder.start()
        await { capture.takeIf { it.started || it.stops.get() > 0 } }
        return newRecorder
    }

    /** The encoder announces its format and writes two frames; a file stands in for them. */
    private fun twoFrames(sessionId: String) {
        capture.produce(FakeScreenCapture.FormatChanged)
        capture.produce(FakeScreenCapture.Frame(1_000_000L))
        capture.produce(FakeScreenCapture.Frame(2_000_000L))
        await { capture.written.takeIf { it.size == 2 } }
        assertEquals(1, controller.session(sessionId)!!.frameCount)
        controller.videoFile(sessionId).writeBytes(ByteArray(64))
    }

    private fun ended(sessionId: String): SessionRecord = await { controller.session(sessionId)?.takeIf { it.state.isOver } }

    // --- A recording as the tester meant it ---

    @Test
    fun `a session the tester stopped is ready, with the frames the encoder wrote`() {
        val sessionId = recording()
        capture = FakeScreenCapture()
        val newRecorder = recorderFor(sessionId)
        twoFrames(sessionId)

        controller.requestStop(sessionId, StopReason.USER)
        capture.produce(FakeScreenCapture.Frame(3_000_000L, endOfStream = true))

        val ready = ended(sessionId)
        assertEquals(SessionState.READY, ready.state)
        assertEquals(StopReason.USER, ready.stopReason)
        assertNull(ready.detail)
        assertEquals(3, ready.frameCount)
        assertEquals(1_000_000L, ready.firstFramePtsUs)
        assertEquals(3_000_000L, ready.lastFramePtsUs)
        assertTrue(ready.hasVideo)
        assertEquals(listOf(1_000_000L, 2_000_000L, 3_000_000L), capture.written.toList())
        assertEquals(1, capture.stops.get())
        assertEquals(1, capture.closes.get())

        // Neither a second stop nor the service ending afterwards closes the file again.
        newRecorder.requestStop()
        newRecorder.shutdown()
        await { endedNotifications.get().takeIf { it > 0 } }
        assertEquals(1, endedNotifications.get())
        assertEquals(1, capture.closes.get())
        assertEquals(1, capture.stops.get())
        assertEquals(SessionState.READY, controller.session(sessionId)!!.state)
    }

    @Test
    fun `what the encoder gives before it announces its format is not a frame`() {
        val sessionId = recording()
        capture = FakeScreenCapture()
        recorderFor(sessionId)
        capture.produce(FakeScreenCapture.Frame(500_000L))
        await { capture.released.get().takeIf { it == 1 } }
        assertEquals("The output before the file was started was given back, not written", emptyList<Long>(), capture.written.toList())

        twoFrames(sessionId)
        assertEquals(listOf(1_000_000L, 2_000_000L), capture.written.toList())
        assertEquals(1_000_000L, controller.session(sessionId)!!.firstFramePtsUs)
    }

    @Test
    fun `the recorder measures, for each frame, how long the encoder took with it`() {
        val sessionId = recording()
        capture = FakeScreenCapture()
        recorderFor(sessionId)
        capture.produce(FakeScreenCapture.FormatChanged)
        // Stamped with the monotonic clock as they are given out, as a real encoder stamps a frame.
        repeat(3) { capture.produce(FakeScreenCapture.Frame()) }
        await { capture.written.takeIf { it.size == 3 } }

        controller.requestStop(sessionId, StopReason.USER)
        capture.produce(FakeScreenCapture.Frame(endOfStream = true))

        val lag = ended(sessionId).encoderLag!!
        assertEquals(4, lag.frames)
        // Each frame was given out the moment it was presented, so no lag is measured beyond the reading's own precision.
        assertTrue("The encoder's lag was $lag", lag.minMs >= 0L && lag.maxMs < 1_000L)
        assertTrue(lag.minMs <= lag.p50Ms && lag.p50Ms <= lag.p95Ms && lag.p95Ms <= lag.maxMs)
    }

    // --- What Android refuses ---

    @Test
    fun `an encoder that cannot start ends the session with the reason and releases what was started`() {
        val sessionId = recording()
        capture = FakeScreenCapture().apply { startFailure = IllegalStateException("Failed to configure encoder") }

        recorderFor(sessionId)

        val cancelled = ended(sessionId)
        assertEquals(SessionState.CANCELLED, cancelled.state)
        assertEquals("The recording could not start: Failed to configure encoder", cancelled.detail)
        assertEquals(0, cancelled.frameCount)
        assertEquals(1, capture.stops.get())
        assertEquals("A file that was never started is not closed", 0, capture.closes.get())
        assertFalse(controller.videoFile(sessionId).exists())
    }

    @Test
    fun `a video file that cannot be started ends the session with the reason`() {
        val sessionId = recording()
        capture = FakeScreenCapture()
        recorderFor(sessionId)
        capture.fileFailure = IllegalStateException("The video file cannot be opened")

        capture.produce(FakeScreenCapture.FormatChanged)

        val cancelled = ended(sessionId)
        assertEquals(SessionState.CANCELLED, cancelled.state)
        assertEquals("The recording stopped with an error: The video file cannot be opened", cancelled.detail)
        assertEquals(1, capture.stops.get())
        assertEquals(0, capture.closes.get())
    }

    @Test
    fun `an encoder that does not take the end of the stream ends the session as incomplete, not as ready`() {
        val sessionId = recording()
        capture = FakeScreenCapture()
        recorderFor(sessionId)
        twoFrames(sessionId)
        capture.endOfStreamFailure = RuntimeException("The encoder is in an error state")

        controller.requestStop(sessionId, StopReason.USER)

        val incomplete = ended(sessionId)
        assertEquals(SessionState.INCOMPLETE, incomplete.state)
        assertEquals("The encoder did not take the end of the stream: The encoder is in an error state", incomplete.detail)
        // What was written before is closed and kept, and the stop is still the tester's.
        assertEquals(StopReason.USER, incomplete.stopReason)
        assertEquals(2, incomplete.frameCount)
        assertTrue(incomplete.hasVideo)
        assertEquals(1, capture.closes.get())
        assertEquals(1, capture.stops.get())
    }

    @Test
    fun `an error while a frame is written keeps what was written and ends the session with the reason`() {
        val sessionId = recording()
        capture = FakeScreenCapture()
        recorderFor(sessionId)
        twoFrames(sessionId)
        capture.writeFailure = RuntimeException("No space left on device")

        capture.produce(FakeScreenCapture.Frame(3_000_000L))

        val incomplete = ended(sessionId)
        assertEquals(SessionState.INCOMPLETE, incomplete.state)
        assertEquals("The recording stopped with an error: No space left on device", incomplete.detail)
        assertEquals(2, incomplete.frameCount)
        assertEquals(1, capture.closes.get())
        assertEquals(1, capture.stops.get())
        assertEquals(1, endedNotifications.get())
    }

    @Test
    fun `a video file that cannot be closed ends the session as incomplete`() {
        val sessionId = recording()
        capture = FakeScreenCapture()
        recorderFor(sessionId)
        twoFrames(sessionId)
        capture.closeFailure = RuntimeException("The muxer did not stop")

        controller.requestStop(sessionId, StopReason.USER)
        capture.produce(FakeScreenCapture.Frame(3_000_000L, endOfStream = true))

        val incomplete = ended(sessionId)
        assertEquals(SessionState.INCOMPLETE, incomplete.state)
        assertEquals("The video file was not closed, so it cannot play: The muxer did not stop", incomplete.detail)
        assertEquals(3, incomplete.frameCount)
    }

    @Test
    fun `the recording service ending before a stop closes the file and ends the session as incomplete`() {
        val sessionId = recording()
        capture = FakeScreenCapture()
        val newRecorder = recorderFor(sessionId)
        twoFrames(sessionId)

        newRecorder.shutdown()

        val incomplete = ended(sessionId)
        assertEquals(SessionState.INCOMPLETE, incomplete.state)
        assertEquals("The recording service was stopped before the session ended", incomplete.detail)
        assertEquals(StopReason.ERROR, incomplete.stopReason)
        assertEquals(2, incomplete.frameCount)
        assertEquals(1, capture.closes.get())
        assertEquals(1, capture.stops.get())
    }
}

/**
 * Android's encoder and video file as a test decides them. What the encoder produces is given
 * by the test, and each step can be made to fail.
 */
private class FakeScreenCapture : ScreenCapture {

    sealed interface Output

    object FormatChanged : Output

    /** A frame at [ptsUs]. Without one, the frame takes the monotonic clock as it is given out, as Android's encoder stamps it. */
    class Frame(val ptsUs: Long? = null, val endOfStream: Boolean = false) : Output

    private val outputs = LinkedBlockingQueue<Output>()
    private var nextIndex = 0

    var startFailure: Exception? = null
    var fileFailure: Exception? = null
    var writeFailure: Exception? = null
    var endOfStreamFailure: Exception? = null
    var closeFailure: Exception? = null

    @Volatile
    var started = false

    val stops = AtomicInteger()
    val closes = AtomicInteger()
    val released = AtomicInteger()
    val written = CopyOnWriteArrayList<Long>()

    /** Lets the encoder produce [output] at its next call. */
    fun produce(output: Output) {
        outputs.add(output)
    }

    override fun start(callbackThread: Handler) {
        startFailure?.let { throw it }
        started = true
    }

    override fun dequeueOutput(info: MediaCodec.BufferInfo, timeoutUs: Long): Int = when (val output = outputs.poll(timeoutUs, TimeUnit.MICROSECONDS)) {
        FormatChanged -> MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
        is Frame -> {
            val ptsUs = output.ptsUs ?: (System.nanoTime() / 1_000)
            info.set(0, 1_024, ptsUs, if (output.endOfStream) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
            nextIndex++
        }
        null -> MediaCodec.INFO_TRY_AGAIN_LATER
    }

    override fun outputFormat(): MediaFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 720, 1280)

    override fun startFile(format: MediaFormat): Int {
        fileFailure?.let { throw it }
        return 0
    }

    override fun writeSample(trackIndex: Int, index: Int, info: MediaCodec.BufferInfo): Boolean {
        writeFailure?.let { throw it }
        written.add(info.presentationTimeUs)
        return true
    }

    override fun releaseOutput(index: Int) {
        released.incrementAndGet()
    }

    override fun signalEndOfStream() {
        endOfStreamFailure?.let { throw it }
    }

    override fun stopCapture() {
        stops.incrementAndGet()
    }

    override fun closeFile() {
        closes.incrementAndGet()
        closeFailure?.let { throw it }
    }
}
