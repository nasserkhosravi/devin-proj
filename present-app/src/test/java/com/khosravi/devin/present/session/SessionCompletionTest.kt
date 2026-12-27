package com.khosravi.devin.present.session

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.khosravi.devin.present.data.ClientContentProvider
import com.khosravi.devin.present.session.SessionContract.KEY_SESSION_ID
import com.khosravi.devin.present.tmpFileForCache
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
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.zip.ZipFile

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
    private fun newController(reportDelayMs: Long = 0L, store: SessionStore = this.store, clientList: () -> Set<String>? = { null }) {
        val clients = ClientContentProvider.getClientList(app).map { it.packageId }.toSet()
        controller = SessionController(
            app,
            callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
            videoValidator = { _, _, _ -> true },
            reportDelayMs = reportDelayMs,
            reportLogSource = source,
            store = store,
            registeredClients = { clientList() ?: clients },
            unsavedRetryMs = 40L,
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
            store.videoFile(session.sessionId).writeBytes(ByteArray(session.videoSizeBytes.toInt()))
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

        val cancelled = await { controller.session(sessionId)?.takeIf { it.state == SessionState.CANCELLED } }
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
        store.videoFile(stuck.sessionId).writeBytes(ByteArray(stuck.videoSizeBytes.toInt()))
        val release = CountDownLatch(1)
        source.heldBy = release

        newController()
        controller.recoverInterruptedSessions()
        await { source.asks.takeIf { it.isNotEmpty() } }

        // The session that blocks new ones for too long is ended, and says why it has no report.
        // Advancing the main looper past FINALIZING_TIMEOUT_MS runs staleCheckRunnable off-lock.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(70))
        val endedEarly = await { controller.session(stuck.sessionId)?.takeIf { it.state.isOver } }
        val next = controller.startFromDevin(CLIENT)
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

    // --- One end for the report and Devin's record ---

    /** The `session` member of a report on disk, as a reader of the shared ZIP sees it. */
    private fun reportSessionOf(file: File): JSONObject = JSONObject(file.readText()).getJSONObject("session")

    @Test
    fun `the report, Devin's record and the shared ZIP end in the same state and name the same session`() {
        val sessionId = recording()
        stopByTester(sessionId)

        val ready = ended(sessionId)
        assertEquals(SessionState.READY, ready.state)
        val inReport = reportSessionOf(store.reportFile(sessionId))
        assertEquals(ready.sessionId, inReport.getString("session_id"))
        assertEquals(SessionState.READY.name, inReport.getString("state"))
        assertEquals(ready.stopReason?.name, inReport.optString("stop_reason"))

        ZipFile(controller.sharePackage(ready)).use { zip ->
            assertEquals(setOf("network.har", "report.json", "screen.mp4"), zip.entries().asSequence().map { it.name }.toSet())
            val inZip = JSONObject(zip.getInputStream(zip.getEntry("report.json")).readBytes().toString(Charsets.UTF_8)).getJSONObject("session")
            assertEquals(ready.sessionId, inZip.getString("session_id"))
            assertEquals(SessionState.READY.name, inZip.getString("state"))
        }
    }

    @Test
    fun `a session that did not end as the tester meant is incomplete in its report as well`() {
        val sessionId = recording()
        controller.videoFile(sessionId).writeBytes(ByteArray(64))
        val now = System.currentTimeMillis()

        controller.onRecordingFinished(
            sessionId,
            RecordingResult(30, 1_000_000L, 2_000_000L, now - 1_000L, now - 500L, now, System.nanoTime()),
            "The encoder stopped",
        )

        val incomplete = ended(sessionId)
        assertEquals(SessionState.INCOMPLETE, incomplete.state)
        val inReport = reportSessionOf(store.reportFile(sessionId))
        assertEquals(incomplete.sessionId, inReport.getString("session_id"))
        assertEquals(SessionState.INCOMPLETE.name, inReport.getString("state"))
    }

    @Test
    fun `a report that was published before Devin was stopped, with the end of the session unsaved, completes the session when Devin starts`() {
        val sessionId = recording()
        stopByTester(sessionId)
        ended(sessionId)
        // Devin was stopped between the publication of the report and the saving of the state:
        // the record on disk is still the one of a session that is finalizing.
        store.save(controller.session(sessionId)!!.copy(state = SessionState.FINALIZING))
        val readsBefore = source.asks.size

        // A new controller, as Devin has one in each of its processes.
        newController()
        controller.recoverInterruptedSessions()

        val completed = await { controller.session(sessionId)?.takeIf { it.state == SessionState.READY } }
        assertNull(completed.reportFailure)
        // The report that exists is the one that was published: it is not made again.
        assertEquals(readsBefore, source.asks.size)
        // Recovery that runs again changes nothing.
        controller.recoverInterruptedSessions()
        Thread.sleep(200L)
        assertEquals(SessionState.READY, controller.session(sessionId)!!.state)
        assertEquals(readsBefore, source.asks.size)
    }

    @Test
    fun `Devin's screens are told when the recovery completes a session`() {
        val sessionId = recording()
        stopByTester(sessionId)
        ended(sessionId)
        // Devin was stopped after its report was published and before the session was marked as ended.
        store.save(controller.session(sessionId)!!.copy(state = SessionState.FINALIZING))
        newController()
        val statesSeen = ArrayList<SessionState>()
        controller.addListener(object : SessionController.Listener {
            override fun onSessionsChanged() {
                controller.session(sessionId)?.let { statesSeen.add(it.state) }
            }
        })

        controller.recoverInterruptedSessions()
        await { controller.session(sessionId)?.takeIf { it.state.isOver } }
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(SessionState.READY, controller.session(sessionId)!!.state)
        assertTrue("Devin's screens were not told that the session is ready", SessionState.READY in statesSeen)
    }

    @Test
    fun `a session still finalizing and without its report gets it after the rest of the delivery window`() {
        newController(reportDelayMs = 800L)
        val sessionId = recording()
        stopByTester(sessionId)
        ended(sessionId)
        // The report is missing, as when Devin was stopped while it was being written.
        val stoppedAt = System.currentTimeMillis() - 500L
        store.save(controller.session(sessionId)!!.copy(state = SessionState.FINALIZING, captureStoppedAtUtcMs = stoppedAt))
        store.reportFile(sessionId).delete()
        store.harFile(sessionId).delete()

        val recoveredAt = System.nanoTime()
        controller.recoverInterruptedSessions()
        // The lines of the session have had 500 ms to arrive: only the rest of the window is waited for, not the whole of it again.
        assertEquals(SessionState.FINALIZING, controller.session(sessionId)!!.state)
        assertFalse(store.reportFile(sessionId).exists())
        assertEquals(SessionState.READY, ended(sessionId).state)
        val waitedMs = (System.nanoTime() - recoveredAt) / 1_000_000L
        assertTrue("The report was made at once: the rest of the delivery window was not waited for", waitedMs >= 150L)
    }

    @Test
    fun `a report of an earlier Devin version, which says the session is still finalizing, is brought in line with Devin's record`() {
        val sessionId = recording()
        val now = System.currentTimeMillis()
        source.events = listOf(event(1, now - 10_000L))
        stopByTester(sessionId)
        val ready = ended(sessionId)
        val contentBefore = JSONObject(store.reportFile(sessionId).readText()).getJSONArray("events").toString()
        val asksBefore = source.asks.size
        // An earlier version wrote the report while the session was still finalizing, and never corrected it.
        val report = JSONObject(store.reportFile(sessionId).readText())
        report.getJSONObject("session").put("state", SessionState.FINALIZING.name)
        store.reportFile(sessionId).writeText(report.toString(2))

        newController()
        controller.recoverInterruptedSessions()

        await { store.reportFile(sessionId).takeIf { reportSessionOf(it).getString("state") == SessionState.READY.name } }
        assertEquals(ready.sessionId, reportSessionOf(store.reportFile(sessionId)).getString("session_id"))
        assertEquals(SessionState.READY, controller.session(sessionId)!!.state)
        // The report is corrected, not made again from the app's log, which may no longer hold the lines of the session.
        assertEquals(contentBefore, JSONObject(store.reportFile(sessionId).readText()).getJSONArray("events").toString())
        assertEquals(asksBefore, source.asks.size)
    }

    @Test
    fun `a report that belongs to another session is built again`() {
        val sessionId = recording()
        stopByTester(sessionId)
        ended(sessionId)
        val asksBefore = source.asks.size
        store.reportFile(sessionId).writeText(
            JSONObject(store.reportFile(sessionId).readText()).also { it.getJSONObject("session").put("session_id", "another-session") }.toString(),
        )

        newController()
        controller.recoverInterruptedSessions()

        await { store.reportFile(sessionId).takeIf { reportSessionOf(it).getString("session_id") == sessionId } }
        assertEquals(SessionState.READY.name, reportSessionOf(store.reportFile(sessionId)).getString("state"))
        assertTrue("The report was not made again", source.asks.size > asksBefore)
    }

    // --- Sharing ---

    @Test
    fun `a session whose HAR is missing is not shared, and says which file is missing`() {
        val sessionId = recording()
        stopByTester(sessionId)
        val ready = ended(sessionId)
        store.harFile(sessionId).delete()

        val failure = try {
            controller.sharePackage(ready)
            null
        } catch (exception: IllegalStateException) {
            exception
        }
        assertNotNull("A ZIP without the HAR was shared", failure)
        assertTrue(failure!!.message!!, failure.message!!.contains("network.har"))
    }

    @Test
    fun `a ZIP that cannot be written is not left behind, and says why`() {
        val sessionId = recording()
        stopByTester(sessionId)
        val ready = ended(sessionId)
        // The place of the ZIP in Devin's cache cannot take a new file, as a storage that ran full.
        val zipFile = app.tmpFileForCache("devin-session-${sessionId.take(8)}.zip")
        zipFile.mkdirs()

        val failure = try {
            controller.sharePackage(ready)
            null
        } catch (exception: SessionExportException) {
            exception
        }

        assertNotNull("A ZIP was handed out although it could not be written", failure)
        assertTrue(failure!!.message!!, failure.message!!.contains("could not be written"))
        assertFalse("What could not be written as a whole was left behind", zipFile.exists())
        // The session itself is untouched, and is shared once its ZIP can be written again.
        assertTrue(controller.canShare(controller.session(sessionId)!!))
    }

    @Test
    fun `a report that no longer matches its session is brought in line with it before the session is shared`() {
        val sessionId = recording()
        stopByTester(sessionId)
        val ready = ended(sessionId)
        val asksBefore = source.asks.size
        val report = JSONObject(store.reportFile(sessionId).readText())
        report.getJSONObject("session").put("state", SessionState.FINALIZING.name)
        store.reportFile(sessionId).writeText(report.toString(2))

        ZipFile(controller.sharePackage(ready)).use { zip ->
            val inZip = JSONObject(zip.getInputStream(zip.getEntry("report.json")).readBytes().toString(Charsets.UTF_8)).getJSONObject("session")
            assertEquals(ready.sessionId, inZip.getString("session_id"))
            assertEquals(SessionState.READY.name, inZip.getString("state"))
        }
        assertEquals(SessionState.READY.name, reportSessionOf(store.reportFile(sessionId)).getString("state"))
        // Corrected from Devin's record: the app's log is not read again.
        assertEquals(asksBefore, source.asks.size)
    }

    @Test
    fun `a session is offered for sharing only while its report, its HAR and its video are on disk`() {
        val sessionId = recording()
        stopByTester(sessionId)
        val ready = ended(sessionId)
        assertTrue(controller.canShare(ready))
        assertTrue(controller.canShare(controller.session(sessionId)!!))

        store.harFile(sessionId).delete()
        assertFalse(controller.canShare(ready))

        store.harFile(sessionId).writeText("{\"log\":{\"entries\":[]}}")
        assertTrue(controller.canShare(ready))
        controller.videoFile(sessionId).delete()
        assertFalse(controller.canShare(ready))

        // A session that is still being finished is not shared, however many of its files exist.
        assertFalse(controller.canShare(ready.copy(state = SessionState.FINALIZING)))
        assertFalse(controller.canShare(ready.copy(state = SessionState.CANCELLED)))
    }

    @Test
    fun `a session that ended incomplete is shared with a report that says so`() {
        val sessionId = recording()
        controller.videoFile(sessionId).writeBytes(ByteArray(64))
        val now = System.currentTimeMillis()
        controller.onRecordingFinished(
            sessionId,
            RecordingResult(30, 1_000_000L, 2_000_000L, now - 1_000L, now - 500L, now, System.nanoTime()),
            "The encoder stopped",
        )
        val incomplete = ended(sessionId)

        ZipFile(controller.sharePackage(incomplete)).use { zip ->
            assertEquals(setOf("network.har", "report.json", "screen.mp4"), zip.entries().asSequence().map { it.name }.toSet())
            val inZip = JSONObject(zip.getInputStream(zip.getEntry("report.json")).readBytes().toString(Charsets.UTF_8)).getJSONObject("session")
            assertEquals(SessionState.INCOMPLETE.name, inZip.getString("state"))
        }
    }

    // --- Storage that answers slowly, or not at all ---

    @Test
    fun `a stop does not wait for the video file to be checked`() {
        val checking = CountDownLatch(1)
        val release = CountDownLatch(1)
        controller = SessionController(
            app,
            callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
            // Checking the file takes as long as the test holds it, as a slow storage would.
            videoValidator = { _, _, _ -> checking.countDown(); release.await(5, TimeUnit.SECONDS); true },
            reportDelayMs = 0L,
            reportLogSource = source,
        )
        val sessionId = recording()
        controller.videoFile(sessionId).writeBytes(ByteArray(64))
        val now = System.currentTimeMillis()
        val closing = Executors.newSingleThreadExecutor().submit<Long> {
            controller.onRecordingFinished(
                sessionId,
                RecordingResult(30, 1_000_000L, 2_000_000L, now - 1_000L, now - 500L, now, System.nanoTime()),
                null,
            )
            System.nanoTime()
        }
        assertTrue("The video file was not checked", checking.await(5, TimeUnit.SECONDS))

        val stopAt = System.nanoTime()
        controller.requestStop(sessionId, StopReason.USER)
        val stoppedAfterMs = (System.nanoTime() - stopAt) / 1_000_000L

        assertTrue("Stop waited for the check of the video file: ${stoppedAfterMs} ms", stoppedAfterMs < 1_000L)
        release.countDown()
        closing.get(5, TimeUnit.SECONDS)
        assertEquals(SessionState.READY, ended(sessionId).state)
        assertEquals(1, recorder.stopRequests)
    }

    // --- A store that cannot be written, as the storage of a full device ---

    /** A recording with a store that can refuse to save one session, as the test decides. */
    private fun recordingWithRefusingStore(): Pair<String, RefusingStore> {
        val refusing = RefusingStore(app.filesDir.resolve("sessions"))
        store = refusing
        newController(store = refusing)
        return recording() to refusing
    }

    private fun frames(count: Int): RecordingResult {
        val now = System.currentTimeMillis()
        return RecordingResult(count, 1_000_000L, count * 1_000_000L, now - 20_000L, now - 1_000L, now, System.nanoTime())
    }

    @Test
    fun `a request whose session cannot be stored is refused, and is accepted once the store takes writes`() {
        val refusing = RefusingStore(app.filesDir.resolve("sessions"))
        store = refusing
        newController(store = refusing)
        refusing.refuseAll = true

        val refused = controller.startFromRequest(SessionRequestFixture.request(), CLIENT_UID)

        assertEquals(SessionContract.STATUS_INVALID_REQUEST, refused.getString(KEY_STATUS))
        assertTrue("The client was not told why", refused.getString(SessionContract.KEY_DETAIL)!!.contains("No space left"))
        assertTrue("A session was started", controller.sessions().isEmpty())

        refusing.refuseAll = false
        val accepted = controller.startFromRequest(SessionRequestFixture.request(), CLIENT_UID)
        assertEquals(SessionContract.STATUS_OK, accepted.getString(KEY_STATUS))
    }

    @Test
    fun `a start from Devin whose session cannot be stored starts nothing, and works once the store takes writes`() {
        val refusing = RefusingStore(app.filesDir.resolve("sessions"))
        store = refusing
        newController(store = refusing)
        refusing.refuseAll = true

        assertNull(controller.startFromDevin(CLIENT))
        assertTrue("A session was started", controller.sessions().isEmpty())

        refusing.refuseAll = false
        assertNotNull(controller.startFromDevin(CLIENT))
    }

    @Test
    fun `a stop that cannot be saved still stops the capture, and is saved when the store takes writes again`() {
        val (sessionId, refusing) = recordingWithRefusingStore()
        controller.videoFile(sessionId).writeBytes(ByteArray(64))
        refusing.refuse(sessionId)

        controller.requestStop(sessionId, StopReason.USER)

        // The capture stops whatever happens to the store, and is stopped only once.
        assertEquals(1, recorder.stopRequests)
        // Until the stop can be saved, the session is neither over nor ready.
        assertEquals(SessionState.RECORDING, controller.session(sessionId)!!.state)

        refusing.acceptAll()
        await { controller.session(sessionId)?.takeIf { it.state == SessionState.FINALIZING } }
        assertEquals(StopReason.USER, controller.session(sessionId)!!.stopReason)
        assertEquals(1, recorder.stopRequests)

        controller.onRecordingFinished(sessionId, frames(300), failure = null)
        val ready = ended(sessionId)
        assertEquals(SessionState.READY, ready.state)
        assertEquals(StopReason.USER, ready.stopReason)
    }

    @Test
    fun `a stop the tester asked for is kept when the store refuses it and the recorder closes the file meanwhile`() {
        val (sessionId, refusing) = recordingWithRefusingStore()
        controller.videoFile(sessionId).writeBytes(ByteArray(64))
        refusing.refuse(sessionId)

        controller.requestStop(sessionId, StopReason.USER)
        // The recorder closes the file before the store takes the stop again.
        controller.onRecordingFinished(sessionId, frames(300), failure = null)
        assertEquals(SessionState.RECORDING, controller.session(sessionId)!!.state)

        refusing.acceptAll()

        // The session ends as the tester meant it to, not as one Devin failed to stop.
        val ready = ended(sessionId)
        assertEquals(SessionState.READY, ready.state)
        assertEquals(StopReason.USER, ready.stopReason)
        assertNull(ready.detail)
    }

    @Test
    fun `an end of a video that cannot be saved is saved when the store takes writes again`() {
        val (sessionId, refusing) = recordingWithRefusingStore()
        controller.videoFile(sessionId).writeBytes(ByteArray(64))
        refusing.refuse(sessionId)

        // Devin was stopped while the screen was being recorded: the file is closed from what was saved.
        controller.onRecordingFinished(sessionId, frames(300), failure = "Devin was stopped before the session ended.")

        assertEquals(SessionState.RECORDING, controller.session(sessionId)!!.state)
        refusing.acceptAll()

        val incomplete = ended(sessionId)
        assertEquals(SessionState.INCOMPLETE, incomplete.state)
        assertEquals("Devin was stopped before the session ended.", incomplete.detail)
        assertEquals(StopReason.ERROR, incomplete.stopReason)
        assertTrue(incomplete.hasVideo)
    }

    @Test
    fun `progress that cannot be saved does not stop the recording, and is saved with what comes next`() {
        val (sessionId, refusing) = recordingWithRefusingStore()
        val firstFrameUtcMs = System.currentTimeMillis()
        val record = controller.session(sessionId)!!
        refusing.refuse(sessionId)

        controller.saveProgress(record.copy(frameCount = 1, firstFrameUtcMs = firstFrameUtcMs, firstFramePtsUs = 1_000_000L))

        assertEquals(SessionState.RECORDING, controller.session(sessionId)!!.state)
        assertEquals(0, controller.session(sessionId)!!.frameCount)

        refusing.acceptAll()
        controller.saveProgress(record.copy(frameCount = 90, firstFrameUtcMs = firstFrameUtcMs, firstFramePtsUs = 1_000_000L))

        val saved = controller.session(sessionId)!!
        assertEquals(90, saved.frameCount)
        assertEquals(firstFrameUtcMs, saved.firstFrameUtcMs)
        // The first frame opens the report window: its snapshot of the open requests is taken with it.
        await { store.startSnapshotFile(sessionId).takeIf { it.isFile } }
    }

    @Test
    fun `a start from Devin does not hold the controller while the client list is read`() {
        // Called on Devin's main thread, the client list is read on another thread. The test holds
        // that read, as a slow store would, and looks whether a screen gets the controller meanwhile.
        val reading = CountDownLatch(1)
        val answered = CountDownLatch(1)
        newController(clientList = {
            reading.countDown()
            assertTrue("The held read of the client list was not let go", answered.await(10, TimeUnit.SECONDS))
            setOf(CLIENT)
        })
        val probe = Executors.newFixedThreadPool(2)
        val freeWhileReading = probe.submit<String> {
            assertTrue("The client list was not read", reading.await(5, TimeUnit.SECONDS))
            val answer = probe.submit<SessionRecord?> { controller.session("no-such-session") }
            try {
                answer.get(2, TimeUnit.SECONDS)
                "free"
            } catch (exception: TimeoutException) {
                "held"
            } finally {
                answered.countDown()
            }
        }

        val started = controller.startFromDevin(CLIENT)

        assertEquals("A screen that asked the controller while the client list was read waited for it", "free", freeWhileReading.get(10, TimeUnit.SECONDS))
        assertNotNull(started)
        probe.shutdownNow()
    }

    // --- Step 2 regressions: terminal save failures, sustained disk-full, companion validation ---

    @Test
    fun `a failed final READY save after report publication does not mark the session incomplete and reconciles when writable`() {
        val refusing = RefusingStore(app.filesDir.resolve("sessions"))
        store = refusing
        newController(store = refusing)
        val sessionId = recording()
        // Refuse only the first terminal READY save after report.json and network.har are published.
        val readyFailuresLeft = java.util.concurrent.atomic.AtomicInteger(1)
        refusing.predicate = { candidate ->
            candidate.state == SessionState.READY && readyFailuresLeft.getAndDecrement() > 0
        }

        stopByTester(sessionId)

        val ready = await { controller.session(sessionId)?.takeIf { it.state == SessionState.READY } }
        assertNull("A transient terminal save failure left reportFailure set", ready.reportFailure)
        assertEquals(SessionState.READY.name, reportSessionOf(store.reportFile(sessionId)).getString("state"))
        ZipFile(controller.sharePackage(ready)).use { zip ->
            assertEquals(setOf("network.har", "report.json", "screen.mp4"), zip.entries().asSequence().map { it.name }.toSet())
        }
    }

    @Test
    fun `sustained storage failure after report publication blocks misleading READY export and survives timeout without throwing`() {
        val refusing = RefusingStore(app.filesDir.resolve("sessions"))
        store = refusing
        newController(store = refusing)
        val sessionId = recording()
        // Let FINALIZING save, then fail all terminal state writes after report.json is published.
        refusing.predicate = { candidate -> candidate.state.isOver }

        stopByTester(sessionId)
        await { store.reportFile(sessionId).takeIf { it.isFile } }

        // Durable session.json on disk is still FINALIZING, so exporting as READY must be refused.
        val forgedReady = controller.session(sessionId)!!.asEnded()
        val earlyExportFailure = try {
            controller.sharePackage(forgedReady)
            null
        } catch (exception: SessionExportException) {
            exception
        }
        assertNotNull("Export succeeded while durable session state could not be saved", earlyExportFailure)

        // Advance main looper past FINALIZING_TIMEOUT_MS: staleCheckRunnable must not throw on main thread.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(70))
        assertNull("Timed-out session kept blocking new sessions under sustained disk-full", controller.activeSession())

        // Still cannot export a misleading READY package while disk refuses state reconciliation.
        val postTimeoutExportFailure = try {
            controller.sharePackage(forgedReady)
            null
        } catch (exception: SessionExportException) {
            exception
        }
        assertNotNull("Export succeeded with mismatched durable state after timeout", postTimeoutExportFailure)

        // Once disk accepts writes again, the already-valid artifact set reconciles cleanly to READY.
        refusing.acceptAll()
        val ready = await { controller.session(sessionId)?.takeIf { it.state == SessionState.READY && it.reportFailure == null } }
        assertEquals(SessionState.READY, store.load(sessionId)!!.state)
        ZipFile(controller.sharePackage(ready)).use { zip ->
            assertEquals(SessionState.READY.name, JSONObject(zip.getInputStream(zip.getEntry("report.json")).readBytes().toString(Charsets.UTF_8)).getJSONObject("session").getString("state"))
        }
    }

    @Test
    fun `sustained storage failure when report building fails handles error-report save failure and recovers`() {
        val refusing = RefusingStore(app.filesDir.resolve("sessions"))
        store = refusing
        newController(store = refusing)
        val sessionId = recording()
        source.readError = "database is locked"
        refusing.predicate = { candidate -> candidate.state == SessionState.INCOMPLETE }

        stopByTester(sessionId)
        Thread.sleep(120L)

        // Main-thread timeout runnable must not throw even when saving INCOMPLETE keeps failing.
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(70))
        assertNull(controller.activeSession())
        assertEquals(SessionState.INCOMPLETE, controller.session(sessionId)!!.state)

        // Once storage takes writes again, durable session.json records INCOMPLETE with reportFailure.
        refusing.acceptAll()
        val persisted = await { store.load(sessionId)?.takeIf { it.state == SessionState.INCOMPLETE } }
        assertNotNull(persisted.reportFailure)

        // Restart recovery rebuilds the report once the log store recovers.
        source.readError = null
        newController(store = refusing)
        controller.recoverInterruptedSessions()
        val recovered = await { controller.session(sessionId)?.takeIf { it.state == SessionState.READY } }
        assertNull(recovered.reportFailure)
    }

    @Test
    fun `recovery and export reject missing truncated swapped stale or mismatched HAR files while preserving valid empty traffic`() {
        // 1. Valid empty traffic (0 requests) is accepted without rebuild on recovery and exported cleanly.
        val emptyId = recording()
        stopByTester(emptyId)
        val emptyReady = ended(emptyId)
        ZipFile(controller.sharePackage(emptyReady)).use { zip ->
            assertEquals(setOf("network.har", "report.json", "screen.mp4"), zip.entries().asSequence().map { it.name }.toSet())
        }
        val emptyAsksBefore = source.asks.size
        store.save(emptyReady.copy(state = SessionState.FINALIZING))
        newController()
        controller.recoverInterruptedSessions()
        assertEquals(SessionState.READY, ended(emptyId).state)
        assertEquals("Valid empty traffic triggered an unnecessary rebuild", emptyAsksBefore, source.asks.size)

        // 2. Legacy pre-v3 empty-traffic HAR without pages or har_sha256 remains accepted.
        val legacyReport = JSONObject(store.reportFile(emptyId).readText()).apply {
            put("format_version", 2)
            optJSONObject("files")?.remove("har_sha256")
        }
        store.reportFile(emptyId).writeText(legacyReport.toString(2))
        store.harFile(emptyId).writeText("{\"log\":{\"version\":\"1.2\",\"entries\":[]}}")
        ZipFile(controller.sharePackage(controller.session(emptyId)!!)).use { zip ->
            assertNotNull(zip.getEntry("network.har"))
        }

        // 3. Build a session with 1 request to test missing, truncated, swapped, count-mismatched and row-mismatched HARs.
        newController()
        val now = System.currentTimeMillis()
        source.requests = listOf(request(501, now - 15_000L, now - 12_000L))
        val sessionId = controller.startFromRequest(SessionRequestFixture.request(requestId = "req-with-har"), CLIENT_UID)
            .getString(KEY_SESSION_ID)!!
        controller.onConsentGranted(controller.takeForConsent(requestId = null, sessionId = sessionId)!!.sessionId)
        recorder = FakeRecorder(sessionId)
        controller.onRecorderAttached(recorder)
        stopByTester(sessionId)
        val ready = ended(sessionId)
        val validHarText = store.harFile(sessionId).readText()

        val corruptHarCases = listOf<Pair<String, () -> Unit>>(
            "missing HAR" to { store.harFile(sessionId).delete() },
            "truncated HAR" to { store.harFile(sessionId).writeText(validHarText.take(validHarText.length / 2)) },
            "swapped empty HAR of another session" to {
                val swapped = JSONObject(store.harFile(emptyId).readText()).apply {
                    getJSONObject("log").put(
                        "pages",
                        org.json.JSONArray().put(JSONObject().put("id", "session_other-id").put("title", "QA session of $CLIENT")),
                    )
                }
                store.harFile(sessionId).writeText(swapped.toString(2))
            },
            "swapped non-empty HAR of another session" to {
                val swapped = validHarText.replace("session_$sessionId", "session_other-id")
                    .replace("Devin session $sessionId", "Devin session other-id")
                store.harFile(sessionId).writeText(swapped)
            },
            "mismatched request count" to {
                val zeroEntries = JSONObject(validHarText).apply {
                    getJSONObject("log").put("entries", org.json.JSONArray())
                }
                store.harFile(sessionId).writeText(zeroEntries.toString(2))
            },
            "mismatched request row identity" to {
                store.harFile(sessionId).writeText(validHarText.replace("row 501:", "row 999:"))
            },
            "mismatched request method" to {
                val wrongMethod = JSONObject(validHarText).apply {
                    getJSONObject("log").getJSONArray("entries").getJSONObject(0)
                        .getJSONObject("request").put("method", "DELETE")
                }
                store.harFile(sessionId).writeText(wrongMethod.toString(2))
            },
        )

        for ((label, corrupt) in corruptHarCases) {
            // Export path must reject the corrupt companion HAR.
            store.save(ready)
            corrupt()
            val exportError = try {
                controller.sharePackage(ready)
                null
            } catch (exception: SessionExportException) {
                exception
            }
            assertNotNull("Export accepted $label", exportError)
            assertTrue("Export message for $label did not name network.har: ${exportError?.message}", exportError!!.message!!.contains("network.har"))

            // Startup recovery path must detect the corrupt companion HAR and rebuild a valid pair.
            val asksBefore = source.asks.size
            store.save(ready.copy(state = SessionState.FINALIZING))
            corrupt()
            newController()
            controller.recoverInterruptedSessions()
            val recovered = ended(sessionId)
            assertEquals("Recovery did not complete for $label", SessionState.READY, recovered.state)
            assertTrue("Recovery accepted $label without rebuilding", source.asks.size > asksBefore)
            ZipFile(controller.sharePackage(recovered)).use { zip ->
                assertEquals(setOf("network.har", "report.json", "screen.mp4"), zip.entries().asSequence().map { it.name }.toSet())
            }
        }
    }

    @Test
    fun `recovery and export revalidate video readability and reject truncated nonempty MP4`() {
        val playablePrefix = "PLAYABLE_MP4_HEADER"
        controller = SessionController(
            app,
            callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
            videoValidator = { file, _, _ -> file.isFile && file.readBytes().decodeToString().startsWith(playablePrefix) },
            reportDelayMs = 0L,
            reportLogSource = source,
            store = store,
            unsavedRetryMs = 40L,
        )
        val sessionId = recording()
        controller.videoFile(sessionId).writeText("$playablePrefix:frame-bytes")
        controller.requestStop(sessionId, StopReason.USER)
        controller.onRecordingFinished(sessionId, frames(120), failure = null)
        val ready = ended(sessionId)

        // 1. Export immediately reconciles a truncated nonempty MP4: it never packages the broken video,
        //    persists INCOMPLETE with a reason, and exports a valid INCOMPLETE ZIP with report + HAR only.
        controller.videoFile(sessionId).writeText("TRUNCATED_NONEMPTY_MP4")
        ZipFile(controller.sharePackage(ready)).use { zip ->
            assertEquals(setOf("network.har", "report.json"), zip.entries().asSequence().map { it.name }.toSet())
            val reportInZip = JSONObject(zip.getInputStream(zip.getEntry("report.json")).readBytes().toString(Charsets.UTF_8))
            assertEquals(SessionState.INCOMPLETE.name, reportInZip.getJSONObject("session").getString("state"))
            assertTrue(reportInZip.getJSONObject("files").isNull("video"))
        }
        val persistedAfterExport = store.load(sessionId)!!
        assertEquals(SessionState.INCOMPLETE, persistedAfterExport.state)
        assertEquals(0L, persistedAfterExport.videoSizeBytes)
        assertTrue(persistedAfterExport.detail.orEmpty().contains("could not be read"))

        // 2. Startup recovery also revalidates screen.mp4 of a persisted READY record (even across a fresh restart),
        //    removing a corrupt MP4 and settling the session as INCOMPLETE instead of READY.
        val secondStart = controller.startFromRequest(SessionRequestFixture.request(requestId = "req-truncated-part-2"), CLIENT_UID)
        assertEquals(SessionContract.STATUS_OK, secondStart.getString(KEY_STATUS))
        val brokenReadyId = secondStart.getString(KEY_SESSION_ID)!!
        controller.onConsentGranted(controller.takeForConsent(requestId = null, sessionId = brokenReadyId)!!.sessionId)
        recorder = FakeRecorder(brokenReadyId)
        controller.onRecorderAttached(recorder)
        controller.videoFile(brokenReadyId).writeText("$playablePrefix:more-frame-bytes")
        controller.requestStop(brokenReadyId, StopReason.USER)
        controller.onRecordingFinished(brokenReadyId, frames(120), failure = null)
        val secondReady = ended(brokenReadyId)
        assertEquals(SessionState.READY, secondReady.state)
        // Overwrite with same length or truncated non-playable bytes while still claiming READY.
        controller.videoFile(brokenReadyId).writeText("TRUNCATED_NONEMPTY_MP4")
        store.save(secondReady)

        controller = SessionController(
            app,
            callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
            videoValidator = { file, _, _ -> file.isFile && file.readBytes().decodeToString().startsWith(playablePrefix) },
            reportDelayMs = 0L,
            reportLogSource = source,
            store = store,
            unsavedRetryMs = 40L,
        )
        controller.recoverInterruptedSessions()

        val recovered = await { store.load(brokenReadyId)?.takeIf { it.state == SessionState.INCOMPLETE } }
        assertEquals("Recovery marked a truncated nonempty MP4 session as READY", SessionState.INCOMPLETE, recovered.state)
        assertFalse("Corrupt MP4 was kept on disk after recovery", controller.videoFile(brokenReadyId).exists())
        assertTrue(recovered.detail.orEmpty().contains("could not be read"))
        await {
            store.reportFile(brokenReadyId).takeIf {
                it.isFile && JSONObject(it.readText()).getJSONObject("session").getString("state") == SessionState.INCOMPLETE.name
            }
        }
        val rebuiltReport = JSONObject(store.reportFile(brokenReadyId).readText())
        assertEquals(SessionState.INCOMPLETE.name, rebuiltReport.getJSONObject("session").getString("state"))
        assertTrue(rebuiltReport.getJSONObject("files").isNull("video"))
    }

    @Test
    fun `startFromDevin on the main thread times out safely instead of waiting unboundedly on a stalled client store`() {
        val stalled = CountDownLatch(1)
        newController(clientList = {
            stalled.await(4, TimeUnit.SECONDS)
            setOf(CLIENT)
        })
        val startedAtNs = System.nanoTime()
        val result = try {
            controller.startFromDevin(CLIENT)
        } finally {
            stalled.countDown()
        }
        val elapsedMs = (System.nanoTime() - startedAtNs) / 1_000_000L

        assertNull("A stalled client read on the main thread should abort safely", result)
        assertTrue("startFromDevin blocked the main thread unboundedly (${elapsedMs} ms)", elapsedMs < 2_500L)
        assertNull(controller.activeSession())
    }

    @Test
    fun `slow companion validation concurrent with stop export and timeout never blocks controller lock or deadlocks`() {
        val validating = CountDownLatch(1)
        val releaseValidation = CountDownLatch(1)
        val blockValidation = java.util.concurrent.atomic.AtomicBoolean(false)
        controller = SessionController(
            app,
            callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
            videoValidator = { _, _, _ ->
                if (blockValidation.get()) {
                    validating.countDown()
                    releaseValidation.await(5, TimeUnit.SECONDS)
                }
                true
            },
            reportDelayMs = 0L,
            reportLogSource = source,
            store = store,
            unsavedRetryMs = 40L,
        )

        val sessionId = recording()
        stopByTester(sessionId)
        val firstReady = ended(sessionId)

        // Keep session READY and trigger restart recovery while companion video validation is held slow.
        store.save(firstReady)
        blockValidation.set(true)
        controller.recoverInterruptedSessions()
        assertTrue("Companion validation did not start", validating.await(5, TimeUnit.SECONDS))

        // While companion validation is blocked on slow storage, controller lock must remain free and concurrent
        // stop / state queries / export attempts / timeout checks must neither block nor deadlock.
        val pool = Executors.newFixedThreadPool(3)
        try {
            val stateQuery = pool.submit<Long> {
                val t0 = System.nanoTime()
                controller.sessions()
                controller.requestStop(sessionId, StopReason.USER)
                controller.stateOfRequest(SessionRequestFixture.reference(), CLIENT_UID)
                (System.nanoTime() - t0) / 1_000_000L
            }
            val exportAttempt = pool.submit<Boolean> {
                try {
                    controller.sharePackage(firstReady)
                    true
                } catch (_: SessionExportException) {
                    false
                }
            }

            val queryMs = stateQuery.get(1, TimeUnit.SECONDS)
            assertTrue("Controller lock was held during slow companion validation (${queryMs} ms)", queryMs < 800L)

            // Fire timeout check concurrently before releasing slow validation.
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(70))
            releaseValidation.countDown()
            exportAttempt.get(5, TimeUnit.SECONDS)

            val settled = await { controller.session(sessionId)?.takeIf { it.state == SessionState.READY && it.reportFailure == null } }
            assertEquals(SessionState.READY, settled.state)
            ZipFile(controller.sharePackage(settled)).use { zip ->
                assertEquals(SessionState.READY.name, JSONObject(zip.getInputStream(zip.getEntry("report.json")).readBytes().toString(Charsets.UTF_8)).getJSONObject("session").getString("state"))
            }
        } finally {
            releaseValidation.countDown()
            pool.shutdownNow()
        }
    }
}

/** The session store with a storage that can refuse a write, as a full one does. */
private class RefusingStore(root: File) : SessionStore(root) {

    companion object {
        /** What a full storage says when it cannot take a write. */
        private const val NO_SPACE = "No space left on device"
    }

    /** Whether every save is refused. */
    @Volatile
    var refuseAll = false

    /** Optional predicate to refuse specific state transitions deterministically. */
    @Volatile
    var predicate: ((SessionRecord) -> Boolean)? = null

    private val refused = Collections.synchronizedSet(HashSet<String>())

    fun refuse(sessionId: String) {
        refused.add(sessionId)
    }

    fun acceptAll() {
        refused.clear()
        refuseAll = false
        predicate = null
    }

    override fun save(record: SessionRecord) {
        if (refuseAll || record.sessionId in refused || predicate?.invoke(record) == true) throw IOException(NO_SPACE)
        super.save(record)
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
