package com.khosravi.devin.present.session

import android.app.Application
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
import com.khosravi.devin.present.testing.SessionFixture.FIRST_FRAME_UTC_MS
import com.khosravi.devin.present.testing.SessionFixture.at
import com.khosravi.devin.present.testing.SessionFixture.await
import com.khosravi.devin.present.testing.SessionFixture.recorded
import com.khosravi.devin.present.testing.SessionRequestFixture
import com.khosravi.devin.present.testing.SessionRows.event
import com.khosravi.devin.present.testing.SessionRows.request
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.CountDownLatch

/**
 * How a session ends, from the moment its video is closed to its report.
 *
 * The report is made only after the video is closed, and the session stays open, as
 * `FINALIZING`, until its report is written and read back. A report that cannot be made leaves
 * the session incomplete with the reason, and with its video: never a session that looks complete
 * with an empty report. The store of the client app is a stand-in, so that a test can make it
 * fail or answer slowly; the sessions are stored in real files.
 */
@RunWith(RobolectricTestRunner::class)
class SessionCompletionTest {

    private lateinit var app: Application
    private lateinit var store: SessionStore
    private lateinit var source: FakeLogSource
    private lateinit var controller: SessionController
    private lateinit var recorder: FakeRecorder

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        SessionFixture.forgetSharedController()
        ProviderFixture.register()
        DevinDbFixture.useInMemory(app)
        ProviderFixture.putClient(app, CLIENT)
        store = SessionStore(app.filesDir.resolve("sessions"))
        source = FakeLogSource()
        newController()
    }

    @After
    fun tearDown() {
        DevinDbFixture.resetSingleton()
    }

    /** A new controller, as Devin has one in each of its processes. */
    private fun newController(reportDelayMs: Long = 0L) {
        controller = SessionController(
            app,
            callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
            videoValidator = { true },
            reportDelayMs = reportDelayMs,
            reportLogSource = source,
        )
    }

    /** A session whose screen is being recorded, as the recorder, the tester and Devin see it. */
    private fun recording(): String {
        val started = controller.startFromRequest(SessionRequestFixture.request(), CLIENT_UID)
        assertEquals(SessionContract.STATUS_OK, started.getString(KEY_STATUS))
        val sessionId = started.getString(KEY_SESSION_ID)!!
        controller.onConsentGranted(controller.takeForConsent(requestId = null, sessionId = sessionId)!!.sessionId)
        recorder = FakeRecorder(sessionId)
        controller.onRecorderAttached(recorder)
        assertEquals(SessionState.RECORDING, controller.session(sessionId)!!.state)
        return sessionId
    }

    /** The tester stops the session, and the recorder closes the file and reports back. */
    private fun stopByTester(sessionId: String) {
        // The file is closed and holds frames, as the recorder leaves it.
        controller.videoFile(sessionId).writeBytes(ByteArray(64))
        controller.requestStop(sessionId, StopReason.USER)
        val now = System.currentTimeMillis()
        controller.onRecordingFinished(
            sessionId,
            RecordingResult(
                frameCount = 300,
                firstFramePtsUs = 1_000_000L,
                lastFramePtsUs = 21_000_000L,
                firstFrameUtcMs = now - 20_000L,
                lastFrameUtcMs = now - 1_000L,
                captureStoppedAtUtcMs = now,
                captureStoppedNanos = System.nanoTime(),
            ),
            failure = null,
        )
    }

    private fun ended(sessionId: String): SessionRecord = await { controller.session(sessionId)?.takeIf { it.state.isOver } }

    private fun filesOf(sessionId: String) = store.sessionDir(sessionId).listFiles()!!.map { it.name }.toSet()

    // --- A session as the tester meant it ---

    @Test
    fun `a session the tester stopped is ready once its report is written`() {
        val sessionId = recording()
        val now = System.currentTimeMillis()
        source.events = listOf(event(1, now - 10_000L))

        stopByTester(sessionId)

        assertEquals(SessionState.READY, ended(sessionId).state)
        val ready = controller.session(sessionId)!!
        assertNull(ready.reportFailure)
        assertNull(ready.detail)
        assertEquals(StopReason.USER, ready.stopReason)
        assertTrue(ready.hasVideo)
        assertTrue(store.reportFile(sessionId).exists())
        assertTrue(store.harFile(sessionId).exists())
        assertEquals(1, controller.reportSummary(sessionId)!!.eventsInWindow)
        // Asking twice to stop finalizes the video once.
        assertEquals(1, recorder.stopRequests)
    }

    @Test
    fun `the report waits for lines still on their way to Devin`() {
        newController(reportDelayMs = 400L)
        val sessionId = recording()

        stopByTester(sessionId)

        assertEquals(SessionState.FINALIZING, controller.session(sessionId)!!.state)
        // A moment after the capture stopped the report is not made yet.
        Thread.sleep(100L)
        assertFalse(store.reportFile(sessionId).exists())
        assertEquals(SessionState.READY, ended(sessionId).state)
    }

    @Test
    fun `while the report is being made no other session starts`() {
        val sessionId = recording()
        val release = CountDownLatch(1)
        source.heldBy = release

        stopByTester(sessionId)
        await { source.asks.takeIf { it.isNotEmpty() } }

        assertEquals(SessionState.FINALIZING, controller.session(sessionId)!!.state)
        assertEquals(
            SessionContract.STATUS_DUPLICATE,
            controller.startFromRequest(SessionRequestFixture.request(requestId = "another-request"), CLIENT_UID)
                .getString(KEY_STATUS),
        )
        assertNull(controller.startFromDevin(CLIENT))

        release.countDown()
        assertEquals(SessionState.READY, ended(sessionId).state)
    }

    @Test
    fun `a second stop while the report is being made, or after it, changes nothing`() {
        val sessionId = recording()
        val release = CountDownLatch(1)
        source.heldBy = release
        stopByTester(sessionId)
        await { source.asks.takeIf { it.isNotEmpty() } }

        // The tester taps Stop again while the report is still being made: the recorder, which is
        // already closing the file, is not asked again and the session goes on as it was.
        controller.requestStop(sessionId, StopReason.USER)
        controller.requestStop(sessionId, StopReason.USER)
        assertEquals(SessionState.FINALIZING, controller.session(sessionId)!!.state)
        assertEquals(1, recorder.stopRequests)

        release.countDown()
        assertEquals(SessionState.READY, ended(sessionId).state)

        // A stop that arrives after the session is over reads nothing and writes no second report:
        // the folder holds the record, the video and one report, with no temporary file left.
        val readsBefore = source.asks
        controller.requestStop(sessionId, StopReason.USER)
        Thread.sleep(100L)
        assertEquals(readsBefore, source.asks)
        assertEquals(SessionState.READY, controller.session(sessionId)!!.state)
        assertEquals(
            setOf("session.json", "screen.mp4", "report.json", "network.har"),
            filesOf(sessionId),
        )
    }

    @Test
    fun `a session with no frame is cancelled and has no report`() {
        val sessionId = recording()
        controller.requestStop(sessionId, StopReason.USER)
        controller.onRecordingFinished(sessionId, RecordingResult(0, null, null, null, null, null, null), null)

        val cancelled = controller.session(sessionId)!!
        assertEquals(SessionState.CANCELLED, cancelled.state)
        assertEquals("No frame was recorded", cancelled.detail)
        assertFalse(store.reportFile(sessionId).exists())
        assertFalse(controller.videoFile(sessionId).exists())
    }

    // --- A report that could not be made ---

    @Test
    fun `a report whose log store cannot be read leaves the session incomplete with the reason`() {
        val sessionId = recording()
        source.readError = "database is locked"

        stopByTester(sessionId)

        val incomplete = ended(sessionId)
        assertEquals(SessionState.INCOMPLETE, incomplete.state)
        assertTrue(incomplete.reportFailure!!.contains("database is locked"))
        // The recording itself went as intended: its reason is kept apart from the report's.
        assertNull(incomplete.detail)
        assertEquals(StopReason.USER, incomplete.stopReason)
        assertFalse(store.reportFile(sessionId).exists())
        assertFalse(store.harFile(sessionId).exists())
        assertNull(controller.reportSummary(sessionId))
        // The video is kept, and nothing half-written is left behind.
        assertTrue(controller.videoFile(sessionId).exists())
        assertFalse(filesOf(sessionId).any { it.endsWith(".tmp") })
        // The session is over, so the next one is not blocked.
        assertNotNull(controller.startFromDevin(CLIENT))
    }

    @Test
    fun `the tester can have the report of a failed session built again`() {
        val sessionId = recording()
        source.readError = "database is locked"
        stopByTester(sessionId)
        assertEquals(SessionState.INCOMPLETE, ended(sessionId).state)

        // The store of the app can be read again, and the tester asks for the report.
        source.readError = null
        val now = System.currentTimeMillis()
        source.events = listOf(event(1, now - 10_000L))
        controller.buildReport(sessionId)

        val ready = await { controller.session(sessionId)?.takeIf { it.state == SessionState.READY } }
        assertNull(ready.reportFailure)
        assertNull(ready.detail)
        assertEquals(1, controller.reportSummary(sessionId)!!.eventsInWindow)
        assertTrue(store.reportFile(sessionId).exists())
    }

    @Test
    fun `a session that has its report is not built again`() {
        val sessionId = recording()
        stopByTester(sessionId)
        assertEquals(SessionState.READY, ended(sessionId).state)
        val reportBefore = store.reportFile(sessionId).readText()

        controller.buildReport(sessionId)
        Thread.sleep(100L)

        assertEquals(reportBefore, store.reportFile(sessionId).readText())
    }

    // --- Devin was stopped before a session was complete ---

    @Test
    fun `a session whose video was closed gets its report when Devin next starts`() {
        // Devin's process ended after the capture stopped and before the report was made.
        val waiting = recorded(sessionId = "session-waiting")
        // And one whose report had failed, in an earlier Devin.
        val failed = recorded(sessionId = "session-failed", state = SessionState.INCOMPLETE)
            .copy(reportFailure = "The report could not be built: database is locked")
        listOf(waiting, failed).forEach { session ->
            store.save(session)
            store.videoFile(session.sessionId).writeBytes(ByteArray(64))
        }

        newController()
        controller.recoverInterruptedSessions()

        listOf(waiting, failed).forEach { session ->
            val ready = await { controller.session(session.sessionId)?.takeIf { it.state == SessionState.READY } }
            assertNull(ready.reportFailure)
            assertTrue(store.reportFile(session.sessionId).exists())
        }
    }

    @Test
    fun `a recording interrupted by Devin's stop ends incomplete, with a report`() {
        val sessionId = recording()
        // What the recorder had saved when Devin's process ended.
        val now = System.currentTimeMillis()
        controller.videoFile(sessionId).writeBytes(ByteArray(64))
        controller.saveProgress(
            controller.session(sessionId)!!.copy(
                frameCount = 120,
                firstFrameUtcMs = now - 20_000L,
                firstFramePtsUs = 1_000_000L,
                lastFrameUtcMs = now - 1_000L,
                lastFramePtsUs = 20_000_000L,
            ),
        )

        newController()
        controller.recoverInterruptedSessions()

        val incomplete = ended(sessionId)
        assertEquals(SessionState.INCOMPLETE, incomplete.state)
        assertEquals(StopReason.PROCESS_DEATH, incomplete.stopReason)
        assertEquals("Devin was stopped before the session ended.", incomplete.detail)
        assertNull(incomplete.reportFailure)
        assertTrue(store.reportFile(sessionId).exists())
        // The end of the window is an estimate, since no recorder reported the stop.
        assertTrue(controller.reportSummary(sessionId)!!.stopIsEstimated)
    }

    @Test
    fun `a request waiting for consent when Devin was stopped is cancelled`() {
        val started = controller.startFromRequest(SessionRequestFixture.request(), CLIENT_UID)
        val sessionId = started.getString(KEY_SESSION_ID)!!

        newController()
        controller.recoverInterruptedSessions()

        val cancelled = controller.session(sessionId)!!
        assertEquals(SessionState.CANCELLED, cancelled.state)
        assertEquals(StopReason.EXPIRED, cancelled.stopReason)
        assertFalse(store.reportFile(sessionId).exists())
    }

    // --- A report that did not complete in time ---

    @Test
    fun `a report that does not complete in time ends the session, and is accepted when it comes`() {
        // Devin was stopped while this report was being made, more than a minute ago.
        val stuck = recorded(sessionId = "session-stuck", captureStoppedAtUtcMs = System.currentTimeMillis() - 120_000L)
        store.save(stuck)
        store.videoFile(stuck.sessionId).writeBytes(ByteArray(64))
        val release = CountDownLatch(1)
        source.heldBy = release

        newController()
        controller.recoverInterruptedSessions()
        await { source.asks.takeIf { it.isNotEmpty() } }

        // The session that blocks new ones for too long is ended, and says why it has no report.
        val next = controller.startFromDevin(CLIENT)
        val endedEarly = controller.session(stuck.sessionId)!!
        assertEquals(SessionState.INCOMPLETE, endedEarly.state)
        assertEquals("The report was not completed in time.", endedEarly.reportFailure)
        assertNotNull("A new session was blocked", next)

        // The report that arrives after all is still accepted.
        release.countDown()
        val recovered = await { controller.session(stuck.sessionId)?.takeIf { it.state == SessionState.READY } }
        assertNull(recovered.reportFailure)
        assertTrue(store.reportFile(stuck.sessionId).exists())
    }

    // --- The notes taken at the first frame ---

    @Test
    fun `the requests of the app that were open when the first frame came are noted with it, once`() {
        val sessionId = recording()
        source.requests = listOf(
            request(101, at(8), at(12)), // answered before the first frame
            request(104, at(5), null), // open when the first frame came
        )

        // Frames before the first one are not noted: the window opens with the first.
        controller.saveProgress(controller.session(sessionId)!!.copy(frameCount = 1))
        assertFalse(store.startSnapshotFile(sessionId).exists())

        val asksBefore = source.pendingAsks
        controller.saveProgress(controller.session(sessionId)!!.copy(frameCount = 1, firstFrameUtcMs = FIRST_FRAME_UTC_MS))
        await { store.startSnapshotFile(sessionId).takeIf { it.exists() } }
        val noted = JSONObject(store.startSnapshotFile(sessionId).readText())

        assertEquals(FIRST_FRAME_UTC_MS, noted.getLong("taken_at_utc_ms"))
        assertEquals(listOf(104L), noted.rows("attempts").map { it.getLong("row_id") })

        // The first frame is saved again with later frames, and another request is open: the notes stay with the first.
        source.requests = source.requests + request(103, at(20), null)
        controller.saveProgress(controller.session(sessionId)!!.copy(frameCount = 30, lastFrameUtcMs = at(25)))
        Thread.sleep(100L)
        assertEquals(noted.toString(), JSONObject(store.startSnapshotFile(sessionId).readText()).toString())
        assertEquals(asksBefore + 1, source.pendingAsks)
    }

    private fun JSONObject.rows(key: String): List<JSONObject> =
        getJSONArray(key).let { array -> List(array.length()) { array.getJSONObject(it) } }

    // --- The recorder ---

    @Test
    fun `a recorder that stops by itself after an error ends the session with the reason`() {
        val sessionId = recording()
        controller.videoFile(sessionId).writeBytes(ByteArray(64))
        val now = System.currentTimeMillis()

        // No stop was asked: the recorder closed the file because its encoder failed.
        controller.onRecordingFinished(
            sessionId,
            RecordingResult(30, 1_000_000L, 2_000_000L, now - 1_000L, now - 500L, now, System.nanoTime()),
            "The encoder stopped",
        )

        val incomplete = ended(sessionId)
        assertEquals(SessionState.INCOMPLETE, incomplete.state)
        assertEquals(StopReason.ERROR, incomplete.stopReason)
        assertEquals("The encoder stopped", incomplete.detail)
        assertNull(incomplete.reportFailure)
        assertTrue(store.reportFile(sessionId).exists())
        // Nothing is left to stop.
        assertNull(controller.activeSession())
    }

    @Test
    fun `a stop that no recorder answers closes the video from what was saved`() {
        val sessionId = recording()
        // The recorder is gone, as when its process ended before the tester stopped the session.
        controller.onRecorderDetached(recorder)
        val now = System.currentTimeMillis()
        controller.videoFile(sessionId).writeBytes(ByteArray(64))
        controller.saveProgress(
            controller.session(sessionId)!!.copy(
                frameCount = 30,
                firstFrameUtcMs = now - 10_000L,
                firstFramePtsUs = 1_000_000L,
                lastFrameUtcMs = now - 1_000L,
                lastFramePtsUs = 10_000_000L,
            ),
        )

        controller.requestStop(sessionId, StopReason.USER)

        val ready = await { controller.session(sessionId)?.takeIf { it.state == SessionState.READY } }
        assertNull(ready.reportFailure)
        assertTrue(store.reportFile(sessionId).exists())
        // No recorder reported the moment the capture stopped, so the end of the window is an estimate.
        assertTrue(controller.reportSummary(sessionId)!!.stopIsEstimated)
    }
}

/** Stands in for Devin's recorder: it notes the stop, and a test closes the file in its place. */
private class FakeRecorder(override val sessionId: String) : SessionRecorder {

    /** How many times the recorder was asked to stop. */
    var stopRequests = 0

    override fun requestStop() {
        stopRequests++
    }
}
