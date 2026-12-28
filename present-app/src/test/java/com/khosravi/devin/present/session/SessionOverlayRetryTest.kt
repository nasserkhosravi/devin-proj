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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Delayed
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
    ) = SessionController(
        app,
        callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
        videoValidator = { _, _, _ -> true },
        reportDelayMs = 0L,
        reportLogSource = FakeLogSource(),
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

        fun runOnePendingTask(): Boolean {
            val next = synchronized(lockObj) { if (tasks.isEmpty()) null else tasks.removeFirst() } ?: return false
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
