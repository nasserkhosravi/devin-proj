package com.khosravi.devin.present.session

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.khosravi.devin.present.session.SessionContract.KEY_SESSION_ID
import com.khosravi.devin.present.session.SessionContract.KEY_STATUS
import com.khosravi.devin.present.session.SessionContract.STATUS_INVALID_REQUEST
import com.khosravi.devin.present.session.SessionContract.STATUS_OK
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * APP-08: persistence of a new session request and registering its local ownership must be
 * indivisible from startup recovery's perspective. A live request created in this process must
 * never be cancelled as an interrupted leftover from a previous process, even if startup
 * recovery runs while the creator is finishing its post-save step.
 */
@RunWith(RobolectricTestRunner::class)
class SessionOwnershipRecoveryTest {

    private lateinit var app: Application
    private lateinit var backingStore: SessionStore

    /** Delegating store so refusals and post-save hooks can be injected deterministically. */
    private inner class HookStore(
        private val delegate: SessionStore = backingStore,
    ) : SessionStore(app.filesDir.resolve("sessions-delegate")) {

        @Volatile
        var refuseSaves: Boolean = false

        override fun save(record: SessionRecord) {
            if (refuseSaves) throw IOException("Disk full (injected refusal)")
            delegate.save(record)
        }

        override fun load(sessionId: String): SessionRecord? = delegate.load(sessionId)

        override fun loadAll(): List<SessionRecord> = delegate.loadAll()

        override fun deleteVideo(sessionId: String) = delegate.deleteVideo(sessionId)

        override fun sessionDir(sessionId: String) = delegate.sessionDir(sessionId)
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        SessionFixture.forgetSharedController()
        ProviderFixture.register()
        DevinDbFixture.useInMemory(app)
        ProviderFixture.putClient(app, CLIENT)
        backingStore = SessionStore(app.filesDir.resolve("sessions"))
    }

    @After
    fun tearDown() {
        DevinDbFixture.resetSingleton()
    }

    private fun newController(
        store: SessionStore,
        unsavedRetryMs: Long = 40L,
        afterSessionSaved: (String) -> Unit = {},
    ): SessionController = SessionController(
        app,
        callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
        reportDelayMs = 0L,
        reportLogSource = FakeLogSource(),
        store = store,
        registeredClients = { setOf(CLIENT) },
        unsavedRetryMs = unsavedRetryMs,
        fileExecutorOverride = Executors.newSingleThreadScheduledExecutor(java.util.concurrent.ThreadFactory { r -> Thread(r, "test-files").apply { isDaemon = true } }),
        videoValidator = { _, _, _ -> true },
        afterSessionSaved = afterSessionSaved,
    )

    private fun locallyOwnedIds(controller: SessionController): Set<String> {
        val field = SessionController::class.java.getDeclaredField("locallyOwnedSessionIds")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return (field.get(controller) as Set<String>).toSet()
    }

    private fun runRecoveryNow(controller: SessionController) {
        val method = SessionController::class.java.getDeclaredMethod("recoverInterruptedSnapshot")
        method.isAccessible = true
        method.invoke(controller)
    }

    private fun <T> onBackground(work: () -> T): T {
        val pool = Executors.newSingleThreadExecutor(java.util.concurrent.ThreadFactory { r -> Thread(r, "test-creator").apply { isDaemon = true } })
        try {
            return pool.submit(java.util.concurrent.Callable { work() }).get(5, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `shake requests survive startup recovery that runs inside the creator post-save window and open consent once`() {
        val pauseAfterSave = AtomicReference<((String) -> Unit)?>(null)
        val hookCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val store = HookStore()
        val controller = newController(store) { sessionId ->
            hookCalls.add(sessionId)
            pauseAfterSave.get()?.invoke(sessionId)
        }

        // Repeat several Shake requests: in each, recovery runs to completion while the creator is paused in its post-save hook.
        repeat(5) { index ->
            val recoveryDone = CountDownLatch(1)
            val recoveryFailure = AtomicReference<Throwable?>(null)

            pauseAfterSave.set { sessionId ->
                try {
                    val recoveryThread = Thread(Runnable {
                        try {
                            runRecoveryNow(controller)
                        } catch (error: Throwable) {
                            recoveryFailure.set(error)
                        } finally {
                            recoveryDone.countDown()
                        }
                    }, "app08-forced-recovery-$index-$sessionId").apply { isDaemon = true }
                    recoveryThread.start()
                    assertTrue("Recovery must finish while creator is paused", recoveryDone.await(5, TimeUnit.SECONDS))
                    assertNull("Recovery failed with exception", recoveryFailure.get())
                } catch (error: Throwable) {
                    throw AssertionError("Recovery hook failed", error)
                }
            }

            val resultRef = AtomicReference<android.os.Bundle?>()
            val uniqueRequestId = "shake-req-$index-${java.util.UUID.randomUUID()}"
            val creatorThread = Thread(Runnable {
                resultRef.set(controller.startFromRequest(SessionRequestFixture.request(requestId = uniqueRequestId), CLIENT_UID))
            }, "app08-shake-creator-$index")
            creatorThread.start()
            creatorThread.join(5_000L)
            assertFalse("Creator thread must finish: " + creatorThread.state + " " + creatorThread.stackTrace.take(12).joinToString(" <- "), creatorThread.isAlive)
            pauseAfterSave.set(null)

            val response = resultRef.get()!!
            assertEquals(SessionContract.STATUS_OK, response.getString(KEY_STATUS))
            val sessionId = response.getString(KEY_SESSION_ID)!!
            val record = store.load(sessionId)
            assertNotNull(record)
            assertEquals("Live Shake request must not be cancelled by recovery", SessionState.PENDING_CONSENT, record!!.state)
            assertTrue("Local ownership must be registered for a live Shake request", sessionId in locallyOwnedIds(controller))

            // Consent is taken exactly once for this live request.
            val taken = controller.takeForConsent(sessionId = sessionId, requestId = null)
            assertNotNull("First consent acquisition must succeed", taken)
            assertNotNull(taken!!.consentShownAtUtcMs)
            assertNull("Second consent acquisition must not consume the same prompt", controller.takeForConsent(sessionId = sessionId, requestId = null))
            controller.onConsentDenied(sessionId, declined = true)
        }

        assertEquals("Post-save hook must have run once per accepted request", 5, hookCalls.size)
    }

    @Test
    fun `notification requests survive startup recovery in the creator post-save window and open consent once`() {
        val pauseAfterSave = AtomicReference<((String) -> Unit)?>(null)
        val store = HookStore()
        val controller = newController(store) { sessionId -> pauseAfterSave.get()?.invoke(sessionId) }

        val recoveryDone = CountDownLatch(1)
        pauseAfterSave.set {
            val recoveryThread = Thread(Runnable {
                try {
                    runRecoveryNow(controller)
                } finally {
                    recoveryDone.countDown()
                }
            }, "app08-devin-recovery").apply { isDaemon = true }
            recoveryThread.start()
            assertTrue(recoveryDone.await(5, TimeUnit.SECONDS))
        }

        val record = onBackground { controller.startFromDevin(CLIENT) }
        pauseAfterSave.set(null)
        assertNotNull("Notification start must succeed", record)
        val loaded = store.load(record!!.sessionId)
        assertEquals(SessionState.PENDING_CONSENT, loaded!!.state)
        assertTrue(record.sessionId in locallyOwnedIds(controller))

        val taken = controller.takeForConsent(sessionId = record.sessionId, requestId = null)
        assertNotNull(taken)
        assertNull(controller.takeForConsent(sessionId = record.sessionId, requestId = null))
    }

    @Test
    fun `genuinely interrupted requests from a previous process are still cancelled or closed`() {
        val oldRequestedUtc = System.currentTimeMillis() - 60_000L
        val interruptedConsent = SessionRecord(
            sessionId = "previous-process-consent",
            source = SessionSource.SHAKE,
            clientPackage = CLIENT,
            requestedAtUtcMs = oldRequestedUtc,
            requestedAtElapsedMs = System.currentTimeMillis() - 60_000L,
            requestId = "req-previous-consent",
            state = SessionState.PENDING_CONSENT,
        )
        val interruptedRecording = SessionRecord(
            sessionId = "previous-process-recording",
            source = SessionSource.SHAKE,
            clientPackage = CLIENT,
            requestedAtUtcMs = oldRequestedUtc,
            requestedAtElapsedMs = System.currentTimeMillis() - 60_000L,
            requestId = "req-previous-recording",
            state = SessionState.RECORDING,
            frameCount = 12,
            recordingStartedAtUtcMs = oldRequestedUtc + 100L,
        )
        backingStore.save(interruptedConsent)
        backingStore.save(interruptedRecording)
        backingStore.videoFile(interruptedRecording.sessionId).writeBytes(ByteArray(64))

        val controller = newController(backingStore)
        controller.recoverInterruptedSessions()

        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            val cancelled = controller.session(interruptedConsent.sessionId)
            val closed = controller.session(interruptedRecording.sessionId)
            if (cancelled?.state == SessionState.CANCELLED && closed?.isVideoClosed == true) break
            Thread.sleep(20)
        }

        val afterConsent = store_load(backingStore, interruptedConsent.sessionId)!!
        assertEquals(SessionState.CANCELLED, afterConsent.state)
        assertEquals(StopReason.EXPIRED, afterConsent.stopReason)
        val afterRecording = store_load(backingStore, interruptedRecording.sessionId)!!
        assertTrue("Interrupted recording from an old process must be closed and settled", afterRecording.isVideoClosed)
        assertEquals(StopReason.PROCESS_DEATH, afterRecording.stopReason)
        assertTrue(interruptedConsent.sessionId !in locallyOwnedIds(controller))
        assertTrue(interruptedRecording.sessionId !in locallyOwnedIds(controller))
    }

    private fun store_load(store: SessionStore, id: String) = store.load(id)

    @Test
    fun `failed saves leave no phantom ownership and recovery still cancels unowned records`() {
        val refusing = HookStore()
        refusing.refuseSaves = true
        val controller = newController(refusing)

        val shakeResult = onBackground { controller.startFromRequest(SessionRequestFixture.request(), CLIENT_UID) }
        assertEquals(STATUS_INVALID_REQUEST, shakeResult.getString(KEY_STATUS))

        val devinResult = onBackground { controller.startFromDevin(CLIENT) }
        assertNull("Failed save in startFromDevin must return null", devinResult)

        assertTrue("No session may be listed after failed saves", controller.sessions().isEmpty())
        assertNull(controller.activeSession())
        assertTrue("Failed saves must not publish local ownership", locallyOwnedIds(controller).isEmpty())

        // Unrelated unowned interrupted records on disk are still recognized as interrupted (not phantom-owned).
        refusing.refuseSaves = false
        val unowned = SessionRecord(
            sessionId = "unowned-after-failure",
            source = SessionSource.SHAKE,
            clientPackage = CLIENT,
            requestedAtUtcMs = System.currentTimeMillis() - 30_000L,
            requestedAtElapsedMs = System.currentTimeMillis() - 30_000L,
            requestId = "req-unowned-after-failure",
            state = SessionState.PENDING_CONSENT,
        )
        backingStore.save(unowned)
        runRecoveryNow(controller)
        assertEquals(SessionState.CANCELLED, backingStore.load(unowned.sessionId)!!.state)
    }
}
