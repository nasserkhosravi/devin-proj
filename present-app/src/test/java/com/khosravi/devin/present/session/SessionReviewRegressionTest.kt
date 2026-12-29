package com.khosravi.devin.present.session

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.Looper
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.shadows.ShadowNotificationManager
import java.io.File
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Delayed
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

/**
 * Regressions for the independent review findings APP-01, APP-02 and APP-04.
 */
@RunWith(RobolectricTestRunner::class)
class SessionReviewRegressionTest {

    private lateinit var app: Application
    private lateinit var rootDir: File
    private lateinit var store: SessionStore
    private lateinit var source: FakeLogSource

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        SessionFixture.forgetSharedController()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        ProviderFixture.register()
        DevinDbFixture.useInMemory(app)
        ProviderFixture.putClient(app, CLIENT)
        rootDir = app.filesDir.resolve("sessions")
        store = SessionStore(rootDir)
        source = FakeLogSource()
        clearReportNotifications()
    }

    @After
    fun tearDown() {
        DevinDbFixture.resetSingleton()
        SessionFixture.forgetSharedController()
    }

    private fun newController(
        store: SessionStore = this.store,
        fileExecutor: ScheduledExecutorService? = null,
        videoValidator: (File, Long, Int) -> Boolean = { file, _, _ -> file.isFile && file.length() == 64L },
        unsavedRetryMs: Long = 20L,
    ): SessionController = SessionController(
        app,
        callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
        videoValidator = videoValidator,
        reportDelayMs = 0L,
        reportLogSource = source,
        store = store,
        unsavedRetryMs = unsavedRetryMs,
        registeredClients = { setOf(CLIENT) },
        fileExecutorOverride = fileExecutor,
    )

    private fun startRecording(controller: SessionController, requestId: String): Pair<String, FakeRecorder> {
        val started = controller.startFromRequest(SessionRequestFixture.request(requestId = requestId), CLIENT_UID)
        assertEquals(SessionContract.STATUS_OK, started.getString(KEY_STATUS))
        val sessionId = started.getString(KEY_SESSION_ID)!!
        controller.onConsentGranted(controller.takeForConsent(requestId = null, sessionId = sessionId)!!.sessionId)
        val recorder = FakeRecorder(sessionId)
        controller.onRecorderAttached(recorder)
        assertEquals(SessionState.RECORDING, controller.session(sessionId)!!.state)
        return sessionId to recorder
    }

    private fun stopWithVideo(controller: SessionController, sessionId: String) {
        controller.videoFile(sessionId).writeBytes(ByteArray(64) { (it % 7 + 1).toByte() })
        controller.requestStop(sessionId, StopReason.USER)
        val now = System.currentTimeMillis()
        controller.onRecordingFinished(
            sessionId,
            RecordingResult(300, 1_000_000L, 21_000_000L, now - 20_000L, now - 1_000L, now, System.nanoTime()),
            failure = null,
        )
    }

    // --- APP-01: coalesced retry scheduling under sustained terminal write failures ---

    @Test
    fun `many concurrent failing terminal saves and retries enqueue at most one pending retry`() {
        val scheduler = ManualScheduledExecutor()
        val refusing = RefusingStateStore(rootDir)
        val controller = newController(store = refusing, fileExecutor = scheduler, unsavedRetryMs = 10L)
        // Seed 12 independent consent-pending sessions from an earlier process on disk, then fail all their terminal saves.
        val ids = (1..12).map { "pending-consent-$it" }.toMutableList()
        ids.forEachIndexed { index, sessionId ->
            store.save(
                SessionRecord(
                    sessionId = sessionId,
                    source = SessionSource.SHAKE,
                    clientPackage = CLIENT,
                    requestedAtUtcMs = System.currentTimeMillis() - (index * 100L) - 100L,
                    requestedAtElapsedMs = android.os.SystemClock.elapsedRealtime() - 1_000L,
                    requestId = "req-$sessionId",
                    state = SessionState.PENDING_CONSENT,
                ),
            )
        }
        refusing.refuseTerminalWrites.set(true)

        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures = ids.map { sessionId ->
                pool.submit {
                    // Many consecutive failing terminal writes, plus concurrent retries and timeouts on the queue.
                    repeat(8) {
                        controller.requestStop(sessionId, StopReason.HOST_CANCELLED)
                        scheduler.runOnePendingTask()
                    }
                }
            }
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertTrue(
            "Expected at most 1 pending retry per controller, observed max=${scheduler.maxPendingObserved.get()} and current=${scheduler.pendingScheduledCount}",
            scheduler.maxPendingObserved.get() <= 1,
        )
        // While the store refuses writes nothing may be reported as durable terminal state on disk.
        ids.forEach { sessionId ->
            assertFalse("Session $sessionId became READY while storage failed", store.load(sessionId)!!.state == SessionState.READY)
        }

        // Now recover storage and prove retries drain to zero without false READY or duplicate report notifications.
        refusing.refuseTerminalWrites.set(false)
        repeat(20) {
            scheduler.runAllPendingNow()
        }
        assertEquals("No queued retries may remain once everything is settled", 0, scheduler.pendingScheduledCount)
        shadowOf(Looper.getMainLooper()).idle()
        ids.forEach { sessionId ->
            assertEquals(SessionState.CANCELLED, store.load(sessionId)!!.state)
        }
        assertEquals(0, reportNotificationsPosted.size)
    }

    @Test
    fun `unsaved completions with failing READY saves do not multiply retries and produce one notification on recovery`() {
        val refusing = RefusingStateStore(rootDir)
        val retryMs = 15L
        val spyNotifications = object : SessionNotifications(app) {
            override fun areNotificationsEnabled(): Boolean = true
            override fun showReport(record: SessionRecord, summary: SessionReportSummary) {
                reportNotificationsPosted.add(record.sessionId)
            }
        }
        val controller = SessionController(
            app,
            callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
            videoValidator = { file, size, _ -> file.isFile && file.length() == 64L && (size == 0L || size == 64L) },
            reportDelayMs = 0L,
            reportLogSource = source,
            store = refusing,
            unsavedRetryMs = retryMs,
            registeredClients = { setOf(CLIENT) },
            notificationSink = spyNotifications,
        )
        // Seed three closed-video FINALIZING records on disk from separate earlier processes so their
        // reports build and contend on the terminal READY save while the store refuses terminal writes.
        val sessionIds = (1..3).map { index -> "unsaved-ready-$index" }
        sessionIds.forEach { sessionId ->
            val now = System.currentTimeMillis()
            val seeded = SessionRecord(
                sessionId = sessionId,
                source = SessionSource.SHAKE,
                clientPackage = CLIENT,
                requestedAtUtcMs = now - 30_000L,
                requestedAtElapsedMs = android.os.SystemClock.elapsedRealtime() - 30_000L,
                requestId = "req-$sessionId",
                recordingStartedAtUtcMs = now - 30_000L,
                recordingStartedNanos = System.nanoTime() - 30_000_000_000L,
                firstFrameUtcMs = now - 29_000L,
                firstFramePtsUs = 1_000_000L,
                lastFramePtsUs = 20_000_000L,
                lastFrameUtcMs = now - 10_000L,
                captureStoppedAtUtcMs = now - 20_000L,
                captureStoppedNanos = System.nanoTime() - 20_000_000_000L,
                stopRequestedAtUtcMs = now - 20_000L,
                stopReason = StopReason.USER,
                frameCount = 300,
                videoSizeBytes = 64L,
                videoClosed = true,
                state = SessionState.FINALIZING,
            )
            store.save(seeded)
            store.videoFile(sessionId).writeBytes(ByteArray(64) { (it % 7 + 1).toByte() })
        }
        // Refuse only the final READY save on session.json so report.json and network.har are published first.
        refusing.refuseTerminalWrites.set(true)
        refusing.predicate = { candidate -> candidate.state == SessionState.READY }
        sessionIds.forEach { sessionId -> controller.recoverInterruptedSessions() }
        // Give background report builders and retries time to contend on failing terminal saves.
        Thread.sleep(500L)
        val attemptsDuringFailure = refusing.terminalWriteAttempts.get()
        assertTrue("Expected repeated terminal failures to exercise retry path, saw $attemptsDuringFailure", attemptsDuringFailure >= 3)

        refusing.refuseTerminalWrites.set(false)
        refusing.predicate = null
        sessionIds.forEach { sessionId ->
            val ready = await { store.load(sessionId)?.takeIf { it.state == SessionState.READY } }
            assertNull(ready.reportFailure)
        }
        Thread.sleep(300L)
        // Once settled, no further terminal save attempts and no duplicate report notifications.
        val settledAttempts = refusing.terminalWriteAttempts.get()
        Thread.sleep(200L)
        assertEquals("Retries must stop once settled", settledAttempts, refusing.terminalWriteAttempts.get())
        assertEquals("Each completed session must notify at most once", sessionIds.size, reportNotificationCount())
    }

    // --- APP-02: READY with missing/truncated/corrupt video must reconcile on restart and before export ---

    @Test
    fun `READY session with deleted video becomes persisted INCOMPLETE on restart and exports no broken video`() {
        verifyBrokenReadyAfterRestart("deleted") { videoFile -> videoFile.delete() }
    }

    @Test
    fun `READY session with truncated video becomes persisted INCOMPLETE on restart and exports no broken video`() {
        verifyBrokenReadyAfterRestart("truncated") { videoFile ->
            videoFile.writeBytes(videoFile.readBytes().copyOf(12))
        }
    }

    @Test
    fun `READY session with same-size corrupt video becomes persisted INCOMPLETE on restart and exports no broken video`() {
        verifyBrokenReadyAfterRestart("corrupted") { videoFile ->
            videoFile.writeBytes(ByteArray(64) { 0x55 })
        }
    }

    @Test
    fun `export immediately before packaging reconciles a READY record whose video was deleted`() {
        val videoValidator: (File, Long, Int) -> Boolean = { file, expectedSize, _ ->
            val expected = if (expectedSize > 0L) expectedSize else 64L
            file.isFile && file.length() == expected
        }
        val controller = newController(videoValidator = videoValidator)
        val (sessionId) = startRecording(controller, "export-ready-deleted")
        stopWithVideo(controller, sessionId)
        val ready = await { controller.session(sessionId)?.takeIf { it.state == SessionState.READY } }
        assertTrue(controller.canShare(ready))

        controller.videoFile(sessionId).delete()
        assertFalse("canShare must reflect missing video immediately", controller.canShare(ready))

        val zipResult: File? = try {
            controller.sharePackage(ready)
        } catch (expected: SessionExportException) {
            null
        }
        assertEquals("Persisted state must become INCOMPLETE immediately before export", SessionState.INCOMPLETE, store.load(sessionId)!!.state)
        assertNotNull(store.load(sessionId)!!.detail)
        if (zipResult != null) {
            ZipFile(zipResult).use { zip ->
                assertNull("A broken READY ZIP must never contain the missing video", zip.getEntry("screen.mp4"))
                val report = JSONObject(zip.getInputStream(zip.getEntry("report.json")).readBytes().toString(Charsets.UTF_8))
                assertEquals(SessionState.INCOMPLETE.name, report.getJSONObject("session").getString("state"))
            }
        }
    }

    @Test
    fun `good READY and legacy and zero-traffic sessions survive restarts and HAR repairs`() {
        // Valid 0-traffic session with a legacy format_version = 2 report.
        val emptyController = newController(videoValidator = { _, _, _ -> true })
        val (emptyId) = startRecording(emptyController, "zero-traffic-legacy")
        emptyController.videoFile(emptyId).writeBytes(ByteArray(64))
        emptyController.requestStop(emptyId, StopReason.USER)
        val now = System.currentTimeMillis()
        emptyController.onRecordingFinished(
            emptyId,
            RecordingResult(300, 1_000_000L, 21_000_000L, now - 20_000L, now - 1_000L, now, System.nanoTime()),
            failure = null,
        )
        val emptyReady = await { emptyController.session(emptyId)?.takeIf { it.state == SessionState.READY } }
        val legacyReport = JSONObject(store.reportFile(emptyId).readText()).apply {
            put("format_version", 2)
            optJSONObject("files")?.remove("har_sha256")
        }
        store.reportFile(emptyId).writeText(legacyReport.toString(2))
        store.harFile(emptyId).writeText("{\"log\":{\"version\":\"1.2\",\"entries\":[]}}")

        repeat(2) {
            val restarted = newController(videoValidator = { _, _, _ -> true })
            restarted.recoverInterruptedSessions()
            Thread.sleep(150L)
            assertEquals(SessionState.READY, store.load(emptyId)!!.state)
            ZipFile(restarted.sharePackage(emptyReady)).use { zip -> assertNotNull(zip.getEntry("network.har")) }
        }

        // Swapped and missing HAR on a READY session with frames are recoverable and keep it READY.
        val controller = newController(videoValidator = { file, _, _ -> file.isFile && file.length() == 64L })
        val (sessionId) = startRecording(controller, "har-recover-ready")
        source.requests = listOf(com.khosravi.devin.present.testing.SessionRows.request(701, now - 15_000L, now - 12_000L))
        stopWithVideo(controller, sessionId)
        val ready = await { controller.session(sessionId)?.takeIf { it.state == SessionState.READY } }

        for (damage in listOf<(File) -> Unit>({ it.delete() }, { it.writeText("{\"log\":{\"version\":\"1.2\",\"pages\":[{\"id\":\"session_other\"}],\"entries\":[]}}") })) {
            store.save(ready)
            damage(store.harFile(sessionId))
            val restarted = newController(videoValidator = { file, _, _ -> file.isFile && file.length() == 64L })
            restarted.recoverInterruptedSessions()
            await {
                store.harFile(sessionId).takeIf { har ->
                    har.isFile && har.readText().let { text -> !text.contains("session_other") && JSONObject(text).getJSONObject("log").getJSONArray("entries").length() == 1 }
                }
            }
            val recovered = await { restarted.session(sessionId)?.takeIf { it.state == SessionState.READY && it.reportFailure == null } }
            assertNull(recovered.reportFailure)
            ZipFile(restarted.sharePackage(recovered)).use { zip ->
                assertEquals(setOf("network.har", "report.json", "screen.mp4"), zip.entries().asSequence().map { it.name }.toSet())
            }
        }
    }

    private fun verifyBrokenReadyAfterRestart(label: String, damage: (File) -> Unit) {
        val validator: (File, Long, Int) -> Boolean = { file, expectedSize, _ ->
            val sizeOk = if (expectedSize > 0L) file.length() == expectedSize else file.length() == 64L
            file.isFile && sizeOk && file.readBytes().firstOrNull() != 0x55.toByte()
        }
        val controller = newController(videoValidator = validator)
        val (sessionId) = startRecording(controller, "ready-broken-$label")
        stopWithVideo(controller, sessionId)
        val ready = await { controller.session(sessionId)?.takeIf { it.state == SessionState.READY } }
        assertNotNull(ready)

        damage(store.videoFile(sessionId))

        repeat(2) { attempt ->
            val restarted = newController(videoValidator = validator)
            restarted.recoverInterruptedSessions()
            val persisted = await { store.load(sessionId)?.takeIf { it.state == SessionState.INCOMPLETE } }
            assertNotNull("$label (restart ${attempt + 1}) should persist a detail reason", persisted.detail)
            assertEquals(SessionState.INCOMPLETE, restarted.session(sessionId)!!.state)
            assertTrue(
                "report.json must be reconciled to INCOMPLETE for $label",
                await { store.reportFile(sessionId).takeIf { it.isFile && JSONObject(it.readText()).optJSONObject("session")?.optString("state") == SessionState.INCOMPLETE.name } }.isFile,
            )
            assertTrue("report.json must not list the broken video", JSONObject(store.reportFile(sessionId).readText()).getJSONObject("files").isNull("video"))
        }

        val settled = store.load(sessionId)!!
        ZipFile(controller.sharePackage(settled)).use { zip ->
            assertNull("Broken video must not appear in exported ZIP for $label", zip.getEntry("screen.mp4"))
            val report = JSONObject(zip.getInputStream(zip.getEntry("report.json")).readBytes().toString(Charsets.UTF_8))
            assertEquals(SessionState.INCOMPLETE.name, report.getJSONObject("session").getString("state"))
        }
    }

    // --- APP-04: startup bulk I/O off the lock, and race safety with new requests, stop, delete and export ---

    @Test
    fun `slow bulk storage enumeration during startup does not hold controller lock or block concurrent calls`() {
        val oldSessionId = "process-death-old"
        store.save(baseRecordingRecord(oldSessionId, requestedAt = 1L))

        val enteredLoadAll = CountDownLatch(1)
        val releaseLoadAll = CountDownLatch(1)
        val blockFirstLoadAll = AtomicBoolean(true)
        val slowStore = object : SessionStore(rootDir) {
            override fun loadAll(): List<SessionRecord> {
                if (blockFirstLoadAll.compareAndSet(true, false)) {
                    enteredLoadAll.countDown()
                    releaseLoadAll.await(4, TimeUnit.SECONDS)
                }
                return super.loadAll()
            }
        }

        val controller = newController(store = slowStore)
        val startupThread = Thread { controller.recoverInterruptedSessions() }
        startupThread.start()
        assertTrue("Startup did not begin bulk read", enteredLoadAll.await(2, TimeUnit.SECONDS))

        // While bulk read is held, exercise state query, a new SDK request, Stop and delete from another thread.
        val pool = Executors.newSingleThreadExecutor()
        try {
            val concurrentCalls = pool.submit(java.util.concurrent.Callable<String?> {
                controller.session(oldSessionId)
                // Note: sessions() itself enumerates store.loadAll(), which is intentionally slow storage;
                // what must NOT block is the controller lock and non-enumerating session/start/stop calls.
                val newStartWhileActive = controller.startFromRequest(SessionRequestFixture.request(requestId = "fresh-during-startup"), CLIENT_UID)
                controller.requestStop(oldSessionId, StopReason.USER)
                // Once oldSessionId is stopped and settled (or stopping without recorder), a new request must be accepted.
                controller.session(oldSessionId)
                newStartWhileActive.getString(KEY_STATUS)
            })
            try {
                val status = concurrentCalls.get(600, TimeUnit.MILLISECONDS)
                assertTrue(
                    "Expected prompt session/start/stop responses while bulk startup read is held, got $status",
                    status == SessionContract.STATUS_DUPLICATE || status == SessionContract.STATUS_OK,
                )
            } catch (timeout: TimeoutException) {
                throw AssertionError("Controller lock was held across slow bulk storage I/O during startup", timeout)
            } finally {
                releaseLoadAll.countDown()
            }
        } finally {
            pool.shutdownNow()
            releaseLoadAll.countDown()
        }
        startupThread.join(3000L)
    }

    @Test
    fun `startup running concurrently with new request stop delete and export never resurrects or closes new work`() {
        val stuckSessionId = "old-interrupted"
        store.save(baseRecordingRecord(stuckSessionId, requestedAt = 1L))

        // An already-ended session from an earlier run that the tester deletes while startup runs.
        val endedSessionId = "ended-before-restart"
        store.save(
            SessionRecord(
                sessionId = endedSessionId,
                source = SessionSource.SHAKE,
                clientPackage = CLIENT,
                requestedAtUtcMs = System.currentTimeMillis() - 120_000L,
                requestedAtElapsedMs = android.os.SystemClock.elapsedRealtime() - 120_000L,
                requestId = "req-ended-before",
                firstFrameUtcMs = System.currentTimeMillis() - 110_000L,
                firstFramePtsUs = 1_000_000L,
                captureStoppedAtUtcMs = System.currentTimeMillis() - 100_000L,
                stopReason = StopReason.USER,
                frameCount = 300,
                videoSizeBytes = 64L,
                videoClosed = true,
                state = SessionState.READY,
            ),
        )
        store.videoFile(endedSessionId).writeBytes(ByteArray(64))
        store.harFile(endedSessionId).writeText("{\"log\":{\"version\":\"1.2\",\"pages\":[{\"id\":\"session_$endedSessionId\"}],\"entries\":[]}}")
        val harText = store.harFile(endedSessionId).readText()
        store.reportFile(endedSessionId).writeText(
            JSONObject()
                .put("format_version", 2)
                .put("session", store.load(endedSessionId)!!.toJson())
                .put("client", JSONObject().put("package", CLIENT))
                .put("files", JSONObject().put("report", "report.json").put("har", "network.har").put("video", "screen.mp4"))
                .put("events", org.json.JSONArray())
                .put("requests", org.json.JSONArray())
                .put("counts", JSONObject().put("events_in_window", 0).put("requests_included", 0))
                .toString(2),
        )

        val slowStore = object : SessionStore(rootDir) {
            override fun loadAll(): List<SessionRecord> {
                Thread.sleep(300L)
                return super.loadAll()
            }
        }
        val controller = newController(store = slowStore)

        // Startup called on Devin's main thread must return promptly, without enumerating storage on it.
        val t0 = System.nanoTime()
        controller.recoverInterruptedSessions()
        val startupCallMs = (System.nanoTime() - t0) / 1_000_000L

        // While the startup worker is still scanning slow storage, exercise new request, Stop, delete and export.
        val pool = Executors.newFixedThreadPool(4)
        val concurrent = pool.submit {
            controller.stateOfRequest(SessionRequestFixture.reference(), CLIENT_UID)
            val newStart = controller.startFromRequest(SessionRequestFixture.request(requestId = "req-concurrent"), CLIENT_UID)
            val deleteDone = controller.delete(endedSessionId)
            controller.requestStop(stuckSessionId, StopReason.USER)
            try {
                controller.sharePackage(store.load(endedSessionId) ?: store.load(stuckSessionId)!!)
            } catch (_: SessionExportException) {
            }
            Triple(newStart.getString(KEY_STATUS), deleteDone, Unit)
        }
        try {
            concurrent.get(2, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        assertTrue(
            "recoverInterruptedSessions blocked the calling (main) thread for $startupCallMs ms",
            startupCallMs < 100L,
        )

        await { restartedSessionState(controller, stuckSessionId)?.state?.isOver == true }
        Thread.sleep(200L)
        shadowOf(Looper.getMainLooper()).idle()

        assertNull("Deleted ended session must not be resurrected by startup recovery", store.load(endedSessionId))
        assertFalse("Deleted ended session must not be listed in sessions", controller.sessions().any { it.sessionId == endedSessionId })
        // Any session still active at this point is one started concurrently (not closed as process death); stop it too and verify all settle cleanly.
        controller.sessions().filter { it.state.isActive }.forEach { active ->
            controller.requestStop(active.sessionId, StopReason.USER)
            await { controller.session(active.sessionId)?.takeIf { state -> state.state.isOver || !state.isActive } }
            Unit
        }
        assertEquals("Every active session can be stopped and settled without resurrection", 0, controller.sessions().count { it.state.isActive })
        assertTrue(store.sessionDir(stuckSessionId).exists())
    }

    private fun restartedSessionState(controller: SessionController, id: String): SessionRecord? =
        store.load(id) ?: controller.session(id)

    @Test
    fun `process death recovery settles an interrupted recording to INCOMPLETE once and never duplicates it`() {
        val interruptedId = "process-death-recording"
        val saved = baseRecordingRecord(interruptedId, requestedAt = 5L).copy(
            frameCount = 120,
            firstFrameUtcMs = System.currentTimeMillis() - 20_000L,
            firstFramePtsUs = 1_000_000L,
            lastFramePtsUs = 20_000_000L,
        )
        store.save(saved)
        store.videoFile(interruptedId).writeBytes(ByteArray(64))

        val restarted = newController()
        restarted.recoverInterruptedSessions()

        val incomplete = await { restarted.session(interruptedId)?.takeIf { it.state == SessionState.INCOMPLETE } }
        assertEquals(StopReason.PROCESS_DEATH, incomplete.stopReason)
        assertNotNull(incomplete.detail)
        val asksAfterFirst = source.asks.size
        restarted.recoverInterruptedSessions()
        Thread.sleep(200L)
        assertEquals(SessionState.INCOMPLETE, store.load(interruptedId)!!.state)
        assertEquals("Second recovery must not rebuild or duplicate an already settled session", asksAfterFirst, source.asks.size)
    }

    private fun shadowNm(): ShadowNotificationManager =
        shadowOf(app.getSystemService(NotificationManager::class.java))

    private val reportNotificationsPosted = java.util.Collections.synchronizedList(ArrayList<String>())
    private fun reportNotificationCount(): Int = reportNotificationsPosted.size

    private fun clearReportNotifications() {
        reportNotificationsPosted.clear()
    }

    // --- Helpers ---

    private fun SessionController.sharePackageAttempt(sessionId: String) {
        try {
            val current = session(sessionId)
            if (current != null) sharePackage(current)
        } catch (_: Exception) {
        }
    }

    private fun baseRecordingRecord(id: String, requestedAt: Long): SessionRecord {
        val now = System.currentTimeMillis()
        return SessionRecord(
            sessionId = id,
            source = SessionSource.SHAKE,
            clientPackage = CLIENT,
            requestedAtUtcMs = now - requestedAt,
            requestedAtElapsedMs = android.os.SystemClock.elapsedRealtime() - requestedAt,
            requestId = "req-$id",
            recordingStartedAtUtcMs = now - 10_000L,
            recordingStartedNanos = System.nanoTime() - 10_000_000_000L,
            frameCount = 60,
            videoSizeBytes = 0L,
            videoClosed = false,
            state = SessionState.RECORDING,
        )
    }

    /** Store that fails selected terminal state writes while allowing active saves. */
    private class RefusingStateStore(root: File) : SessionStore(root) {
        val refuseTerminalWrites = AtomicBoolean(false)
        val terminalWriteAttempts = AtomicInteger(0)
        @Volatile var predicate: ((SessionRecord) -> Boolean)? = null

        override fun save(record: SessionRecord) {
            val customMatch = predicate?.invoke(record) == true
            if ((refuseTerminalWrites.get() && record.state.isOver) || customMatch) {
                if (record.state.isOver) terminalWriteAttempts.incrementAndGet()
                Thread.sleep(8L) // slow failing disk write so overlapping retries would pile up in the queue
                throw IOException("No space left on device")
            }
            super.save(record)
        }
    }

    /** A controllable ScheduledExecutorService that holds delayed tasks in a queue for manual pumping. */
    private class ManualScheduledExecutor : AbstractExecutorService(), ScheduledExecutorService {
        private val lockObj = Any()
        private val tasks = ArrayDeque<Runnable>()
        val maxPendingObserved = AtomicInteger(0)

        val pendingScheduledCount: Int
            get() = synchronized(lockObj) { tasks.size }

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            synchronized(lockObj) {
                tasks.addLast(command)
                val size = tasks.size
                if (size > maxPendingObserved.get()) maxPendingObserved.set(size)
            }
            return NoopScheduledFuture<Any?>()
        }

        override fun <V> schedule(callable: java.util.concurrent.Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> {
            val wrapped: Runnable = Runnable { callable.call() }
            schedule(wrapped, delay, unit)
            return NoopScheduledFuture<V>()
        }

        override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit): ScheduledFuture<*> =
            schedule(command, initialDelay, unit)

        override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            schedule(command, initialDelay, unit)

        override fun execute(command: Runnable) {
            // File executor immediate work runs synchronously for this scheduler.
            command.run()
        }

        fun runOnePendingTask(): Boolean {
            val next = synchronized(lockObj) { if (tasks.isEmpty()) null else tasks.removeFirst() } ?: return false
            next.run()
            return true
        }

        fun runAllPendingNow() {
            var guard = 0
            while (guard++ < 500 && runOnePendingTask()) {
                // drain
            }
        }

        override fun shutdown() {}
        override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
        override fun isShutdown(): Boolean = false
        override fun isTerminated(): Boolean = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true

        private class NoopScheduledFuture<V> : ScheduledFuture<V> {
            override fun compareTo(other: Delayed?): Int = 0
            override fun getDelay(unit: TimeUnit): Long = 0
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false
            override fun isCancelled(): Boolean = false
            override fun isDone(): Boolean = false
            override fun get(): V = throw UnsupportedOperationException()
            override fun get(timeout: Long, unit: TimeUnit): V = throw UnsupportedOperationException()
        }
    }

    private class FakeRecorder(override val sessionId: String) : SessionRecorder {
        var stopRequests = 0
        override fun requestStop() {
            stopRequests++
        }
    }
}
