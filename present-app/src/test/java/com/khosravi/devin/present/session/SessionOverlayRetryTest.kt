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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

        val retryDone = CountDownLatch(1)
        val retryThread = Thread {
            try {
                scheduler.runOnePendingTask()
            } finally {
                retryDone.countDown()
            }
        }
        try {
            synchronized(ioLock) {
                retryThread.start()
                awaitBlockedOnLock(retryThread)
                // Reentrant for this thread: completes the whole delete while the retry waits outside the lock.
                assertTrue(controller.delete(sessionId))
            }
            assertTrue("Retry did not finish", retryDone.await(5, TimeUnit.SECONDS))
            retryThread.join(5_000L)
        } finally {
            if (retryThread.isAlive) retryThread.join(5_000L)
        }

        assertFalse("Retry recreated the deleted session folder", store.sessionDir(sessionId).exists())
        assertNull("Retry recreated session.json of a deleted session", store.load(sessionId))

        // Restart against the same directory: startup recovery must find nothing to recover or notify.
        val restarted = newController(store = refusingStore, scheduler = scheduler, notifications = notifications)
        restarted.recoverInterruptedSessions()
        Thread.sleep(200L)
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

        val retryDone = CountDownLatch(1)
        val retryThread = Thread {
            try {
                scheduler.runOnePendingTask()
            } finally {
                retryDone.countDown()
            }
        }
        try {
            synchronized(ioLock) {
                retryThread.start()
                awaitBlockedOnLock(retryThread)
                // A newer terminal overlay replaces the older one while the retry waits on sessionIoLock.
                val newer = olderOverlay.copy(detail = "newer-overlay", stopReason = StopReason.USER)
                saveOrOverlay(controller, newer)
                refuseCancelled.set(false)
            }
            assertTrue("Retry did not finish", retryDone.await(5, TimeUnit.SECONDS))
            retryThread.join(5_000L)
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
                    releaseValidation.await(4, TimeUnit.SECONDS)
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
                if (current?.state == SessionState.FINALIZING) {
                    store.save(current.copy(state = SessionState.INCOMPLETE))
                }
                assertTrue(controller.delete(sessionId))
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
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            scheduler.runAllPendingNow()
            shadowOf(Looper.getMainLooper()).idle()
            if (store.load(sessionId)?.state == SessionState.READY && store.reportFile(sessionId).isFile) break
            Thread.sleep(10L)
        }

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
                release.await(5, TimeUnit.SECONDS)
                return delegate.readEvents(clientPackage, fromUtcMs, toUtcMs)
            }

            override fun readAttempts(
                clientPackage: String,
                writtenSinceUtcMs: Long,
                alsoRowIds: List<Long>,
                pendingOnly: Boolean,
            ): RowRead {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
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
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                scheduler.runAllPendingNow()
                shadowOf(Looper.getMainLooper()).idle()
                if (store.load(sessionId)?.state == SessionState.INCOMPLETE && store.reportFile(sessionId).isFile) break
                Thread.sleep(10L)
            }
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
