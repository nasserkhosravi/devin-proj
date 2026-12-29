package com.khosravi.devin.present.session

import android.app.Application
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
import com.khosravi.devin.present.testing.SessionRequestFixture
import com.khosravi.devin.present.testing.SessionRows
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
import java.util.ArrayDeque
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Delayed
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * APP-05: an unsaved terminal overlay retry must never overwrite a newer overlay that replaced it
 * mid-flight, and must never recreate a session folder or record that was deleted after the retry
 * snapshotted its work.
 */
@RunWith(RobolectricTestRunner::class)
class SessionOverlayRetryTest {

    private lateinit var app: Application
    private lateinit var rootDir: File
    private lateinit var store: SessionStore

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
    }

    @After
    fun tearDown() {
        DevinDbFixture.resetSingleton()
        SessionFixture.forgetSharedController()
    }

    private fun newController(
        store: SessionStore = this.store,
        scheduler: ScheduledExecutorService,
        notifications: SessionNotifications = SessionNotifications(app),
        reportLogSource: SessionLogSource = FakeLogSource(),
        videoOutcomeValidator: ((File, Long, Int) -> VideoValidationResult)? = null,
    ) = SessionController(
        app,
        callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
        videoValidator = if (videoOutcomeValidator == null) { _, _, _ -> true } else null,
        videoOutcomeValidator = videoOutcomeValidator,
        reportDelayMs = 0L,
        reportLogSource = reportLogSource,
        unsavedRetryMs = 50L,
        store = store,
        registeredClients = { setOf(CLIENT) },
        fileExecutorOverride = scheduler,
        notificationSink = notifications,
    )

    private fun startPendingConsent(controller: SessionController, requestId: String): String {
        val response = controller.startFromRequest(SessionRequestFixture.request(requestId = requestId), CLIENT_UID)
        assertEquals(SessionContract.STATUS_OK, response.getString(KEY_STATUS))
        return response.getString(KEY_SESSION_ID)!!
    }

    private fun sessionIoLockOf(controller: SessionController, sessionId: String): Any {
        val mapField = SessionController::class.java.getDeclaredField("sessionIoLocks").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val locks = mapField.get(controller) as java.util.concurrent.ConcurrentHashMap<String, Any>
        return locks.computeIfAbsent(sessionId) { Any() }
    }

    private fun saveOrOverlay(controller: SessionController, record: SessionRecord) {
        val method = SessionController::class.java.getDeclaredMethod("saveOrOverlay", SessionRecord::class.java)
            .apply { isAccessible = true }
        method.invoke(controller, record)
    }

    /**
     * Waits until the failing `completeSession` call has exited [sessionIoLockOf] for [sessionId].
     * `completeSession` holds `sessionIoLock(sessionId)` across the failing `store.save`, adding to
     * `unsavedCompletions`, arming the stale check, and calling `scheduleUnsavedRetry()` (which
     * enqueues the retry on `fileExecutor` outside `lock`). Once [failureReached] signals inside
     * the failing `store.save`, acquiring and releasing the exact `sessionIoLock(sessionId)` on a
     * separate worker cannot finish until `scheduleUnsavedRetry()` has returned.
     */
    private fun awaitSessionIoLockAfterSaveFailure(
        controller: SessionController,
        sessionId: String,
        failureReached: CountDownLatch,
    ) {
        val ioLock = sessionIoLockOf(controller, sessionId)
        val barrierTask = FutureTask<Unit>(Callable {
            assertTrue(
                "Timed out waiting for failure signal before acquiring sessionIoLock for $sessionId",
                failureReached.await(5, TimeUnit.SECONDS),
            )
            synchronized(ioLock) { Unit }
        })
        val barrierThread = Thread(barrierTask, "completion-failure-io-lock-barrier")
        try {
            barrierThread.start()
            barrierTask.get(6, TimeUnit.SECONDS)
        } finally {
            if (barrierThread.isAlive) barrierThread.join(5_000L)
        }
    }

    @Test
    fun `retry that snapshotted an overlay before delete never recreates the session after restart`() {
        val scheduler = ManualScheduledExecutor()
        val refuseCancelled = AtomicBoolean(false)
        val refusingStore = object : SessionStore(rootDir) {
            override fun save(record: SessionRecord) {
                if (refuseCancelled.get() && record.state == SessionState.CANCELLED) {
                    throw IOException("No space left on device")
                }
                super.save(record)
            }
        }
        val reportedIds = java.util.Collections.synchronizedList(ArrayList<String>())
        val notifications = object : SessionNotifications(app) {
            override fun areNotificationsEnabled(): Boolean = true
            override fun showReport(record: SessionRecord, summary: SessionReportSummary) {
                reportedIds.add(record.sessionId)
            }
        }
        val controller = newController(store = refusingStore, scheduler = scheduler, notifications = notifications)
        val sessionId = startPendingConsent(controller, "app05-delete")
        val ioLock = sessionIoLockOf(controller, sessionId)

        refuseCancelled.set(true)
        controller.requestStop(sessionId, StopReason.HOST_CANCELLED, detail = "client cancelled")
        assertEquals(1, scheduler.pendingScheduledCount)
        assertEquals("Cancelled state must not be on disk yet", SessionState.PENDING_CONSENT, store.load(sessionId)?.state)

        val retryTask = FutureTask<Unit>(Callable { scheduler.runOnePendingTask(); Unit })
        val retryThread = Thread(retryTask, "overlay-retry-delete-race")
        try {
            synchronized(ioLock) {
                retryThread.start()
                awaitBlockedOnLock(retryThread)
                // Reentrant for this thread: completes the whole delete while the retry waits outside the lock.
                assertTrue(controller.delete(sessionId))
            }
            retryTask.get(5, TimeUnit.SECONDS)
        } finally {
            if (retryThread.isAlive) retryThread.join(5_000L)
        }

        assertFalse("Retry recreated the deleted session folder", store.sessionDir(sessionId).exists())
        assertNull("Retry recreated session.json of a deleted session", store.load(sessionId))

        // Restart against the same directory: startup recovery must find nothing to recover or notify.
        val restarted = newController(store = refusingStore, scheduler = scheduler, notifications = notifications)
        restarted.recoverInterruptedSessions()
        val restartedReader = SessionController::class.java.getDeclaredField("storeReader").apply { isAccessible = true }
            .let { it.get(restarted) as java.util.concurrent.ExecutorService }
        restartedReader.submit { }.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(restarted.session(sessionId))
        assertFalse(store.sessionDir(sessionId).exists())
        assertTrue("No report notification for a deleted session", reportedIds.isEmpty())
        assertEquals("No pending retry may remain after delete and restart", 0, scheduler.pendingScheduledCount)
    }

    @Test
    fun `retry that snapshotted an older overlay never overwrites a newer overlay on disk`() {
        val scheduler = ManualScheduledExecutor()
        val refuseCancelled = AtomicBoolean(false)
        val refusingStore = object : SessionStore(rootDir) {
            override fun save(record: SessionRecord) {
                if (refuseCancelled.get() && record.state == SessionState.CANCELLED) {
                    throw IOException("No space left on device")
                }
                super.save(record)
            }
        }
        val controller = newController(store = refusingStore, scheduler = scheduler)
        val sessionId = startPendingConsent(controller, "app05-newer")
        val ioLock = sessionIoLockOf(controller, sessionId)

        refuseCancelled.set(true)
        controller.requestStop(sessionId, StopReason.HOST_CANCELLED, detail = "older-overlay")
        assertEquals(1, scheduler.pendingScheduledCount)
        val olderOverlay = controller.session(sessionId)!!
        assertEquals("older-overlay", olderOverlay.detail)

        val retryTask = FutureTask<Unit>(Callable { scheduler.runOnePendingTask(); Unit })
        val retryThread = Thread(retryTask, "overlay-retry-newer-overlay")
        try {
            synchronized(ioLock) {
                retryThread.start()
                awaitBlockedOnLock(retryThread)
                // A newer terminal overlay replaces the older one while the retry waits on sessionIoLock.
                val newer = olderOverlay.copy(detail = "newer-overlay", stopReason = StopReason.USER)
                saveOrOverlay(controller, newer)
                refuseCancelled.set(false)
            }
            retryTask.get(5, TimeUnit.SECONDS)
        } finally {
            if (retryThread.isAlive) retryThread.join(5_000L)
        }

        // Disk must never have been overwritten with the obsolete older overlay.
        assertEquals(
            "Obsolete older overlay was written to disk over a newer pending overlay",
            SessionState.PENDING_CONSENT,
            store.load(sessionId)?.state,
        )
        assertEquals(null, store.load(sessionId)?.detail)

        // Next retry persists only the newer overlay, and it survives a restart.
        scheduler.runAllPendingNow()
        assertEquals(0, scheduler.pendingScheduledCount)
        val restarted = newController(store = refusingStore, scheduler = scheduler)
        assertEquals(SessionState.CANCELLED, restarted.session(sessionId)?.state)
        assertEquals("newer-overlay", restarted.session(sessionId)?.detail)
        assertEquals("newer-overlay", store.load(sessionId)?.detail)
    }

    // --- Focused fix 3: Prevent report rebuilding from recreating a deleted session ---

    private fun invokeSettleReportOf(controller: SessionController, sessionId: String) {
        val method = SessionController::class.java.getDeclaredMethod(
            "settleReportOf",
            String::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        method.invoke(controller, sessionId, true)
    }

    private fun createClosedDeletableNeedingRebuild(
        controller: SessionController,
        requestId: String,
    ): String {
        val sessionId = startPendingConsent(controller, requestId)
        controller.takeForConsent(requestId = null, sessionId = sessionId)
        controller.onConsentGranted(sessionId)
        val bytes = ByteArray(128) { (it + 3).toByte() }
        controller.videoFile(sessionId).writeBytes(bytes)
        val now = System.currentTimeMillis()
        // Closed, non-active INCOMPLETE record with valid video but no report.json yet (eligible for rebuild).
        val closed = store.load(sessionId)!!.copy(
            state = SessionState.INCOMPLETE,
            stopReason = StopReason.USER,
            stopRequestedAtUtcMs = now,
            frameCount = 12,
            videoSizeBytes = bytes.size.toLong(),
            videoClosed = true,
            reportFailure = null,
        )
        store.save(closed)
        store.reportFile(sessionId).delete()
        return sessionId
    }

    @Test
    fun `delete winning while report rebuild waits never recreates record, folder, report or notification after restart`() {
        val scheduler = ManualScheduledExecutor()
        val validationEntered = CountDownLatch(1)
        val releaseValidation = CountDownLatch(1)
        val reportedIds = java.util.Collections.synchronizedList(ArrayList<String>())
        val notifications = object : SessionNotifications(app) {
            override fun areNotificationsEnabled(): Boolean = true
            override fun showReport(record: SessionRecord, summary: SessionReportSummary) {
                reportedIds.add(record.sessionId)
            }
        }
        val controller = newController(
            store = store,
            scheduler = scheduler,
            notifications = notifications,
            videoOutcomeValidator = { _, _, _ ->
                if (Thread.currentThread().name == "rebuild-delete-wins") {
                    validationEntered.countDown()
                    if (!releaseValidation.await(4, TimeUnit.SECONDS)) {
                        throw AssertionError("Timed out waiting for releaseValidation before rebuild-delete-wins validation")
                    }
                }
                VideoValidationResult.Valid
            },
        )
        val sessionId = createClosedDeletableNeedingRebuild(controller, "fix3-delete-wins")

        val rebuildTask = FutureTask<Unit>(Callable {
            invokeSettleReportOf(controller, sessionId)
        })
        val rebuildThread = Thread(rebuildTask, "rebuild-delete-wins")
        try {
            rebuildThread.start()
            assertTrue("Rebuild must reach validation outside lock", validationEntered.await(4, TimeUnit.SECONDS))

            assertTrue("Delete must succeed while session is still closed and inactive", controller.delete(sessionId))
            releaseValidation.countDown()
            rebuildTask.get(4, TimeUnit.SECONDS)
        } finally {
            releaseValidation.countDown()
            if (rebuildThread.isAlive) rebuildThread.join(4_000L)
        }

        scheduler.runAllPendingNow()
        shadowOf(Looper.getMainLooper()).idle()

        assertNull("Deleted session record must stay absent", store.load(sessionId))
        assertFalse("Deleted session folder must stay absent", store.sessionDir(sessionId).exists())
        assertFalse("Deleted report must not be rebuilt", store.reportFile(sessionId).exists())
        assertTrue("No report notification may fire for a deleted session", reportedIds.isEmpty())

        // Restart against the same directory and verify nothing returns.
        val restarted = newController(store = store, scheduler = scheduler, notifications = notifications)
        restarted.recoverInterruptedSessions()
        scheduler.runAllPendingNow()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(restarted.session(sessionId))
        assertFalse(store.sessionDir(sessionId).exists())
        assertFalse(store.reportFile(sessionId).exists())
        assertTrue(reportedIds.isEmpty())
    }

    @Test
    fun `delete racing the finalizing transition in settleReportOf never resurrects a deleted session`() {
        val reportedIds = java.util.Collections.synchronizedList(ArrayList<String>())
        val notifications = object : SessionNotifications(app) {
            override fun areNotificationsEnabled(): Boolean = true
            override fun showReport(record: SessionRecord, summary: SessionReportSummary) {
                reportedIds.add(record.sessionId)
            }
        }
        var deleteWinsCount = 0
        var rebuildWinsCount = 0

        repeat(20) { attempt ->
            val scheduler = ManualScheduledExecutor()
            val rebuildLoads = java.util.concurrent.atomic.AtomicInteger(0)
            val deleteTaskRef = java.util.concurrent.atomic.AtomicReference<FutureTask<Boolean>?>(null)
            val deleteThreadRef = java.util.concurrent.atomic.AtomicReference<Thread?>(null)
            lateinit var controller: SessionController
            lateinit var sessionId: String
            val workerName = "rebuild-race-$attempt"

            val racingStore = object : SessionStore(rootDir) {
                override fun load(id: String): SessionRecord? {
                    val result = super.load(id)
                    if (Thread.currentThread().name == workerName && id == sessionId) {
                        val hit = rebuildLoads.incrementAndGet()
                        if (hit == 2) {
                            // Exactly at settleReportOf's fresh load inside sessionIoLock before FINALIZING save.
                            val delTask = FutureTask(Callable { controller.delete(sessionId) })
                            val delThread = Thread(delTask, "delete-race-$attempt")
                            deleteTaskRef.set(delTask)
                            deleteThreadRef.set(delThread)
                            delThread.start()
                            awaitBlockedOnDeleteLock(delThread)
                        }
                    }
                    return result
                }
            }
            controller = newController(
                store = racingStore,
                scheduler = scheduler,
                notifications = notifications,
            )
            sessionId = createClosedDeletableNeedingRebuild(controller, "fix3-race-$attempt")

            val rebuildTask = FutureTask<Unit>(Callable {
                invokeSettleReportOf(controller, sessionId)
            })
            val rebuildThread = Thread(rebuildTask, workerName)
            val deleted: Boolean
            try {
                rebuildThread.start()
                rebuildTask.get(5, TimeUnit.SECONDS)
                val delTask = deleteTaskRef.get()
                assertTrue("Delete thread never started on attempt $attempt", delTask != null)
                deleted = delTask!!.get(5, TimeUnit.SECONDS)
            } finally {
                if (rebuildThread.isAlive) rebuildThread.join(5_000L)
                deleteThreadRef.get()?.let { if (it.isAlive) it.join(5_000L) }
            }

            scheduler.runAllPendingNow()
            shadowOf(Looper.getMainLooper()).idle()

            if (deleted) {
                deleteWinsCount++
                assertNull("Attempt $attempt: deleted session.json was recreated", store.load(sessionId))
                assertFalse("Attempt $attempt: deleted session folder was recreated", store.sessionDir(sessionId).exists())
                assertFalse("Attempt $attempt: report.json was recreated for deleted session", store.reportFile(sessionId).exists())
                assertFalse("Attempt $attempt: notification fired for deleted session", sessionId in reportedIds)
                val restarted = newController(store = store, scheduler = scheduler, notifications = notifications)
                restarted.recoverInterruptedSessions()
                scheduler.runAllPendingNow()
                shadowOf(Looper.getMainLooper()).idle()
                assertNull("Attempt $attempt: deleted session returned after restart", restarted.session(sessionId))
                assertFalse(store.sessionDir(sessionId).exists())
            } else {
                rebuildWinsCount++
                val current = store.load(sessionId)
                assertTrue(
                    "Attempt $attempt: delete returning false must mean rebuild moved session to active FINALIZING (or finished), was ${current?.state}",
                    current != null && (current.state == SessionState.FINALIZING || current.state == SessionState.READY || current.state == SessionState.INCOMPLETE),
                )
                // Clean up winner session so next attempt starts with no active session.
                // Use `racingStore` (same `@Synchronized` monitor as the controller's store writes) and hold
                // `sessionIoLock` so no background save/delete can race `session.json.tmp` rename.
                synchronized(sessionIoLockOf(controller, sessionId)) {
                    if (store.load(sessionId)?.state == SessionState.FINALIZING) {
                        racingStore.load(sessionId)?.let { latest ->
                            if (latest.state == SessionState.FINALIZING) {
                                racingStore.save(latest.copy(state = SessionState.INCOMPLETE))
                            }
                        }
                    }
                    assertTrue("Attempt $attempt: winner session must be deletable during cleanup", controller.delete(sessionId))
                }
            }
        }
        assertTrue("Expected at least one ordering to be exercised (deleteWins=$deleteWinsCount, rebuildWins=$rebuildWinsCount)", deleteWinsCount + rebuildWinsCount == 20)
    }

    @Test
    fun `normal report rebuild of a closed incomplete session still succeeds`() {
        val scheduler = ManualScheduledExecutor()
        val reportedIds = java.util.Collections.synchronizedList(ArrayList<String>())
        val notifications = object : SessionNotifications(app) {
            override fun areNotificationsEnabled(): Boolean = true
            override fun showReport(record: SessionRecord, summary: SessionReportSummary) {
                reportedIds.add(record.sessionId)
            }
        }
        val controller = newController(store = store, scheduler = scheduler, notifications = notifications)
        val sessionId = createClosedDeletableNeedingRebuild(controller, "fix3-normal-rebuild")

        invokeSettleReportOf(controller, sessionId)
        val rebuiltReady = SessionFixture.await(5_000L) {
            scheduler.runAllPendingNow()
            shadowOf(Looper.getMainLooper()).idle()
            store.load(sessionId)?.takeIf { it.state == SessionState.READY && store.reportFile(sessionId).isFile }
        }
        assertNotNull("Timed out waiting for rebuilt READY state after report rebuild", rebuiltReady)

        assertEquals(SessionState.READY, store.load(sessionId)?.state)
        assertTrue("Rebuilt report.json must exist", store.reportFile(sessionId).isFile)
        assertTrue("Rebuilt network.har must exist", store.harFile(sessionId).isFile)
        assertTrue(sessionId in reportedIds)
    }

    // --- Fix C (PR #205): Retire only superseded overlay after successful FINALIZING transition ---

    private fun pausingLogSource(
        entered: CountDownLatch,
        release: CountDownLatch,
    ): SessionLogSource {
        val delegate = FakeLogSource()
        return object : SessionLogSource by delegate {
            override fun readEvents(clientPackage: String, fromUtcMs: Long, toUtcMs: Long): RowRead {
                entered.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw AssertionError("Timed out waiting for release of pausingLogSource.readEvents for $clientPackage")
                }
                return delegate.readEvents(clientPackage, fromUtcMs, toUtcMs)
            }

            override fun readAttempts(
                clientPackage: String,
                writtenSinceUtcMs: Long,
                alsoRowIds: List<Long>,
                pendingOnly: Boolean,
            ): RowRead {
                entered.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw AssertionError("Timed out waiting for release of pausingLogSource.readAttempts for $clientPackage")
                }
                return delegate.readAttempts(clientPackage, writtenSinceUtcMs, alsoRowIds, pendingOnly)
            }
        }
    }

    @Test
    fun `successful finalizing transition retires superseded overlay so stale retry cannot revert it and delete respects finalizing`() {
        val scheduler = ManualScheduledExecutor()
        val refuseIncomplete = AtomicBoolean(false)
        val staleIncompleteSaves = java.util.concurrent.atomic.AtomicInteger(0)
        val reportEntered = CountDownLatch(1)
        val releaseReport = CountDownLatch(1)
        val customStore = object : SessionStore(rootDir) {
            override fun save(record: SessionRecord) {
                if (record.state == SessionState.INCOMPLETE && record.detail == "old-terminal-overlay") {
                    if (refuseIncomplete.get()) {
                        throw IOException("Disk temporarily read-only")
                    }
                    staleIncompleteSaves.incrementAndGet()
                }
                super.save(record)
            }
        }
        val controller = newController(
            store = customStore,
            scheduler = scheduler,
            reportLogSource = pausingLogSource(reportEntered, releaseReport),
        )
        val sessionId = createClosedDeletableNeedingRebuild(controller, "fixc-supersede")
        val initialClosed = store.load(sessionId)!!

        // Force persistence of a terminal INCOMPLETE overlay to fail and hold its queued retry.
        refuseIncomplete.set(true)
        val oldOverlay = initialClosed.copy(state = SessionState.INCOMPLETE, detail = "old-terminal-overlay")
        saveOrOverlay(controller, oldOverlay)
        assertEquals("Superseded overlay retry must be queued", 1, scheduler.pendingScheduledCount)
        assertEquals("old-terminal-overlay", controller.session(sessionId)?.detail)
        assertNull("Superseded overlay must not be on disk yet", store.load(sessionId)?.detail)

        // Restore writable storage and start a report rebuild before the queued retry executes.
        refuseIncomplete.set(false)
        invokeSettleReportOf(controller, sessionId)

        // Pause report completion after FINALIZING is written (reportBuilder runs on its own thread; queued retry sits in scheduler).
        val staleRetry = scheduler.pollOnePendingTask()!!
        try {
            assertTrue("Report build must enter log read after FINALIZING write", reportEntered.await(5, TimeUnit.SECONDS))

            assertEquals("Persisted state must be FINALIZING", SessionState.FINALIZING, store.load(sessionId)?.state)
            assertEquals("Effective state must be FINALIZING, not superseded overlay", SessionState.FINALIZING, controller.session(sessionId)?.state)

            // Drain the old queued retry: it must not overwrite FINALIZING with old-terminal-overlay.
            staleRetry.run()
            assertEquals("Stale retry must not revert persisted FINALIZING state", SessionState.FINALIZING, store.load(sessionId)?.state)
            assertEquals("Stale retry must not revert effective FINALIZING state", SessionState.FINALIZING, controller.session(sessionId)?.state)
            assertEquals("Stale retry must not write superseded overlay to disk", 0, staleIncompleteSaves.get())

            // Delete must respect the active FINALIZING transition.
            assertFalse("Delete must return false while report rebuild FINALIZING transition is active", controller.delete(sessionId))
            assertEquals(SessionState.FINALIZING, store.load(sessionId)?.state)

            // Finish the report rebuild and verify consistent state after restart.
            // Because oldOverlay carried a non-null detail, SessionRecord.asEnded() resolves to INCOMPLETE with a rebuilt report.
            releaseReport.countDown()
            val settled = SessionFixture.await(5_000L) {
                scheduler.runAllPendingNow()
                shadowOf(Looper.getMainLooper()).idle()
                store.load(sessionId)?.takeIf { it.state == SessionState.INCOMPLETE && store.reportFile(sessionId).isFile }
            }
            assertNotNull("Timed out waiting for persisted INCOMPLETE after report rebuild", settled)
        } finally {
            releaseReport.countDown()
        }

        scheduler.runAllPendingNow()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SessionState.INCOMPLETE, store.load(sessionId)?.state)
        assertNull(store.load(sessionId)?.reportFailure)
        assertTrue("Rebuilt report.json must exist", store.reportFile(sessionId).isFile)

        val restarted = newController(store = customStore, scheduler = scheduler)
        restarted.recoverInterruptedSessions()
        scheduler.runAllPendingNow()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(SessionState.INCOMPLETE, restarted.session(sessionId)?.state)
        assertEquals(SessionState.INCOMPLETE, store.load(sessionId)?.state)
    }

    @Test
    fun `failed finalizing write in settleReportOf retains recoverable overlay and pending retry`() {
        val scheduler = ManualScheduledExecutor()
        val refuseIncomplete = AtomicBoolean(false)
        val refuseFinalizing = AtomicBoolean(false)
        val customStore = object : SessionStore(rootDir) {
            override fun save(record: SessionRecord) {
                if (refuseIncomplete.get() && record.state == SessionState.INCOMPLETE && record.detail == "recoverable-overlay") {
                    throw IOException("Disk temporarily read-only for INCOMPLETE")
                }
                if (refuseFinalizing.get() && record.state == SessionState.FINALIZING) {
                    throw IOException("Disk temporarily read-only for FINALIZING")
                }
                super.save(record)
            }
        }
        val controller = newController(store = customStore, scheduler = scheduler)
        val sessionId = createClosedDeletableNeedingRebuild(controller, "fixc-write-fail")
        val initialClosed = store.load(sessionId)!!

        refuseIncomplete.set(true)
        val overlay = initialClosed.copy(state = SessionState.INCOMPLETE, detail = "recoverable-overlay")
        saveOrOverlay(controller, overlay)
        assertEquals(1, scheduler.pendingScheduledCount)

        // Fail the FINALIZING write inside settleReportOf: overlay and pending retry must stay intact.
        refuseFinalizing.set(true)
        invokeSettleReportOf(controller, sessionId)
        assertEquals(SessionState.INCOMPLETE, controller.session(sessionId)?.state)
        assertEquals("recoverable-overlay", controller.session(sessionId)?.detail)
        assertNull(store.load(sessionId)?.detail)

        // Once storage becomes writable again, the retained pending retry persists the recoverable overlay.
        refuseIncomplete.set(false)
        refuseFinalizing.set(false)
        assertTrue("Pending retry must still be queued", scheduler.runOnePendingTask())
        assertEquals("recoverable-overlay", store.load(sessionId)?.detail)
        assertEquals(SessionState.INCOMPLETE, store.load(sessionId)?.state)
    }

    @Test
    fun `successful finalizing transition preserves a newer overlay and unrelated session overlays`() {
        val scheduler = ManualScheduledExecutor()
        val refuseIncomplete = AtomicBoolean(false)
        val armed = AtomicBoolean(false)
        val injectedNewer = AtomicBoolean(false)
        lateinit var controller: SessionController
        val targetSessionId = java.util.concurrent.atomic.AtomicReference<String?>(null)
        lateinit var newerOverlay: SessionRecord
        val customStore = object : SessionStore(rootDir) {
            override fun save(record: SessionRecord) {
                if (refuseIncomplete.get() && record.state == SessionState.INCOMPLETE) {
                    throw IOException("Disk temporarily read-only for overlay")
                }
                super.save(record)
                if (armed.get() && record.sessionId == targetSessionId.get() && record.state == SessionState.FINALIZING && injectedNewer.compareAndSet(false, true)) {
                    val injectTask = FutureTask<Unit>(Callable {
                        saveOrOverlay(controller, newerOverlay)
                    })
                    val injectThread = Thread(injectTask, "fixc-inject-newer-overlay")
                    try {
                        injectThread.start()
                        injectTask.get(4, TimeUnit.SECONDS)
                    } finally {
                        if (injectThread.isAlive) injectThread.join(4_000L)
                    }
                }
            }
        }
        controller = newController(store = customStore, scheduler = scheduler)
        val sessionId = createClosedDeletableNeedingRebuild(controller, "fixc-newer-target")
        targetSessionId.set(sessionId)
        val otherSessionId = createClosedDeletableNeedingRebuild(controller, "fixc-newer-other")
        val initialClosed = store.load(sessionId)!!
        val otherClosed = store.load(otherSessionId)!!

        refuseIncomplete.set(true)
        val oldOverlay = initialClosed.copy(state = SessionState.INCOMPLETE, detail = "old-target-overlay")
        newerOverlay = initialClosed.copy(state = SessionState.INCOMPLETE, detail = "newer-target-overlay")
        val otherOverlay = otherClosed.copy(state = SessionState.INCOMPLETE, detail = "other-session-overlay")
        saveOrOverlay(controller, oldOverlay)
        saveOrOverlay(controller, otherOverlay)

        // FINALIZING saves successfully, while a newer overlay replaces oldOverlay before lock re-entry.
        armed.set(true)
        invokeSettleReportOf(controller, sessionId)
        assertTrue("Test must have injected newerOverlay after FINALIZING save", injectedNewer.get())

        assertEquals("Newer overlay must not be retired by exact removal of superseded overlay", "newer-target-overlay", controller.session(sessionId)?.detail)
        assertEquals("Other session overlay must remain untouched", "other-session-overlay", controller.session(otherSessionId)?.detail)

        // Once writable, draining retries persists both preserved overlays cleanly.
        refuseIncomplete.set(false)
        scheduler.runOnePendingTask()
        assertEquals("newer-target-overlay", store.load(sessionId)?.detail)
        assertEquals("other-session-overlay", store.load(otherSessionId)?.detail)
    }

    // --- P2: Report completion before a newer pending terminal write retries ---

    private fun invokeOnReportFailed(controller: SessionController, sessionId: String, error: String) {
        val method = SessionController::class.java.getDeclaredMethod(
            "onReportFailed",
            String::class.java,
            String::class.java,
        ).apply { isAccessible = true }
        method.invoke(controller, sessionId, error)
    }

    private fun invokeCompleteSession(controller: SessionController, sessionId: String) {
        val method = SessionController::class.java.getDeclaredMethod(
            "completeSession",
            String::class.java,
            VideoValidationResult::class.java,
        ).apply { isAccessible = true }
        method.invoke(controller, sessionId, VideoValidationResult.Valid)
    }

    private fun runWorkerBlocking(name: String, block: () -> Unit): FutureTask<Unit> {
        val task = FutureTask<Unit>(Callable { block() })
        Thread(task, name).start()
        return task
    }

    private class CompletionFixture(
        val sessionId: String,
        val newerOverlay: SessionRecord,
        val customStore: SessionStore,
        val refuseTerminalSave: AtomicBoolean,
        val refuseOverlaySave: AtomicBoolean,
        val notifiedRecords: MutableList<SessionRecord>,
        val unrelatedSessionId: String?,
        val unrelatedOverlay: SessionRecord?,
        val allowUnrelatedOverlayWrites: (() -> Unit)?,
    )

    /**
     * Builds a real report.json + network.har through SessionReportBuilder (settleReportOf ->
     * buildLater -> onReportBuilt -> completeSession) for a closed FINALIZING session, refusing
     * the terminal session.json write so disk stays FINALIZING with a queued unsavedCompletions retry.
     * Then, under `sessionIoLock` via legitimate production `onReportFailed`, stores a newer INCOMPLETE
     * overlay (distinct `state` and `reportFailure`; distinct non-null `detail` on overlay is covered by the
     * third test below) whose save is refused and queued in [ManualScheduledExecutor].
     */
    private fun buildCompletionFixture(
        scheduler: ManualScheduledExecutor,
        requestId: String,
        targetDetail: String? = null,
        newerError: String = "newer-pending-error",
        withUnrelatedOverlay: Boolean = false,
    ): Pair<SessionController, CompletionFixture> {
        val terminalSaveAttempts = AtomicInteger(0)
        val terminalSaveReached = CountDownLatch(1)
        val refuseTerminalSave = AtomicBoolean(true)
        val refuseOverlaySave = AtomicBoolean(true)
        val sessionIdRef = AtomicReference<String?>(null)
        val unrelatedIdRef = AtomicReference<String?>(null)
        val refuseUnrelatedOverlay = AtomicBoolean(true)
        val notifiedRecords = java.util.Collections.synchronizedList(ArrayList<SessionRecord>())
        val notifications = object : SessionNotifications(app) {
            override fun areNotificationsEnabled(): Boolean = true
            override fun showReport(record: SessionRecord, summary: SessionReportSummary) {
                notifiedRecords.add(record)
            }
        }

        val customStore = object : SessionStore(rootDir) {
            override fun save(record: SessionRecord) {
                if (refuseUnrelatedOverlay.get() && record.sessionId == unrelatedIdRef.get() &&
                    record.state == SessionState.CANCELLED && record.detail == "unrelated-cancel-detail"
                ) {
                    throw IOException("Disk temporarily refuses unrelated overlay")
                }
                val sid = sessionIdRef.get()
                if (sid != null && record.sessionId == sid) {
                    if (refuseOverlaySave.get() && record.reportFailure == "The report could not be built: $newerError") {
                        throw IOException("Disk temporarily refuses newer pending overlay")
                    }
                    val matchesCompletedTarget = record.reportFailure == null &&
                        if (targetDetail == null) record.state == SessionState.READY else record.state == SessionState.INCOMPLETE
                    if (refuseTerminalSave.get() && matchesCompletedTarget) {
                        terminalSaveAttempts.incrementAndGet()
                        terminalSaveReached.countDown()
                        throw IOException("Disk temporarily read-only for completed state")
                    }
                }
                super.save(record)
            }
        }

        val logSource = FakeLogSource()
        val controller = newController(
            store = customStore,
            scheduler = scheduler,
            notifications = notifications,
            reportLogSource = logSource,
            videoOutcomeValidator = { _, _, _ -> VideoValidationResult.Valid },
        )
        val sessionId = startPendingConsent(controller, requestId)
        sessionIdRef.set(sessionId)
        controller.takeForConsent(requestId = null, sessionId = sessionId)
        controller.onConsentGranted(sessionId)
        val bytes = ByteArray(128) { (it + 5).toByte() }
        controller.videoFile(sessionId).writeBytes(bytes)
        val now = System.currentTimeMillis()
        val seeded = customStore.load(sessionId)!!.copy(
            state = SessionState.FINALIZING,
            stopReason = StopReason.USER,
            detail = targetDetail,
            requestedAtUtcMs = now - 40_000L,
            recordingStartedAtUtcMs = now - 35_000L,
            firstFrameUtcMs = now - 30_000L,
            firstFramePtsUs = 1_000_000L,
            lastFrameUtcMs = now - 21_000L,
            lastFramePtsUs = 10_000_000L,
            stopRequestedAtUtcMs = now - 21_000L,
            captureStoppedAtUtcMs = now - 20_000L,
            frameCount = 12,
            videoSizeBytes = bytes.size.toLong(),
            videoClosed = true,
            reportFailure = null,
        )
        logSource.events = listOf(SessionRows.event(11, seeded.firstFrameUtcMs!! + 500L, tag = "qa", value = "captured"))
        customStore.save(seeded)

        invokeSettleReportOf(controller, sessionId)
        assertTrue(
            "Report completion must reach its terminal session.json save branch for $requestId",
            terminalSaveReached.await(8, TimeUnit.SECONDS),
        )
        awaitSessionIoLockAfterSaveFailure(controller, sessionId, terminalSaveReached)
        assertTrue("Report must be written to disk", customStore.reportFile(sessionId).isFile)
        assertTrue("HAR must be written to disk", customStore.harFile(sessionId).isFile)
        assertEquals(SessionState.FINALIZING, customStore.load(sessionId)?.state)
        assertTrue("Completion retry must be queued", scheduler.pendingScheduledCount >= 1)
        val attemptsBeforeOverlay = terminalSaveAttempts.get()

        invokeOnReportFailed(controller, sessionId, newerError)
        val newerOverlay = controller.session(sessionId)!!
        assertEquals(SessionState.INCOMPLETE, newerOverlay.state)
        assertEquals("The report could not be built: $newerError", newerOverlay.reportFailure)
        assertEquals("Newer overlay write must have failed so disk stays FINALIZING", SessionState.FINALIZING, customStore.load(sessionId)?.state)
        assertEquals("Effective state before completion must be the newer overlay", newerOverlay, controller.session(sessionId))
        assertTrue("Newer overlay retry must be queued (and held in ManualScheduledExecutor)", scheduler.pendingScheduledCount >= 1)
        assertEquals("No completion save may run while retry is held", attemptsBeforeOverlay, terminalSaveAttempts.get())

        var unrelatedBefore: SessionRecord? = null
        var allowUnrelatedWrites: (() -> Unit)? = null
        if (withUnrelatedOverlay) {
            val otherId = startPendingConsent(controller, "$requestId-unrelated")
            unrelatedIdRef.set(otherId)
            controller.requestStop(otherId, StopReason.HOST_CANCELLED, detail = "unrelated-cancel-detail")
            unrelatedBefore = controller.session(otherId)!!
            assertEquals(SessionState.CANCELLED, unrelatedBefore.state)
            assertEquals("unrelated-cancel-detail", unrelatedBefore.detail)
            assertEquals(SessionState.PENDING_CONSENT, customStore.load(otherId)?.state)
            allowUnrelatedWrites = { refuseUnrelatedOverlay.set(false) }
        }

        return controller to CompletionFixture(
            sessionId = sessionId,
            newerOverlay = newerOverlay,
            customStore = customStore,
            refuseTerminalSave = refuseTerminalSave,
            refuseOverlaySave = refuseOverlaySave,
            notifiedRecords = notifiedRecords,
            unrelatedSessionId = unrelatedBefore?.sessionId,
            unrelatedOverlay = unrelatedBefore,
            allowUnrelatedOverlayWrites = allowUnrelatedWrites,
        )
    }

    /**
     * Verifies newer overlay survives on disk and after restart, report metadata matches the final
     * record once reconciled, and the superseded stale completion target was neither notified nor saved.
     */
    private fun assertOverlaySurvivedCompletionAndRetry(
        controller: SessionController,
        fixture: CompletionFixture,
        scheduler: ManualScheduledExecutor,
        otherOverlayCheck: (() -> Unit)? = null,
    ) {
        val sessionId = fixture.sessionId
        val finalRecord = fixture.customStore.load(sessionId)
            ?: throw AssertionError("Expected session.json on disk after retry drain for $sessionId")
        assertEquals("Newer overlay state must be on disk", fixture.newerOverlay.state, finalRecord.state)
        assertEquals("Newer overlay reportFailure must survive on disk", fixture.newerOverlay.reportFailure, finalRecord.reportFailure)
        assertEquals("Newer overlay detail must survive on disk", fixture.newerOverlay.detail, finalRecord.detail)
        assertEquals("Effective record must equal persisted newer record", finalRecord, controller.session(sessionId))

        scheduler.runAllPendingNow()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, scheduler.pendingScheduledCount)

        assertFalse("A session still carrying reportFailure must not be shareable", controller.canShare(finalRecord))

        val restartScheduler = ManualScheduledExecutor()
        val restartedNotifications = java.util.Collections.synchronizedList(ArrayList<String>())
        val restarted = newController(
            store = fixture.customStore,
            scheduler = restartScheduler,
            notifications = object : SessionNotifications(app) {
                override fun areNotificationsEnabled(): Boolean = true
                override fun showReport(record: SessionRecord, summary: SessionReportSummary) {
                    restartedNotifications.add(record.sessionId)
                }
            },
            reportLogSource = FakeLogSource(),
            videoOutcomeValidator = { _, _, _ -> VideoValidationResult.Valid },
        )
        assertEquals("Newer record must survive restart", fixture.newerOverlay.reportFailure, restarted.session(sessionId)?.reportFailure)
        assertEquals("Newer state must survive restart", fixture.newerOverlay.state, restarted.session(sessionId)?.state)
        assertEquals("Effective record matches durable record after restart", fixture.customStore.load(sessionId), restarted.session(sessionId))
        assertFalse("Restart must not post a stale ready notification for a failed overlay", sessionId in restartedNotifications)

        // Reconcile after restart through the production startup recovery path: report is rebuilt to match the
        // surviving record and report.json "session" metadata must match the final durable record.
        val storeReaderField = SessionController::class.java.getDeclaredField("storeReader").apply { isAccessible = true }
        val storeReader = storeReaderField.get(restarted) as java.util.concurrent.ExecutorService
        restarted.recoverInterruptedSessions()
        storeReader.submit { }.get(8, TimeUnit.SECONDS)
        restartScheduler.runAllPendingNow()
        shadowOf(Looper.getMainLooper()).idle()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        var lastSeen: SessionRecord? = null
        while (System.nanoTime() < deadline) {
            restartScheduler.runAllPendingNow()
            shadowOf(Looper.getMainLooper()).idle()
            lastSeen = fixture.customStore.load(sessionId)
            if (lastSeen?.let { it.reportFailure == null && it.state.isOver && it.state != SessionState.CANCELLED } == true) break
            Thread.sleep(20L)
        }
        val reconciled = lastSeen?.takeIf { it.reportFailure == null && it.state.isOver && it.state != SessionState.CANCELLED }
            ?: throw AssertionError("Timed out waiting for reconciled terminal record; last=$lastSeen reportState=${JSONObject(fixture.customStore.reportFile(sessionId).readText()).getJSONObject("session").optString("state")}")
        assertEquals("Reconciled terminal record must keep surviving report outcome", fixture.newerOverlay.asEnded(), reconciled)
        assertEquals("Reconciled record must be durable", reconciled, fixture.customStore.load(sessionId))
        val reportSession = JSONObject(fixture.customStore.reportFile(sessionId).readText()).getJSONObject("session")
        assertEquals(sessionId, reportSession.getString("session_id"))
        assertEquals("report.json session.state must match final durable state", reconciled.state.name, reportSession.getString("state"))
        assertEquals(
            "report.json session.report_failure must match final durable record",
            reconciled.reportFailure,
            reportSession.optString("report_failure")?.takeIf { it.isNotEmpty() },
        )
        assertFalse(
            "Stale completion must not post a ready notification while a newer overlay is pending",
            fixture.notifiedRecords.any { it.sessionId == sessionId && it.reportFailure == null && it.state != SessionState.INCOMPLETE },
        )
        otherOverlayCheck?.invoke()
    }

    @Test
    fun `valid completion before newer pending overlay retry preserves newer state and drains cleanly`() {
        // Case 1: stale completion target is READY (targetDetail = null), newer overlay is INCOMPLETE + reportFailure.
        run {
            val scheduler = ManualScheduledExecutor()
            val (controller, fixture) = buildCompletionFixture(scheduler, "p2-completion-first", targetDetail = null)
            val sessionId = fixture.sessionId

            // Hold retry completely: remove queued retry tasks without executing them while completion runs.
            val heldTasks = ArrayList<Runnable>()
            while (true) {
                val next = scheduler.pollOnePendingTask() ?: break
                heldTasks.add(next)
            }

            // Force valid completion to finish first on a worker, proving it reached the store.save branch
            // (refuseTerminalSave = false lets target save; FutureTask.get propagates worker exceptions).
            fixture.refuseTerminalSave.set(false)
            runWorkerBlocking("p2-forced-completion") {
                invokeCompleteSession(controller, sessionId)
            }.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()

            // BEFORE releasing retry, observe effective state and disk.
            assertEquals(
                "Newer overlay must remain effective before retry is released",
                fixture.newerOverlay,
                controller.session(sessionId),
            )
            assertEquals(
                "Disk must NOT be overwritten with stale completion target before retry",
                SessionState.FINALIZING,
                fixture.customStore.load(sessionId)?.state,
            )

            // Release the held retry and drain until durable quiescence.
            fixture.refuseOverlaySave.set(false)
            heldTasks.forEach { it.run() }
            scheduler.runAllPendingNow()
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(
                "Timed out waiting for newer overlay retry to persist and queue to drain",
                SessionFixture.await(5_000L) {
                    scheduler.runAllPendingNow()
                    fixture.customStore.load(sessionId)?.takeIf {
                        it.reportFailure == fixture.newerOverlay.reportFailure && scheduler.pendingScheduledCount == 0
                    }
                },
            )
            assertOverlaySurvivedCompletionAndRetry(controller, fixture, scheduler)
        }

        // Case 2: completion target is INCOMPLETE with detail, newer overlay has distinct reportFailure and
        // also a distinct detail via newer detail overlay path (verified below for detail overlay too).
        run {
            val scheduler = ManualScheduledExecutor()
            val (controller, fixture) = buildCompletionFixture(
                scheduler,
                "p2-completion-first-incomplete",
                targetDetail = "original-finalizing-detail",
                newerError = "second-attempt-report-failure",
            )
            val heldTasks = ArrayList<Runnable>()
            while (true) {
                val next = scheduler.pollOnePendingTask() ?: break
                heldTasks.add(next)
            }
            fixture.refuseTerminalSave.set(false)
            runWorkerBlocking("p2-forced-completion-2") {
                invokeCompleteSession(controller, fixture.sessionId)
            }.get(5, TimeUnit.SECONDS)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(fixture.newerOverlay, controller.session(fixture.sessionId))
            assertEquals(
                "Disk FINALIZING detail must not be overwritten by completion while newer overlay is held",
                "original-finalizing-detail",
                fixture.customStore.load(fixture.sessionId)?.detail,
            )
            assertEquals(SessionState.FINALIZING, fixture.customStore.load(fixture.sessionId)?.state)

            fixture.refuseOverlaySave.set(false)
            heldTasks.forEach { it.run() }
            scheduler.runAllPendingNow()
            shadowOf(Looper.getMainLooper()).idle()
            SessionFixture.await(5_000L) {
                scheduler.runAllPendingNow()
                fixture.customStore.load(fixture.sessionId)?.takeIf {
                    it.reportFailure == fixture.newerOverlay.reportFailure && scheduler.pendingScheduledCount == 0
                }
            }
            assertOverlaySurvivedCompletionAndRetry(controller, fixture, scheduler)
        }
    }

    @Test
    fun `newer pending overlay retry before valid completion wins and unrelated session overlays stay intact`() {
        val scheduler = ManualScheduledExecutor()
        val (controller, fixture) = buildCompletionFixture(
            scheduler,
            "p2-reverse-main",
            targetDetail = null,
            withUnrelatedOverlay = true,
        )
        assertNotNull("Unrelated session overlay must have been created", fixture.unrelatedSessionId)
        val unrelatedId = fixture.unrelatedSessionId!!
        val unrelatedOverlay = fixture.unrelatedOverlay!!
        assertEquals("unrelated-cancel-detail", unrelatedOverlay.detail)
        assertEquals(SessionState.PENDING_CONSENT, fixture.customStore.load(unrelatedId)?.state)

        // Retry runs FIRST for all held tasks (persisting both newer overlays), then completion runs and must not clobber them.
        fixture.refuseOverlaySave.set(false)
        fixture.refuseTerminalSave.set(false)
        fixture.allowUnrelatedOverlayWrites?.invoke()
        scheduler.runAllPendingNow()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(
            "Timed out waiting for held retries to persist newer overlay and unrelated overlay",
            SessionFixture.await(5_000L) {
                scheduler.runAllPendingNow()
                val diskA = fixture.customStore.load(fixture.sessionId)
                val diskB = fixture.customStore.load(unrelatedId)
                if (diskA?.reportFailure == fixture.newerOverlay.reportFailure && diskB?.detail == "unrelated-cancel-detail" &&
                    diskB.state == SessionState.CANCELLED
                ) diskA else null
            },
        )

        // Now run valid completion after retry succeeded: must not overwrite the newer reportFailure with stale READY.
        runWorkerBlocking("p2-completion-after-retry") {
            invokeCompleteSession(controller, fixture.sessionId)
        }.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(SessionState.CANCELLED, fixture.customStore.load(unrelatedId)?.state)
        assertEquals("unrelated-cancel-detail", fixture.customStore.load(unrelatedId)?.detail)
        assertEquals(unrelatedOverlay, controller.session(unrelatedId))

        assertOverlaySurvivedCompletionAndRetry(
            controller,
            fixture,
            scheduler,
            otherOverlayCheck = {
                assertEquals(SessionState.CANCELLED, fixture.customStore.load(unrelatedId)?.state)
                assertEquals("unrelated-cancel-detail", fixture.customStore.load(unrelatedId)?.detail)
            },
        )
    }

    @Test
    fun `newer pending INCOMPLETE overlay retry before stale INCOMPLETE completion keeps newer failure and detail`() {
        val originalDetail = "original-finalizing-detail"
        val newerError = "second-attempt-report-failure"
        val scheduler = ManualScheduledExecutor()
        val (controller, fixture) = buildCompletionFixture(
            scheduler,
            "p3-incomplete-retry-first",
            targetDetail = originalDetail,
            newerError = newerError,
            withUnrelatedOverlay = true,
        )
        val sessionId = fixture.sessionId
        val unrelatedId = fixture.unrelatedSessionId!!
        val unrelatedOverlay = fixture.unrelatedOverlay!!

        // 1. The older report.json built before onReportFailed is genuinely INCOMPLETE and valid,
        // and carries the older detail (without the newer reportFailure).
        val olderReportSession = JSONObject(fixture.customStore.reportFile(sessionId).readText()).getJSONObject("session")
        assertEquals(SessionState.INCOMPLETE.name, olderReportSession.getString("state"))
        assertEquals(originalDetail, olderReportSession.optString("detail").takeIf { it.isNotEmpty() })
        assertEquals("", olderReportSession.optString("report_failure"))

        // Let the newer overlay retry persist its INCOMPLETE record first, while the older completion
        // stays queued (unsavedCompletions is already retired by onReportFailed).
        fixture.refuseOverlaySave.set(false)
        fixture.refuseTerminalSave.set(false)
        fixture.allowUnrelatedOverlayWrites?.invoke()
        scheduler.runAllPendingNow()
        shadowOf(Looper.getMainLooper()).idle()
        val persistedNewer = SessionFixture.await(5_000L) {
            scheduler.runAllPendingNow()
            fixture.customStore.load(sessionId)?.takeIf {
                it.state == SessionState.INCOMPLETE && it.reportFailure == "The report could not be built: $newerError" &&
                    it.detail == originalDetail && scheduler.pendingScheduledCount == 0
            }
        } ?: throw AssertionError("Newer INCOMPLETE overlay was not persisted before completion; disk=${fixture.customStore.load(sessionId)}")
        assertEquals("The report could not be built: $newerError", fixture.newerOverlay.reportFailure)
        assertEquals(fixture.newerOverlay, controller.session(sessionId))
        assertEquals(persistedNewer, controller.session(sessionId))
        assertTrue("Scheduler must be idle before stale completion", scheduler.pendingScheduledCount == 0)

        // 2. Deliver the stale completion now — after retry persisted INCOMPLETE and before any fresh
        // rebuild, export, or startup recovery — and drain main callbacks.
        runWorkerBlocking("p3-stale-incomplete-completion") {
            invokeCompleteSession(controller, sessionId)
        }.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()

        val afterCompletionDisk = fixture.customStore.load(sessionId)
        assertEquals("Newer reportFailure must survive stale completion on disk", persistedNewer.reportFailure, afterCompletionDisk?.reportFailure)
        assertEquals("Newer detail must survive stale completion on disk", originalDetail, afterCompletionDisk?.detail)
        assertEquals("Newer state must survive stale completion on disk", SessionState.INCOMPLETE, afterCompletionDisk?.state)
        assertEquals("Newer failure and detail must survive in memory", persistedNewer, controller.session(sessionId))
        assertTrue(
            "Stale INCOMPLETE completion must not post a notification: ${fixture.notifiedRecords}",
            fixture.notifiedRecords.none { it.sessionId == sessionId },
        )
        assertEquals("Unrelated overlay must stay unchanged in memory", unrelatedOverlay, controller.session(unrelatedId))
        assertEquals(SessionState.CANCELLED, fixture.customStore.load(unrelatedId)?.state)
        assertEquals("unrelated-cancel-detail", fixture.customStore.load(unrelatedId)?.detail)

        // A fresh controller must initially read the persisted newer failure (no rebuild or recovery yet).
        val freshRestart = newController(
            store = fixture.customStore,
            scheduler = ManualScheduledExecutor(),
            notifications = object : SessionNotifications(app) {
                override fun areNotificationsEnabled(): Boolean = true
                override fun showReport(record: SessionRecord, summary: SessionReportSummary) {
                    throw AssertionError("Fresh controller before recovery must not notify")
                }
            },
            reportLogSource = FakeLogSource(),
            videoOutcomeValidator = { _, _, _ -> VideoValidationResult.Valid },
        )
        assertEquals("Fresh controller must initially read the persisted newer failure", persistedNewer, freshRestart.session(sessionId))

        // 3. Only after checking the invariants above run the shared post-recovery checks.
        assertOverlaySurvivedCompletionAndRetry(
            controller,
            fixture,
            scheduler,
            otherOverlayCheck = {
                assertEquals(SessionState.CANCELLED, fixture.customStore.load(unrelatedId)?.state)
                assertEquals("unrelated-cancel-detail", fixture.customStore.load(unrelatedId)?.detail)
            },
        )
    }

    @Test
    fun `valid completion before newer pending detail overlay retry keeps distinct detail on disk`() {
        val scheduler = ManualScheduledExecutor()
        val terminalSaveReached = CountDownLatch(1)
        val refuseTerminal = AtomicBoolean(true)
        val sessionIdRef = AtomicReference<String?>(null)
        val refuseOverlay = AtomicBoolean(false)
        val notified = java.util.Collections.synchronizedList(ArrayList<SessionRecord>())

        val customStore = object : SessionStore(rootDir) {
            override fun save(record: SessionRecord) {
                val sid = sessionIdRef.get()
                if (sid != null && record.sessionId == sid) {
                    if (refuseTerminal.get() && record.state == SessionState.READY && record.reportFailure == null) {
                        terminalSaveReached.countDown()
                        throw IOException("Disk temporarily refuses terminal READY")
                    }
                    if (refuseOverlay.get() && record.state == SessionState.INCOMPLETE && record.detail == "newer-timeout-detail") {
                        throw IOException("Disk temporarily refuses newer timeout detail overlay")
                    }
                }
                super.save(record)
            }
        }
        val controller = newController(
            store = customStore,
            scheduler = scheduler,
            notifications = object : SessionNotifications(app) {
                override fun areNotificationsEnabled(): Boolean = true
                override fun showReport(record: SessionRecord, summary: SessionReportSummary) {
                    notified.add(record)
                }
            },
            reportLogSource = FakeLogSource(),
            videoOutcomeValidator = { _, _, _ -> VideoValidationResult.Valid },
        )
        val sessionId = startPendingConsent(controller, "p2-distinct-detail")
        sessionIdRef.set(sessionId)
        controller.takeForConsent(requestId = null, sessionId = sessionId)
        controller.onConsentGranted(sessionId)
        val bytes = ByteArray(128) { (it + 1).toByte() }
        controller.videoFile(sessionId).writeBytes(bytes)
        val now = System.currentTimeMillis()
        customStore.save(
            customStore.load(sessionId)!!.copy(
                state = SessionState.FINALIZING,
                stopReason = StopReason.USER,
                detail = null,
                requestedAtUtcMs = now - 40_000L,
                recordingStartedAtUtcMs = now - 35_000L,
                firstFrameUtcMs = now - 30_000L,
                firstFramePtsUs = 1_000_000L,
                lastFrameUtcMs = now - 21_000L,
                lastFramePtsUs = 10_000_000L,
                stopRequestedAtUtcMs = now - 21_000L,
                captureStoppedAtUtcMs = now - 20_000L,
                frameCount = 12,
                videoSizeBytes = bytes.size.toLong(),
                videoClosed = true,
                reportFailure = null,
            ),
        )
        invokeSettleReportOf(controller, sessionId)
        assertTrue("Completion must reach refused READY save", terminalSaveReached.await(8, TimeUnit.SECONDS))
        awaitSessionIoLockAfterSaveFailure(controller, sessionId, terminalSaveReached)
        assertEquals(SessionState.FINALIZING, customStore.load(sessionId)?.state)

        // Store a newer INCOMPLETE overlay carrying a distinct non-null detail and timeout reportFailure via
        // `saveOrOverlay` executed on a worker thread holding the session's own `sessionIoLock` (the exact lock
        // production overlay writers such as `expireStaleSessions` hold when calling `saveOrOverlay`).
        // Save refusal places it in `unsavedTerminalOverlays` and schedules a retry.
        val ioLock = sessionIoLockOf(controller, sessionId)
        val detailOverlay = customStore.load(sessionId)!!.copy(
            state = SessionState.INCOMPLETE,
            detail = "newer-timeout-detail",
            reportFailure = "The report was not completed in time.",
        )
        refuseOverlay.set(true)
        val saveTask = FutureTask<Unit>(Callable {
            synchronized(ioLock) {
                saveOrOverlay(controller, detailOverlay)
            }
            Unit
        })
        Thread(saveTask, "p2-newer-detail-overlay").start()
        saveTask.get(5, TimeUnit.SECONDS)
        assertEquals(detailOverlay, controller.session(sessionId))
        assertEquals(SessionState.FINALIZING, customStore.load(sessionId)?.state)

        val heldTasks = ArrayList<Runnable>()
        while (true) {
            val next = scheduler.pollOnePendingTask() ?: break
            heldTasks.add(next)
        }
        refuseTerminal.set(false)
        runWorkerBlocking("p2-detail-completion") { invokeCompleteSession(controller, sessionId) }.get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals("Distinct newer detail overlay must remain effective", detailOverlay, controller.session(sessionId))
        assertEquals(SessionState.FINALIZING, customStore.load(sessionId)?.state)

        refuseOverlay.set(false)
        heldTasks.forEach { it.run() }
        scheduler.runAllPendingNow()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(
            "Timed out waiting for newer detail overlay retry to persist and queue to drain",
            SessionFixture.await(5_000L) {
                scheduler.runAllPendingNow()
                customStore.load(sessionId)?.takeIf { it.detail == "newer-timeout-detail" && scheduler.pendingScheduledCount == 0 }
            },
        )
        assertEquals("newer-timeout-detail", customStore.load(sessionId)?.detail)
        assertEquals("The report was not completed in time.", customStore.load(sessionId)?.reportFailure)
        assertEquals(detailOverlay, controller.session(sessionId))
        assertTrue("Stale READY notification must not have been posted", notified.none { it.sessionId == sessionId })
        val restarted = newController(store = customStore, scheduler = ManualScheduledExecutor())
        assertEquals(detailOverlay, restarted.session(sessionId))
    }

    // --- Task 2: Startup recovery with mismatched INCOMPLETE report metadata ---

    private fun prepareClosedIncompleteWithOlderReport(
        requestId: String,
        olderDetail: String,
        olderStopReason: StopReason,
        persistedDetail: String,
        persistedStopReason: StopReason,
        persistedReportFailure: String = "The report could not be built: newer-failure",
    ): Triple<String, SessionRecord, SessionStore> {
        val buildScheduler = ManualScheduledExecutor()
        val builderController = newController(
            store = store,
            scheduler = buildScheduler,
            reportLogSource = FakeLogSource(),
            videoOutcomeValidator = { _, _, _ -> VideoValidationResult.Valid },
        )
        val sessionId = startPendingConsent(builderController, requestId)
        builderController.takeForConsent(requestId = null, sessionId = sessionId)
        builderController.onConsentGranted(sessionId)
        val bytes = ByteArray(128) { (it + 7).toByte() }
        builderController.videoFile(sessionId).writeBytes(bytes)
        val now = System.currentTimeMillis()
        val olderEnded = store.load(sessionId)!!.copy(
            state = SessionState.INCOMPLETE,
            stopReason = olderStopReason,
            detail = olderDetail,
            requestedAtUtcMs = now - 40_000L,
            recordingStartedAtUtcMs = now - 35_000L,
            firstFrameUtcMs = now - 30_000L,
            firstFramePtsUs = 1_000_000L,
            lastFrameUtcMs = now - 21_000L,
            lastFramePtsUs = 10_000_000L,
            stopRequestedAtUtcMs = now - 21_000L,
            captureStoppedAtUtcMs = now - 20_000L,
            frameCount = 12,
            videoSizeBytes = bytes.size.toLong(),
            videoClosed = true,
            reportFailure = null,
        )
        store.save(olderEnded)
        val reportBuilder = SessionReportBuilder(
            context = app,
            store = store,
            onBuilt = {},
            onFailed = { _, _ -> },
            logSource = FakeLogSource(),
            videoOutcomeValidator = { _, _, _ -> VideoValidationResult.Valid },
        )
        reportBuilder.build(olderEnded)
        assertTrue(
            "Precondition: older INCOMPLETE artifacts must be valid",
            reportBuilder.hasValidArtifacts(olderEnded, expectedState = SessionState.INCOMPLETE, knownVideoOutcome = VideoValidationResult.Valid),
        )
        val olderReportJson = JSONObject(store.reportFile(sessionId).readText()).getJSONObject("session")
        assertEquals(SessionState.INCOMPLETE.name, olderReportJson.getString("state"))
        assertEquals(olderDetail, olderReportJson.optString("detail"))
        assertEquals(olderStopReason.name, olderReportJson.optString("stop_reason"))
        assertEquals("", olderReportJson.optString("report_failure"))

        val persisted = olderEnded.copy(
            detail = persistedDetail,
            stopReason = persistedStopReason,
            reportFailure = persistedReportFailure,
        )
        store.save(persisted)
        assertEquals("Precondition: newer record must be persisted on disk", persisted, store.load(sessionId))
        return Triple(sessionId, persisted, store)
    }

    private fun runStartupRecoveryAndAssertReconciled(
        label: String,
        sessionId: String,
        persisted: SessionRecord,
        recoveryStore: SessionStore,
        expectedBuilds: Int = 1,
    ) {
        val restartScheduler = ManualScheduledExecutor()
        val notifications = java.util.Collections.synchronizedList(ArrayList<SessionRecord>())
        val buildCount = AtomicInteger(0)
        val delegateLogSource = FakeLogSource()
        val countingLogSource = object : SessionLogSource by delegateLogSource {
            override fun readEvents(clientPackage: String, fromUtcMs: Long, toUtcMs: Long): RowRead {
                buildCount.incrementAndGet()
                return delegateLogSource.readEvents(clientPackage, fromUtcMs, toUtcMs)
            }
        }
        val restarted = newController(
            store = recoveryStore,
            scheduler = restartScheduler,
            notifications = object : SessionNotifications(app) {
                override fun areNotificationsEnabled(): Boolean = true
                override fun showReport(record: SessionRecord, summary: SessionReportSummary) {
                    val onDisk = recoveryStore.load(sessionId)
                    assertNull(
                        "$label: notification must not fire before reportFailure is cleared on disk; disk=$onDisk",
                        onDisk?.reportFailure,
                    )
                    notifications.add(record)
                }
            },
            reportLogSource = countingLogSource,
            videoOutcomeValidator = { _, _, _ -> VideoValidationResult.Valid },
        )
        assertEquals("$label: fresh controller must initially see persisted failure", persisted, restarted.session(sessionId))
        assertEquals("$label: no notification before recovery", 0, notifications.size)

        val storeReaderField = SessionController::class.java.getDeclaredField("storeReader").apply { isAccessible = true }
        val storeReader = storeReaderField.get(restarted) as java.util.concurrent.ExecutorService
        restarted.recoverInterruptedSessions()
        storeReader.submit { }.get(5, TimeUnit.SECONDS)
        restartScheduler.runAllPendingNow()
        shadowOf(Looper.getMainLooper()).idle()

        val reportBuilderField = SessionController::class.java.getDeclaredField("reportBuilder").apply { isAccessible = true }
        val reportBuilder = reportBuilderField.get(restarted) as SessionReportBuilder
        val builderExecField = SessionReportBuilder::class.java.getDeclaredField("executor").apply { isAccessible = true }
        val builderExec = builderExecField.get(reportBuilder) as java.util.concurrent.ScheduledExecutorService

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        var lastSeen: SessionRecord? = null
        while (System.nanoTime() < deadline) {
            builderExec.submit { }.get(2, TimeUnit.SECONDS)
            restartScheduler.runAllPendingNow()
            shadowOf(Looper.getMainLooper()).idle()
            lastSeen = recoveryStore.load(sessionId)
            if (lastSeen?.let { it.reportFailure == null && it.state == SessionState.INCOMPLETE } == true) break
            Thread.sleep(20L)
        }
        val expectedEnded = persisted.asEnded()
        val reportSessionAfter = JSONObject(recoveryStore.reportFile(sessionId).readText()).getJSONObject("session")
        assertEquals(
            "$label: startup recovery must reconcile reportFailure; disk=$lastSeen effective=${restarted.session(sessionId)} reportDetail=${reportSessionAfter.optString("detail")} reportStopReason=${reportSessionAfter.optString("stop_reason")} builds=${buildCount.get()}",
            expectedEnded,
            lastSeen,
        )
        assertEquals("$label: effective state must match reconciled disk record", expectedEnded, restarted.session(sessionId))
        assertEquals(sessionId, reportSessionAfter.getString("session_id"))
        assertEquals(SessionState.INCOMPLETE.name, reportSessionAfter.getString("state"))
        assertEquals("$label: report.json must preserve newer detail", expectedEnded.detail, reportSessionAfter.optString("detail").takeIf { it.isNotEmpty() })
        assertEquals("$label: report.json must preserve newer stopReason", expectedEnded.stopReason?.name, reportSessionAfter.optString("stop_reason").takeIf { it.isNotEmpty() })
        assertEquals("$label: report.json must have empty report_failure", "", reportSessionAfter.optString("report_failure"))
        assertEquals("$label: exactly one notification expected", 1, notifications.size)
        assertEquals(expectedEnded, notifications.single())
        assertEquals("$label: no pending scheduled tasks after reconciliation", 0, restartScheduler.pendingScheduledCount)
        assertEquals("$label: mismatched report build count mismatch", expectedBuilds, buildCount.get())
    }

    @Test
    fun `startup recovery rebuilds older INCOMPLETE report with mismatched detail`() {
        val (sessionId, persisted, recoveryStore) = prepareClosedIncompleteWithOlderReport(
            requestId = "task2-mismatch-detail",
            olderDetail = "older-ending-detail",
            olderStopReason = StopReason.USER,
            persistedDetail = "newer-ending-detail",
            persistedStopReason = StopReason.USER,
        )
        runStartupRecoveryAndAssertReconciled("mismatch-detail", sessionId, persisted, recoveryStore)
    }

    @Test
    fun `startup recovery rebuilds older INCOMPLETE report with mismatched stopReason`() {
        val (sessionId, persisted, recoveryStore) = prepareClosedIncompleteWithOlderReport(
            requestId = "task2-mismatch-stop-reason",
            olderDetail = "shared-ending-detail",
            olderStopReason = StopReason.USER,
            persistedDetail = "shared-ending-detail",
            persistedStopReason = StopReason.ERROR,
        )
        runStartupRecoveryAndAssertReconciled("mismatch-stop-reason", sessionId, persisted, recoveryStore)
    }

    @Test
    fun `startup recovery keeps matching INCOMPLETE report without rebuilding`() {
        val (sessionId, persisted, recoveryStore) = prepareClosedIncompleteWithOlderReport(
            requestId = "task2-matching-control",
            olderDetail = "shared-ending-detail",
            olderStopReason = StopReason.USER,
            persistedDetail = "shared-ending-detail",
            persistedStopReason = StopReason.USER,
        )
        runStartupRecoveryAndAssertReconciled(
            label = "matching-control",
            sessionId = sessionId,
            persisted = persisted,
            recoveryStore = recoveryStore,
            expectedBuilds = 0,
        )
    }

    private data class CapturedNotification(
        val record: SessionRecord,
        val diskRecord: SessionRecord?,
        val reportSession: JSONObject?,
    )

    private fun assertInterruptedRecoveryAfterFinalizingWrite(
        label: String,
        requestId: String,
        olderDetail: String,
        olderStopReason: StopReason,
        persistedDetail: String,
        persistedStopReason: StopReason,
        expectedBuilds: Int,
    ) {
        val (sessionId, persisted, recoveryStore) = prepareClosedIncompleteWithOlderReport(
            requestId = requestId,
            olderDetail = olderDetail,
            olderStopReason = olderStopReason,
            persistedDetail = persistedDetail,
            persistedStopReason = persistedStopReason,
        )
        // Seed the exact durable snapshot written by the first recovery pass before report rebuild completes.
        val finalizing = persisted.copy(state = SessionState.FINALIZING)
        recoveryStore.save(finalizing)
        assertEquals("$label: precondition FINALIZING record on disk", finalizing, recoveryStore.load(sessionId))
        assertEquals("$label: precondition expected terminal state is INCOMPLETE", SessionState.INCOMPLETE, finalizing.asEnded().state)
        assertNotNull("$label: precondition reportFailure retained", finalizing.reportFailure)

        val preconditionBuilder = SessionReportBuilder(
            context = app,
            store = recoveryStore,
            onBuilt = {},
            onFailed = { _, _ -> },
            logSource = FakeLogSource(),
            videoOutcomeValidator = { _, _, _ -> VideoValidationResult.Valid },
        )
        assertTrue(
            "$label: precondition older INCOMPLETE artifacts must still pass structural validation",
            preconditionBuilder.hasValidArtifacts(
                finalizing,
                expectedState = SessionState.INCOMPLETE,
                knownVideoOutcome = VideoValidationResult.Valid,
            ),
        )
        val initialReportSession = JSONObject(recoveryStore.reportFile(sessionId).readText()).getJSONObject("session")
        val metadataMatches = initialReportSession.optString("detail") == finalizing.detail &&
            initialReportSession.optString("stop_reason") == finalizing.stopReason?.name
        assertEquals(
            "$label: precondition report metadata match state unexpected; report=$initialReportSession record=$finalizing",
            expectedBuilds == 0,
            metadataMatches,
        )

        val restartScheduler = ManualScheduledExecutor()
        val notifications = java.util.Collections.synchronizedList(ArrayList<CapturedNotification>())
        val buildCount = AtomicInteger(0)
        val workerError = AtomicReference<Throwable?>(null)
        val delegateLogSource = FakeLogSource()
        val countingLogSource = object : SessionLogSource by delegateLogSource {
            override fun readEvents(clientPackage: String, fromUtcMs: Long, toUtcMs: Long): RowRead = try {
                buildCount.incrementAndGet()
                delegateLogSource.readEvents(clientPackage, fromUtcMs, toUtcMs)
            } catch (t: Throwable) {
                workerError.compareAndSet(null, t)
                throw t
            }
        }
        val restarted = newController(
            store = recoveryStore,
            scheduler = restartScheduler,
            notifications = object : SessionNotifications(app) {
                override fun areNotificationsEnabled(): Boolean = true
                override fun showReport(record: SessionRecord, summary: SessionReportSummary) {
                    try {
                        val onDisk = recoveryStore.load(sessionId)
                        val reportSession = recoveryStore.reportFile(sessionId)
                            .takeIf { it.isFile }
                            ?.readText()
                            ?.let { JSONObject(it).optJSONObject("session") }
                        notifications.add(CapturedNotification(record, onDisk, reportSession))
                    } catch (t: Throwable) {
                        workerError.compareAndSet(null, t)
                    }
                }
            },
            reportLogSource = countingLogSource,
            videoOutcomeValidator = { _, _, _ -> VideoValidationResult.Valid },
        )
        assertEquals("$label: fresh controller must initially see persisted FINALIZING record", finalizing, restarted.session(sessionId))
        assertEquals("$label: no notification before recovery", 0, notifications.size)

        val storeReaderField = SessionController::class.java.getDeclaredField("storeReader").apply { isAccessible = true }
        val storeReader = storeReaderField.get(restarted) as java.util.concurrent.ExecutorService
        val reportBuilderField = SessionController::class.java.getDeclaredField("reportBuilder").apply { isAccessible = true }
        val reportBuilder = reportBuilderField.get(restarted) as SessionReportBuilder
        val builderExecField = SessionReportBuilder::class.java.getDeclaredField("executor").apply { isAccessible = true }
        val builderExec = builderExecField.get(reportBuilder) as java.util.concurrent.ScheduledExecutorService

        restarted.recoverInterruptedSessions()
        storeReader.submit { }.get(5, TimeUnit.SECONDS)
        restartScheduler.runAllPendingNow()
        shadowOf(Looper.getMainLooper()).idle()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        var lastSeen: SessionRecord? = null
        while (System.nanoTime() < deadline) {
            builderExec.submit { }.get(2, TimeUnit.SECONDS)
            restartScheduler.runAllPendingNow()
            shadowOf(Looper.getMainLooper()).idle()
            lastSeen = recoveryStore.load(sessionId)
            if (lastSeen?.let { it.reportFailure == null && it.state == SessionState.INCOMPLETE } == true) break
            Thread.sleep(20L)
        }
        storeReader.submit { }.get(5, TimeUnit.SECONDS)
        builderExec.submit { }.get(2, TimeUnit.SECONDS)
        restartScheduler.runAllPendingNow()
        shadowOf(Looper.getMainLooper()).idle()

        workerError.get()?.let { throw AssertionError("$label: background worker failed", it) }

        val expectedEnded = finalizing.asEnded()
        val reportSessionAfter = JSONObject(recoveryStore.reportFile(sessionId).readText()).getJSONObject("session")
        assertEquals(
            "$label: durable record mismatch; disk=$lastSeen effective=${restarted.session(sessionId)} reportDetail=${reportSessionAfter.optString("detail")} reportStopReason=${reportSessionAfter.optString("stop_reason")} builds=${buildCount.get()}",
            expectedEnded,
            lastSeen,
        )
        assertEquals("$label: effective record must match durable record", expectedEnded, restarted.session(sessionId))
        assertEquals("$label: report session_id mismatch", sessionId, reportSessionAfter.getString("session_id"))
        assertEquals("$label: report state mismatch", SessionState.INCOMPLETE.name, reportSessionAfter.getString("state"))
        assertEquals(
            "$label: report.json must contain newer detail; builds=${buildCount.get()}",
            expectedEnded.detail,
            reportSessionAfter.optString("detail").takeIf { it.isNotEmpty() },
        )
        assertEquals(
            "$label: report.json must contain newer stopReason; builds=${buildCount.get()}",
            expectedEnded.stopReason?.name,
            reportSessionAfter.optString("stop_reason").takeIf { it.isNotEmpty() },
        )
        assertEquals("$label: report.json must have empty report_failure", "", reportSessionAfter.optString("report_failure"))
        assertEquals("$label: build count mismatch", expectedBuilds, buildCount.get())
        assertEquals("$label: exactly one notification expected", 1, notifications.size)
        val notified = notifications.single()
        assertEquals("$label: notified record mismatch", expectedEnded, notified.record)
        assertNotNull("$label: durable record at notification time must be non-null", notified.diskRecord)
        assertEquals("$label: durable record at notification time must match expected ending", expectedEnded, notified.diskRecord)
        val reportAtNotify = notified.reportSession
        assertNotNull("$label: report.json session at notification time must be non-null", reportAtNotify)
        assertEquals("$label: report.json session_id at notification time mismatch", sessionId, reportAtNotify!!.getString("session_id"))
        assertEquals("$label: report.json state at notification time mismatch", SessionState.INCOMPLETE.name, reportAtNotify.getString("state"))
        assertEquals(
            "$label: report.json detail at notification time must match expected ending",
            expectedEnded.detail,
            reportAtNotify.optString("detail").takeIf { it.isNotEmpty() },
        )
        assertEquals(
            "$label: report.json stop_reason at notification time must match expected ending",
            expectedEnded.stopReason?.name,
            reportAtNotify.optString("stop_reason").takeIf { it.isNotEmpty() },
        )
        assertEquals("$label: report.json report_failure at notification time must be empty", "", reportAtNotify.optString("report_failure"))
        assertEquals("$label: no pending scheduled tasks after reconciliation", 0, restartScheduler.pendingScheduledCount)
    }

    @Test
    fun `interrupted recovery after FINALIZING write validates INCOMPLETE report metadata`() {
        assertInterruptedRecoveryAfterFinalizingWrite(
            label = "interrupted-mismatch-detail",
            requestId = "interrupted-mismatch-detail",
            olderDetail = "older-ending-detail",
            olderStopReason = StopReason.USER,
            persistedDetail = "newer-ending-detail",
            persistedStopReason = StopReason.USER,
            expectedBuilds = 1,
        )
        assertInterruptedRecoveryAfterFinalizingWrite(
            label = "interrupted-mismatch-stop-reason",
            requestId = "interrupted-mismatch-stop-reason",
            olderDetail = "shared-ending-detail",
            olderStopReason = StopReason.USER,
            persistedDetail = "shared-ending-detail",
            persistedStopReason = StopReason.ERROR,
            expectedBuilds = 1,
        )
        assertInterruptedRecoveryAfterFinalizingWrite(
            label = "interrupted-matching-control",
            requestId = "interrupted-matching-control",
            olderDetail = "shared-ending-detail",
            olderStopReason = StopReason.USER,
            persistedDetail = "shared-ending-detail",
            persistedStopReason = StopReason.USER,
            expectedBuilds = 0,
        )
    }

    private fun awaitBlockedOnDeleteLock(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (thread.state == Thread.State.BLOCKED) return
            Thread.sleep(2L)
        }
        throw AssertionError("Delete thread never blocked on sessionIoLock; state=${thread.state}")
    }

    private fun awaitBlockedOnLock(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (thread.state == Thread.State.BLOCKED) {
                val onRetry = thread.stackTrace.any { frame ->
                    frame.className == SessionController::class.java.name &&
                        (frame.methodName == "retryUnsavedBody" || frame.methodName == "closeVideo")
                }
                if (onRetry) return
            }
            Thread.sleep(5L)
        }
        throw AssertionError("Retry thread never blocked on sessionIoLock; state=${thread.state}")
    }

    private class ManualScheduledExecutor : AbstractExecutorService(), ScheduledExecutorService {
        private val lockObj = Any()
        private val tasks = ArrayDeque<Runnable>()

        val pendingScheduledCount: Int
            get() = synchronized(lockObj) { tasks.size }

        override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            synchronized(lockObj) { tasks.addLast(command) }
            return NoopScheduledFuture<Any?>()
        }

        override fun <V> schedule(callable: java.util.concurrent.Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> {
            schedule(Runnable { callable.call() }, delay, unit)
            return NoopScheduledFuture<V>()
        }

        override fun scheduleAtFixedRate(command: Runnable, initialDelay: Long, period: Long, unit: TimeUnit): ScheduledFuture<*> =
            schedule(command, initialDelay, unit)

        override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
            schedule(command, initialDelay, unit)

        override fun execute(command: Runnable) {
            command.run()
        }

        fun pollOnePendingTask(): Runnable? =
            synchronized(lockObj) { if (tasks.isEmpty()) null else tasks.removeFirst() }

        fun runOnePendingTask(): Boolean {
            val next = pollOnePendingTask() ?: return false
            next.run()
            return true
        }

        fun runAllPendingNow() {
            var guard = 0
            while (guard++ < 200 && runOnePendingTask()) {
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
}
