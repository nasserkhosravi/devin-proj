package com.khosravi.devin.present.session

import android.app.Application
import android.os.Looper
import android.os.SystemClock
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.ArrayDeque
import java.util.Collections
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Delayed
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * APP-06: once a terminal timeout takes ownership of a session whose close could not be saved,
 * the superseded close is retired and never replays, overwrites the timeout, posts a late READY
 * notification or keeps a retry queued after settlement.
 */
@RunWith(RobolectricTestRunner::class)
class SessionTimeoutCloseTest {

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
        ShadowSystemClock.reset()
    }

    @After
    fun tearDown() {
        ShadowSystemClock.reset()
        DevinDbFixture.resetSingleton()
        SessionFixture.forgetSharedController()
    }

    private val validatorCalls = AtomicInteger(0)
    private val reportNotifications = Collections.synchronizedList(ArrayList<String>())

    private fun newController(
        store: SessionStore = this.store,
        scheduler: ScheduledExecutorService,
    ): SessionController {
        val notifications = object : SessionNotifications(app) {
            override fun areNotificationsEnabled(): Boolean = true
            override fun showReport(record: SessionRecord, summary: SessionReportSummary) {
                reportNotifications.add(record.sessionId)
            }
        }
        return SessionController(
            app,
            callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
            videoValidator = { _, _, _ -> validatorCalls.incrementAndGet(); true },
            reportDelayMs = 0L,
            reportLogSource = FakeLogSource(),
            unsavedRetryMs = 1_000L,
            store = store,
            registeredClients = { setOf(CLIENT) },
            fileExecutorOverride = scheduler,
            notificationSink = notifications,
        )
    }

    private fun startRecordingSession(controller: SessionController, requestId: String): Pair<String, SessionRecorder> {
        val started = controller.startFromRequest(SessionRequestFixture.request(requestId = requestId), CLIENT_UID)
        assertEquals(SessionContract.STATUS_OK, started.getString(KEY_STATUS))
        val sessionId = started.getString(KEY_SESSION_ID)!!
        controller.takeForConsent(requestId = null, sessionId = sessionId)
        controller.onConsentGranted(sessionId)
        val recorder = object : SessionRecorder {
            override val sessionId: String = sessionId
            override fun requestStop() = Unit
        }
        controller.onRecorderAttached(recorder)
        assertEquals(SessionState.RECORDING, store.load(sessionId)?.state)
        return sessionId to recorder
    }

    /** Produces a session in RECORDING on disk with a queued UnsavedClose and a detached recorder. */
    private fun failedCloseSession(
        controller: SessionController,
        refusingStore: RefusingStore,
        requestId: String,
    ): String {
        val (sessionId, recorder) = startRecordingSession(controller, requestId)
        controller.videoFile(sessionId).writeBytes(ByteArray(64) { (it % 7 + 1).toByte() })
        refusingStore.refuseAllSaves = true
        controller.requestStop(sessionId, StopReason.USER)
        controller.onRecorderDetached(recorder)
        controller.onRecordingFinished(sessionId, recordingResult(), failure = null)
        val onDisk = store.load(sessionId)?.state
        assertTrue("Disk still holds an active state while close save fails, was $onDisk", onDisk?.isActive == true)
        assertTrue("Failed close is queued", unsavedClosesOf(controller).containsKey(sessionId))
        return sessionId
    }

    private fun pendingCloseReasonIfNeverStopped(): StopReason = StopReason.ERROR

    private fun recordingResult(): RecordingResult {
        val now = System.currentTimeMillis()
        return RecordingResult(120, 1_000_000L, 5_000_000L, now - 10_000L, now - 1_000L, now, System.nanoTime())
    }

    @Suppress("UNCHECKED_CAST")
    private fun unsavedClosesOf(controller: SessionController): Map<String, Any> {
        val field = SessionController::class.java.getDeclaredField("unsavedCloses").apply { isAccessible = true }
        return field.get(controller) as Map<String, Any>
    }

    @Suppress("UNCHECKED_CAST")
    private fun unsavedClosesMapOf(controller: SessionController): MutableMap<String, Any> {
        val field = SessionController::class.java.getDeclaredField("unsavedCloses").apply { isAccessible = true }
        return field.get(controller) as MutableMap<String, Any>
    }

    private fun clearUnsavedStops(controller: SessionController) {
        val field = SessionController::class.java.getDeclaredField("unsavedStops").apply { isAccessible = true }
        (field.get(controller) as MutableMap<*, *>).clear()
    }

    private fun newUnsavedCloseLike(sample: Any, ageOffsetMs: Long): Any {
        val cls = Class.forName("com.khosravi.devin.present.session.SessionController${'$'}UnsavedClose")
        val ctor = cls.declaredConstructors.first().apply { isAccessible = true }
        val params = ctor.parameterTypes
        val paramNames = listOf("result", "failure", "reasonIfNeverStopped", "readability", "closedAtUtcMs", "closedAtElapsedMs")
        val args = paramNames.map { name ->
            val field = cls.getDeclaredField(name).apply { isAccessible = true }
            val value = field.get(sample)
            if (params[paramNames.indexOf(name)] == Long::class.javaPrimitiveType) (value as Long) + ageOffsetMs else value
        }.toTypedArray()
        return ctor.newInstance(*args)
    }

    private fun sessionIoLockOf(controller: SessionController, sessionId: String): Any {
        val mapField = SessionController::class.java.getDeclaredField("sessionIoLocks").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val locks = mapField.get(controller) as java.util.concurrent.ConcurrentHashMap<String, Any>
        return locks.computeIfAbsent(sessionId) { Any() }
    }

    private fun advancePastTimeout() {
        // Advance virtual clocks past FINALIZING_TIMEOUT_MS and invoke the scheduled stale-check callback
        // deterministically without running unrelated main-looper callbacks.
        ShadowSystemClock.advanceBy(Duration.ofSeconds(61))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(61))
        val runnableField = SessionController::class.java.getDeclaredField("staleCheckRunnable").apply { isAccessible = true }
        (runnableField.get(controllerInstanceForStaleCheck) as Runnable).run()
    }

    private lateinit var controllerInstanceForStaleCheck: SessionController

    @Test
    fun `immediate timeout-save retires superseded close and leaves zero retries and no READY notification`() {
        val scheduler = ManualScheduledExecutor()
        val refusing = RefusingStore(rootDir)
        val controller = newController(store = refusing, scheduler = scheduler)
        controllerInstanceForStaleCheck = controller
        val sessionId = failedCloseSession(controller, refusing, "app06-immediate")
        val callsAtClose = validatorCalls.get()

        // Storage recovers before timeout: nothing retried yet, then timeout fires and saves INCOMPLETE immediately.
        // Isolate the UnsavedClose timeout path from the independent UnsavedStop timeout path.
        refusing.refuseAllSaves = false
        clearUnsavedStops(controller)
        advancePastTimeout()
        // Trigger expiration explicitly on this thread too (runs expireStaleSessions).
        controller.stateOfRequest(SessionRequestFixture.reference(), CLIENT_UID)
        shadowOf(Looper.getMainLooper()).idle()

        val persisted = store.load(sessionId)
        assertEquals(SessionState.INCOMPLETE, persisted?.state)
        assertEquals("The report was not completed in time.", persisted?.reportFailure)
        assertEquals("The timeout terminal record must keep the reason of its retired close", pendingCloseReasonIfNeverStopped(), persisted?.stopReason)
        assertEquals("Disk must still hold FINALIZING-era videoClosed=false so timeout terminal state is what persists", false, persisted?.videoClosed)

        scheduler.runAllPendingNow()
        assertEquals("No retry may remain after immediate timeout save", 0, scheduler.pendingScheduledCount)
        assertEquals("No report notification for a timed-out close", 0, reportNotifications.size)

        // Restart recovery and further intervals: never READY, never re-closes.
        val restarted = newController(store = store, scheduler = scheduler)
        restarted.recoverInterruptedSessions()
        repeat(5) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(30))
            scheduler.runAllPendingNow()
            shadowOf(Looper.getMainLooper()).idle()
        }
        Thread.sleep(150L)
        assertEquals(SessionState.INCOMPLETE, store.load(sessionId)?.state)
        assertEquals("The report was not completed in time.", store.load(sessionId)?.reportFailure)
        assertEquals(0, reportNotifications.size)
        assertEquals("Timeout settlement must not run another video close", callsAtClose, validatorCalls.get())
    }

    @Test
    fun `repeated INCOMPLETE write failures after timeout keep overlay and never replay close until recovery`() {
        val scheduler = ManualScheduledExecutor()
        val refusing = RefusingStore(rootDir)
        val controller = newController(store = refusing, scheduler = scheduler)
        controllerInstanceForStaleCheck = controller
        val sessionId = failedCloseSession(controller, refusing, "app06-recover")
        val callsAtClose = validatorCalls.get()

        // Storage keeps refusing terminal writes when timeout tries to persist INCOMPLETE.
        refusing.refuseIncomplete = true
        refusing.refuseAllSaves = false
        clearUnsavedStops(controller)
        advancePastTimeout()
        controller.stateOfRequest(SessionRequestFixture.reference(), CLIENT_UID)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(SessionState.INCOMPLETE, controller.session(sessionId)?.state)
        assertEquals("The report was not completed in time.", controller.session(sessionId)?.reportFailure)
        assertEquals("Close must be retired by timeout", false, unsavedClosesOf(controller).containsKey(sessionId))

        // Advance through multiple retry intervals while writes keep failing.
        repeat(6) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
            scheduler.runAllPendingNow()
            assertTrue("At most one scheduled retry while work remains", scheduler.pendingScheduledCount <= 1)
            assertEquals(SessionState.INCOMPLETE, controller.session(sessionId)?.state)
            assertEquals("The report was not completed in time.", controller.session(sessionId)?.reportFailure)
        }
        assertEquals("Superseded close never ran again during retries", callsAtClose, validatorCalls.get())

        // Storage recovers: the INCOMPLETE overlay becomes durable and retries settle to zero.
        refusing.refuseIncomplete = false
        refusing.refuseAllSaves = false
        scheduler.runAllPendingNow()
        assertEquals(0, scheduler.pendingScheduledCount)

        val durable = store.load(sessionId)
        assertNotNull(durable)
        assertEquals(SessionState.INCOMPLETE, durable!!.state)
        assertEquals("The report was not completed in time.", durable.reportFailure)

        val restarted = newController(store = store, scheduler = scheduler)
        assertEquals(SessionState.INCOMPLETE, restarted.session(sessionId)?.state)
        assertEquals("The report was not completed in time.", restarted.session(sessionId)?.reportFailure)
        assertEquals(0, reportNotifications.size)
        assertEquals(callsAtClose, validatorCalls.get())
    }

    @Test
    fun `timeout while a close retry is snapshot-blocked still wins and an independent session completes`() {
        val scheduler = ManualScheduledExecutor()
        val refusing = RefusingStore(rootDir)
        val controller = newController(store = refusing, scheduler = scheduler)
        controllerInstanceForStaleCheck = controller
        val firstId = failedCloseSession(controller, refusing, "app06-race-first")
        // The second session is an independent session with its own failed close that has NOT timed out.
        val firstCloseEntry = unsavedClosesMapOf(controller)[firstId]!!
        val secondClose = newUnsavedCloseLike(firstCloseEntry, ageOffsetMs = 10 * 60_000L)

        val secondId = "second-session"
        val secondRec = store.load(firstId)!!.copy(
            sessionId = secondId,
            requestId = "app06-race-second",
            state = SessionState.RECORDING,
            videoClosed = false,
            frameCount = 10,
            videoSizeBytes = 64,
        )
        store.save(secondRec)
        controller.videoFile(secondId).writeBytes(ByteArray(64) { 2 })
        unsavedClosesMapOf(controller)[secondId] = secondClose
        refusing.refuseSessionIds.add(secondId)

        // secondId's close timestamp is 10 minutes newer so it is not timed out when firstId expires.
        val ioLock = sessionIoLockOf(controller, firstId)
        val retryStarted = CountDownLatch(1)
        val retryDone = CountDownLatch(1)
        val retryThread = Thread {
            retryStarted.countDown()
            try {
                scheduler.runOnePendingTask()
            } finally {
                retryDone.countDown()
            }
        }

        try {
            // Put one pending retry task on the queue for our manual execution.
            synchronized(ioLock) {
                retryThread.start()
                assertTrue(retryStarted.await(2, TimeUnit.SECONDS))
                awaitBlockedOnRetry(retryThread)
                // Timeout ownership taken on this thread (reentrant sessionIoLock) while retry waits.
                refusing.refuseAllSaves = false
                advancePastTimeout()
                controller.stateOfRequest(SessionRequestFixture.reference(), CLIENT_UID)
            }
            assertTrue("Retry thread finished", retryDone.await(5, TimeUnit.SECONDS))
            retryThread.join(5_000L)
        } finally {
            if (retryThread.isAlive) retryThread.join(5_000L)
        }

        assertEquals("Closed retry must not overwrite timeout INCOMPLETE with close result", SessionState.INCOMPLETE, store.load(firstId)?.state)
        assertEquals("The report was not completed in time.", store.load(firstId)?.reportFailure)
        assertEquals("Retry must not have run closeVideo on the timed-out session (would set videoClosed=true)", false, store.load(firstId)?.videoClosed)
        assertEquals("Closed retry must also not settle the retired close after unblocking", 0, reportNotifications.count { it == firstId })

        // The independent second session must not be lost or force-cancelled by the first one's retirement.
        assertTrue("Independent second session must stay queued until its own close can be saved", unsavedClosesOf(controller).containsKey(secondId))
        refusing.refuseSessionIds.remove(secondId)
        clearUnsavedStops(controller)
        scheduler.runAllPendingNow()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(store.load(secondId))
        assertTrue("Second session must be able to finish through its own close (FINALIZING/INCOMPLETE), got ${store.load(secondId)!!.state}", store.load(secondId)!!.state != SessionState.RECORDING)
        assertEquals(0, reportNotifications.count { it == firstId })
        assertEquals("Retired close of firstId must not remain queued after settlement", false, unsavedClosesOf(controller).containsKey(firstId))
    }

    // --- Focused fix 5: Ignore obsolete close timeouts when pendingClose was replaced or completed ---

    @Suppress("UNCHECKED_CAST")
    private fun unsavedStopsMapOf(controller: SessionController): MutableMap<String, Any> {
        val field = SessionController::class.java.getDeclaredField("unsavedStops").apply { isAccessible = true }
        return field.get(controller) as MutableMap<String, Any>
    }

    @Suppress("UNCHECKED_CAST")
    private fun finalizingSinceMapOf(controller: SessionController): MutableMap<String, Long> {
        val field = SessionController::class.java.getDeclaredField("finalizingSinceElapsedMs").apply { isAccessible = true }
        return field.get(controller) as MutableMap<String, Long>
    }

    private fun invokeExpireStaleSessions(controller: SessionController) {
        val method = SessionController::class.java.getDeclaredMethod("expireStaleSessions").apply { isAccessible = true }
        method.invoke(controller)
    }

    @Test
    fun `stale close timeout that loses ownership after replacement preserves newer close, stop, timer and RECORDING state`() {
        val scheduler = ManualScheduledExecutor()
        val refusing = RefusingStore(rootDir)
        val controller = newController(store = refusing, scheduler = scheduler)
        controllerInstanceForStaleCheck = controller
        val sessionId = failedCloseSession(controller, refusing, "fix5-replaced-close")
        val closeA = unsavedClosesMapOf(controller)[sessionId]!!
        val closeB = newUnsavedCloseLike(closeA, ageOffsetMs = 10 * 60_000L)
        val stopB = unsavedStopsMapOf(controller)[sessionId]!!
        val timerB = SystemClock.elapsedRealtime() + 10_000L
        finalizingSinceMapOf(controller)[sessionId] = timerB

        // Advance past closeA's timeout while refusing saves is lifted.
        refusing.refuseAllSaves = false
        ShadowSystemClock.advanceBy(Duration.ofSeconds(61))

        val ioLock = sessionIoLockOf(controller, sessionId)
        val timeoutStarted = CountDownLatch(1)
        val timeoutDone = CountDownLatch(1)
        val timeoutThread = Thread({
            timeoutStarted.countDown()
            try {
                invokeExpireStaleSessions(controller)
            } finally {
                timeoutDone.countDown()
            }
        }, "fix5-timeout-replaced")

        try {
            synchronized(ioLock) {
                timeoutThread.start()
                assertTrue(timeoutStarted.await(2, TimeUnit.SECONDS))
                awaitBlockedOnExpireStale(timeoutThread)
                // While timeoutThread already snapshotted closeA and waits on sessionIoLock,
                // replace closeA with closeB.
                unsavedClosesMapOf(controller)[sessionId] = closeB
                unsavedStopsMapOf(controller)[sessionId] = stopB
                finalizingSinceMapOf(controller)[sessionId] = timerB
            }
            assertTrue("Timeout thread did not finish", timeoutDone.await(5, TimeUnit.SECONDS))
            timeoutThread.join(5_000L)
        } finally {
            if (timeoutThread.isAlive) timeoutThread.join(5_000L)
        }

        assertEquals("Obsolete timeout for closeA must not write INCOMPLETE over closeB", SessionState.RECORDING, store.load(sessionId)?.state)
        assertNull("Obsolete timeout must not stamp reportFailure", store.load(sessionId)?.reportFailure)
        assertTrue("Newer closeB must remain registered", unsavedClosesMapOf(controller)[sessionId] === closeB)
        assertTrue("Stop belonging to closeB must not be cleared", unsavedStopsMapOf(controller)[sessionId] === stopB)
        assertEquals("Finalizing timer belonging to closeB must not be cleared", timerB, finalizingSinceMapOf(controller)[sessionId])
    }

    @Test
    fun `stale close timeout after close completed into FINALIZING preserves stop and timer`() {
        val scheduler = ManualScheduledExecutor()
        val refusing = RefusingStore(rootDir)
        val controller = newController(store = refusing, scheduler = scheduler)
        controllerInstanceForStaleCheck = controller
        val sessionId = failedCloseSession(controller, refusing, "fix5-completed-close")
        val stopEntry = unsavedStopsMapOf(controller)[sessionId]!!
        val finalizingTimer = SystemClock.elapsedRealtime() + 5_000L
        finalizingSinceMapOf(controller)[sessionId] = finalizingTimer

        refusing.refuseAllSaves = false
        ShadowSystemClock.advanceBy(Duration.ofSeconds(61))

        val ioLock = sessionIoLockOf(controller, sessionId)
        val timeoutStarted = CountDownLatch(1)
        val timeoutDone = CountDownLatch(1)
        val timeoutThread = Thread({
            timeoutStarted.countDown()
            try {
                invokeExpireStaleSessions(controller)
            } finally {
                timeoutDone.countDown()
            }
        }, "fix5-timeout-completed")

        try {
            synchronized(ioLock) {
                timeoutThread.start()
                assertTrue(timeoutStarted.await(2, TimeUnit.SECONDS))
                awaitBlockedOnExpireStale(timeoutThread)
                // Simulate closeA finishing before timeout acquires sessionIoLock.
                unsavedClosesMapOf(controller).remove(sessionId)
                store.save(store.load(sessionId)!!.copy(state = SessionState.FINALIZING, videoClosed = true))
            }
            assertTrue("Timeout thread did not finish", timeoutDone.await(5, TimeUnit.SECONDS))
            timeoutThread.join(5_000L)
        } finally {
            if (timeoutThread.isAlive) timeoutThread.join(5_000L)
        }

        assertEquals(SessionState.FINALIZING, store.load(sessionId)?.state)
        assertTrue("Non-owned stop must not be cleared when session is no longer RECORDING", unsavedStopsMapOf(controller)[sessionId] === stopEntry)
        assertEquals("Finalizing timer must not be cleared when session is no longer RECORDING", finalizingTimer, finalizingSinceMapOf(controller)[sessionId])
    }

    private fun awaitBlockedOnExpireStale(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (thread.state == Thread.State.BLOCKED) {
                val onExpire = thread.stackTrace.any { frame ->
                    frame.className == SessionController::class.java.name &&
                        frame.methodName == "expireStaleSessions"
                }
                if (onExpire) return
            }
            Thread.sleep(5L)
        }
        throw AssertionError("Timeout thread never blocked on sessionIoLock; state=${thread.state}")
    }

    private fun awaitBlockedOnRetry(thread: Thread) {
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

    private class RefusingStore(root: File) : SessionStore(root) {
        val refuseSessionIds = Collections.synchronizedSet(HashSet<String>())
        @Volatile var refuseIncomplete: Boolean = false
        @Volatile var refuseAllSaves: Boolean = false
        @Volatile var savesAfterTimeoutReleased = 0

        override fun save(record: SessionRecord) {
            if (refuseAllSaves || record.sessionId in refuseSessionIds || (refuseIncomplete && record.state == SessionState.INCOMPLETE)) {
                throw IOException("No space left on device")
            }
            super.save(record)
        }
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

        fun runOnePendingTask(): Boolean {
            val next = synchronized(lockObj) { if (tasks.isEmpty()) null else tasks.removeFirst() } ?: return false
            next.run()
            return true
        }

        fun runAllPendingNow() {
            var guard = 0
            while (guard++ < 100 && runOnePendingTask()) {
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
