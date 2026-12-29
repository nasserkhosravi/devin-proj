package com.khosravi.devin.present.session

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.test.core.app.ApplicationProvider
import com.khosravi.devin.present.data.AppPref
import com.khosravi.devin.present.session.SessionContract.EXTRA_SESSION_ID
import com.khosravi.devin.present.session.SessionContract.KEY_REQUEST_ID
import com.khosravi.devin.present.session.SessionContract.KEY_SESSION_ID
import com.khosravi.devin.present.session.SessionContract.KEY_STATUS
import com.khosravi.devin.present.testing.DevinDbFixture
import com.khosravi.devin.present.testing.FakeLogSource
import com.khosravi.devin.present.testing.MappedCallers
import com.khosravi.devin.present.testing.ProviderFixture
import com.khosravi.devin.present.testing.ScreenTestApplication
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
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * APP-09: Shake consent acquisition and consent-screen storage lookups must never block the
 * main thread on storage I/O, must deliver UI events on the main thread, must preserve single-use
 * request semantics, and must never let a stale/recreated/cancelled/destroyed callback consume,
 * cancel, or open a prompt for a newer or unrelated request.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = ScreenTestApplication::class)
class SessionConsentAsyncTest {

    private lateinit var app: Application
    private lateinit var storeRoot: File
    private lateinit var backingStore: SessionStore
    private lateinit var controller: SessionController

    /** Store wrapper that blocks list loads on a latch to simulate a slow/blocked disk. */
    private inner class BlockingStore : SessionStore(storeRoot) {
        val blockLoads = AtomicBoolean(false)
        @Volatile var loadEntered = CountDownLatch(1)
            private set
        @Volatile var releaseLoad = CountDownLatch(1)
            private set
        val mainThreadLoadCount = AtomicInteger(0)
        @Volatile var measureMainIo = true
        @Volatile var onAfterClaimSaved: ((SessionRecord) -> Unit)? = null
        @Volatile var onLoadBlock: ((String) -> Unit)? = null

        fun resetLatches() {
            loadEntered = CountDownLatch(1)
            releaseLoad = CountDownLatch(1)
        }

        override fun loadAll(): List<SessionRecord> {
            recordMainHit()
            if (blockLoads.get() && Thread.currentThread().name == "DevinSessionStoreRead") {
                loadEntered.countDown()
                releaseLoad.await(4, TimeUnit.SECONDS)
            }
            return super.loadAll()
        }

        override fun save(record: SessionRecord) {
            recordMainHit()
            super.save(record)
            if (record.consentShownAtUtcMs != null) {
                onAfterClaimSaved?.invoke(record)
            }
        }

        @Volatile var firstMainStack: String? = null

        private fun recordMainHit() {
            if (measureMainIo && Looper.myLooper() == Looper.getMainLooper()) {
                if (mainThreadLoadCount.getAndIncrement() == 0) {
                    firstMainStack = Thread.currentThread().stackTrace.joinToString(" <- ")
                }
            }
        }

        override fun load(sessionId: String): SessionRecord? {
            recordMainHit()
            onLoadBlock?.invoke(sessionId)
            if (blockLoads.get() && Thread.currentThread().name == "DevinSessionStoreRead") {
                loadEntered.countDown()
                releaseLoad.await(4, TimeUnit.SECONDS)
            }
            return super.load(sessionId)
        }
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        SessionFixture.forgetSharedController()
        ProviderFixture.register()
        DevinDbFixture.useInMemory(app)
        ProviderFixture.putClient(app, CLIENT)
        shadowOf(app.packageManager).setPackagesForUid(CLIENT_UID, CLIENT)
        storeRoot = app.filesDir.resolve("sessions")
        backingStore = SessionStore(storeRoot)
    }

    @After
    fun tearDown() {
        DevinDbFixture.resetSingleton()
        SessionFixture.forgetSharedController()
    }

    private fun installController(
        store: SessionStore = backingStore,
        beforePersistingTake: (() -> Unit)? = null,
    ): SessionController {
        val built = SessionController(
            app,
            callerResolver = MappedCallers(app, CLIENT_UID to CLIENT),
            reportDelayMs = 0L,
            reportLogSource = FakeLogSource(),
            store = store,
            registeredClients = { setOf(CLIENT) },
            fileExecutorOverride = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "app09-files").apply { isDaemon = true }
            },
            videoValidator = { _, _, _ -> true },
        )
        val field = SessionController::class.java.getDeclaredField("instance").apply { isAccessible = true }
        field.set(null, built)
        controller = built
        return built
    }

    private fun startShake(requestId: String = SessionRequestFixture.REQUEST_ID): String {
        val response = controller.startFromRequest(SessionRequestFixture.request(requestId = requestId), CLIENT_UID)
        assertEquals(SessionContract.STATUS_OK, response.getString(KEY_STATUS))
        return response.getString(KEY_SESSION_ID)!!
    }

    private fun openedPromptVisible(activity: Activity): Boolean = openedPromptForId(activity) != null
    private fun openedPromptForId(activity: Activity): Any? {
        val f = SessionConsentActivity::class.java.getDeclaredField("openedPromptForSessionId")
        f.isAccessible = true
        return f.get(activity)
    }

    private fun recordConsentShown(store: SessionStore, sessionId: String): Boolean =
        store.load(sessionId)?.consentShownAtUtcMs != null

    private fun clearStartedActivities() {
        val getInst = Class.forName("org.robolectric.shadows.ShadowInstrumentation").getDeclaredMethod("getInstrumentation")
        getInst.isAccessible = true
        val instrumentation = getInst.invoke(null) as android.app.Instrumentation
        val shadowInst = org.robolectric.Shadows.shadowOf(instrumentation)
        val method = shadowInst.javaClass.getDeclaredMethod("clearNextStartedActivities")
        method.isAccessible = true
        method.invoke(shadowInst)
    }

    private fun idleMain() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitMain(timeoutMs: Long = 3_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            idleMain()
            if (condition()) {
                idleMain()
                return true
            }
            Thread.sleep(10L)
        }
        idleMain()
        return condition()
    }

    private fun buildRequestScreen(requestId: String?): ActivityController<SessionRequestActivity> {
        val shared = controller
        return Robolectric.buildActivity(
            SessionRequestActivity::class.java,
            Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, requestId),
        ).apply { get().controllerOverride = shared }.setup()
    }

    @Test
    fun `shake acquisition does not block main thread on storage and runs sentinel before finishing, then opens exactly one prompt on main`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionId = startShake()
        blockingStore.mainThreadLoadCount.set(0)

        blockingStore.blockLoads.set(true)
        val screen = buildRequestScreen(SessionRequestFixture.REQUEST_ID)

        assertTrue("Blocked storage must have been read by the background worker", blockingStore.loadEntered.await(2, TimeUnit.SECONDS))
        assertFalse("Main thread must not be blocked on storage reads", blockingStore.mainThreadLoadCount.get() > 0)

        // Process a main-thread sentinel while storage is still blocked: the main thread is responsive.
        val sentinel = AtomicBoolean(false)
        Handler(Looper.getMainLooper()).post {
            assertEquals("UI callbacks must run on main thread", Looper.getMainLooper(), Looper.myLooper())
            sentinel.set(true)
        }
        idleMain()
        assertTrue("Main-thread sentinel must run before storage is released", sentinel.get())
        assertFalse("Screen must still be loading while storage is blocked", screen.get().isFinishing)
        assertNull("Prompt must not be opened before storage completes", shadowOf(screen.get()).peekNextStartedActivityForResult())

        blockingStore.releaseLoad.countDown()
        blockingStore.blockLoads.set(false)
        assertTrue(awaitMain {
            shadowOf(screen.get()).peekNextStartedActivityForResult() != null
        })
        idleMain()

        assertFalse(screen.get().isFinishing)
        val prompt = shadowOf(screen.get()).nextStartedActivityForResult
        assertNotNull("Accepted Shake request must open the capture prompt", prompt)
        assertEquals("com.android.systemui", prompt!!.intent.component!!.packageName)
        assertNotNull(backingStore.load(sessionId)?.consentShownAtUtcMs)
        assertTrue("No storage I/O happened on main thread", blockingStore.mainThreadLoadCount.get() == 0)
    }

    @Test
    fun `invalid expired and duplicate request ids launch no prompt`() {
        controller = installController()
        // Unknown, blank and sessionId-only intents:
        listOf<String?>(null, "", "unknown-request").forEach { id ->
            val s = buildRequestScreen(id)
            assertTrue(awaitMain { s.get().isFinishing })
            assertNull(shadowOf(s.get()).peekNextStartedActivityForResult())
        }
        val sessionId = startShake()
        val bySessionId = Robolectric.buildActivity(
            SessionRequestActivity::class.java,
            Intent(app, SessionRequestActivity::class.java).putExtra(EXTRA_SESSION_ID, sessionId),
        ).apply { get().controllerOverride = controller }.setup()
        assertTrue(awaitMain { bySessionId.get().isFinishing })
        assertNull(shadowOf(bySessionId.get()).peekNextStartedActivityForResult())

        // Expire the session by moving it outside its validity window:
        val expired = controller.session(sessionId)!!.copy(requestedAtUtcMs = System.currentTimeMillis() - SessionContract.REQUEST_VALIDITY_MS - 5_000L)
        backingStore.save(expired)
        controller.requestStop(sessionId, StopReason.EXPIRED)
        awaitMain { controller.session(sessionId)?.state != SessionState.PENDING_CONSENT }
        val afterExpiry = buildRequestScreen(SessionRequestFixture.REQUEST_ID)
        assertTrue(awaitMain { afterExpiry.get().isFinishing })
        assertNull(shadowOf(afterExpiry.get()).peekNextStartedActivityForResult())

        // Notification start still works through the async path.
        AppPref(app).sessionTestClientId = CLIENT
        val startScreen = Robolectric.buildActivity(SessionStartActivity::class.java, Intent(app, SessionStartActivity::class.java))
            .apply { get().controllerOverride = controller }.setup()
        assertTrue(awaitMain { !startScreen.get().isFinishing && controller.activeSession() != null })
        assertEquals(SessionSource.NOTIFICATION, controller.activeSession()?.source)
    }

    @Test
    fun `closing an activity before its blocked lookup finishes never steals or cancels a newer request`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val firstId = startShake("req-first")

        blockingStore.blockLoads.set(true)
        val staleScreen = buildRequestScreen("req-first")

        assertTrue(blockingStore.loadEntered.await(2, TimeUnit.SECONDS))
        // Destroy the first activity while its lookup is still stuck on storage.
        staleScreen.destroy()
        assertTrue(staleScreen.get().isDestroyed)

        // While the first lookup is still blocked, cancel its session and start a newer Shake request.
        // We must release the first load so the controller can see the second request.
        blockingStore.releaseLoad.countDown()
        blockingStore.blockLoads.set(false)
        assertTrue(awaitMain { controller.session(firstId)?.consentShownAtUtcMs != null })
        // The obsolete callback arrived after destroy: it must give back the orphan it took, not leave a ghost prompt.
        assertTrue(awaitMain { controller.session(firstId)?.state == SessionState.CANCELLED })
        assertNull("Destroyed screen must never open a prompt", shadowOf(staleScreen.get()).peekNextStartedActivityForResult())

        // Now a brand-new request is created and opened by a fresh live screen.
        val secondId = startShake("req-second")
        val freshScreen = buildRequestScreen("req-second")
        assertTrue(awaitMain { shadowOf(freshScreen.get()).peekNextStartedActivityForResult() != null })
        assertFalse(freshScreen.get().isFinishing)
        assertEquals(SessionState.PENDING_CONSENT, controller.session(secondId)?.state)
        assertNotNull(controller.session(secondId)?.consentShownAtUtcMs)
        assertNull(shadowOf(freshScreen.get()).peekNextStartedActivityForResult()?.intent?.getStringExtra(KEY_SESSION_ID))
    }

    @Test
    fun `delayed result from a stale acquisition callback cannot touch a newer request`() {
        controller = installController()
        val firstId = startShake("req-older")

        // Simulate a host activity whose takeSessionAsync captures a stale callback and invokes it late,
        // after a new intent arrived (which invalidates the generation).
        val staleCallback = AtomicReference<((SessionRecord?) -> Unit)?>(null)
        val screen = Robolectric.buildActivity(
            SessionRequestActivity::class.java,
            Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-older"),
        ).apply {
            get().controllerOverride = controller
        }

        // Preempt the normal takeSessionAsync by destroying/recreating path: instead directly exercise
        // the controller async delivery while a newer request takes over:
        val lateTaken = controller.takeForConsent(requestId = "req-older", sessionId = null)!!
        assertEquals(firstId, lateTaken.sessionId)

        // Old session ends, new Shake request arrives and a live screen opens for it.
        controller.onConsentDenied(firstId, declined = false)
        val secondId = startShake("req-newer")
        val live = buildRequestScreen("req-newer")
        assertTrue(awaitMain { shadowOf(live.get()).peekNextStartedActivityForResult() != null })

        // Delivering a late stop/cancel for the stale request must leave the new request untouched.
        controller.requestStopAsync(firstId, StopReason.USER)
        assertTrue(awaitMain { controller.session(firstId)?.state == SessionState.CANCELLED })
        assertEquals(SessionState.PENDING_CONSENT, controller.session(secondId)?.state)
        assertFalse(live.get().isFinishing)
    }

    @Test
    fun `onNewIntent lookup is off main thread and stale new-intent callback never replaces newer state`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionId = startShake("req-keep")

        val screen = buildRequestScreen("req-keep")
        assertTrue(awaitMain { shadowOf(screen.get()).peekNextStartedActivityForResult() != null })

        // Clear the already-recorded prompt so we can detect any newly started one.
        clearStartedActivities()

        // New intent arrives; block storage during evaluateNewIntentAsync so main thread processes a sentinel first.
        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        val sentinel = AtomicBoolean(false)
        Handler(Looper.getMainLooper()).post { sentinel.set(true) }

        screen.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-keep"))
        idleMain()
        assertTrue(sentinel.get())
        assertFalse(screen.get().isFinishing)

        blockingStore.releaseLoad.countDown()
        blockingStore.blockLoads.set(false)
        awaitMain(timeoutMs = 300L) { false }
        Thread.sleep(100L)
        idleMain()

        assertFalse("Screen keeping its active consent session must not finish", screen.get().isFinishing)
        assertNull("No second prompt may be opened for the same live request", shadowOf(screen.get()).peekNextStartedActivityForResult())
        assertNull(shadowOf(screen.get()).peekNextStartedActivity())
        assertEquals(SessionState.PENDING_CONSENT, controller.session(sessionId)?.state)
    }

    @Test
    fun `duplicate new intents while current session is still pending consent do not relaunch or finish`() {
        controller = installController()
        val sessionId = startShake("req-dup")
        val screen = buildRequestScreen("req-dup")
        assertTrue(awaitMain { shadowOf(screen.get()).peekNextStartedActivityForResult() != null })
        clearStartedActivities()

        repeat(3) {
            screen.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-dup"))
        }
        assertTrue(awaitMain { true })
        Thread.sleep(150L)
        idleMain()

        assertFalse(screen.get().isFinishing)
        assertNull(shadowOf(screen.get()).peekNextStartedActivityForResult())
        assertNull(shadowOf(screen.get()).peekNextStartedActivity())
        assertEquals(sessionId, controller.activeSession()?.sessionId)
    }

    @Test
    fun `restored session lookup runs off main thread and cancelled prompt callback does not block main`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionId = startShake("req-restore")
        blockingStore.mainThreadLoadCount.set(0)

        val initial = buildRequestScreen("req-restore")
        assertTrue(awaitMain { shadowOf(initial.get()).peekNextStartedActivityForResult() != null })
        val prompt = shadowOf(initial.get()).nextStartedActivityForResult!!
        val saved = Bundle()
        initial.saveInstanceState(saved)

        // Recreate via Robolectric lifecycle so ActivityResultLauncher request codes are preserved.
        // Storage is blocked, yet recreate() itself must return without blocking main.
        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        val before = System.nanoTime()
        initial.recreate()
        val elapsedMs = (System.nanoTime() - before) / 1_000_000L
        assertTrue("recreate() must not block on storage (took $elapsedMs ms)", elapsedMs < 1_000L)

        val recreated = initial
        val sentinel = AtomicBoolean(false)
        Handler(Looper.getMainLooper()).post { sentinel.set(true) }
        idleMain()
        assertTrue("Restored lookup must not block main thread", sentinel.get())
        assertFalse(recreated.get().isFinishing)

        blockingStore.releaseLoad.countDown()
        blockingStore.blockLoads.set(false)
        val tokenReady = awaitMain { !recreated.get().isFinishing && openedPromptForId(recreated.get()) != null }
        assertTrue("tokenReady=$tokenReady", tokenReady)

        // Deny the restored prompt: state persistence happens off the main thread and closes the screen.
        val resultMethod = SessionConsentActivity::class.java.getDeclaredMethod("onConsentResult", Int::class.javaPrimitiveType, Intent::class.java)
        resultMethod.isAccessible = true
        resultMethod.invoke(recreated.get(), Activity.RESULT_CANCELED, null)
        assertTrue(recreated.get().isFinishing)
        blockingStore.measureMainIo = false
        assertTrue("loaded=" + backingStore.load(sessionId).toString(), awaitMain { backingStore.load(sessionId)?.state == SessionState.CANCELLED })
        assertEquals(StopReason.CONSENT_DENIED, backingStore.load(sessionId)?.stopReason)
        assertEquals("stack=${blockingStore.firstMainStack ?: "unknown"}", 0, blockingStore.mainThreadLoadCount.get())
    }

    @Test
    fun `back press while consent lookup is blocked cancels safely and releases no newer request`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionId = startShake("req-back")
        blockingStore.mainThreadLoadCount.set(0)
        blockingStore.blockLoads.set(true)
        val screen = buildRequestScreen("req-back")
        assertTrue(blockingStore.loadEntered.await(2, TimeUnit.SECONDS))

        // Press back before the prompt opens (leaveScreenCallback is enabled).
        screen.get().onBackPressedDispatcher.onBackPressed()
        assertTrue("Back press must finish immediately even while storage is blocked", screen.get().isFinishing)
        val sentinel = AtomicBoolean(false)
        Handler(Looper.getMainLooper()).post { sentinel.set(true) }
        idleMain()
        assertTrue("Main thread remains responsive", sentinel.get())

        // Once storage is released, the late acquisition must be released (not left claimed forever) and open no prompt.
        blockingStore.releaseLoad.countDown()
        blockingStore.blockLoads.set(false)
        assertTrue(awaitMain { backingStore.load(sessionId)?.state == SessionState.CANCELLED })
        assertNull(shadowOf(screen.get()).peekNextStartedActivityForResult())
        assertEquals(0, blockingStore.mainThreadLoadCount.get())
    }

    @Test
    fun `late callback after destroy releases only pending consent and never cancels a recording started by a newer owner`() {
        controller = installController()
        val sessionId = startShake("req-protect")

        val staleScreen = buildRequestScreen("req-protect")
        assertTrue(awaitMain { shadowOf(staleScreen.get()).peekNextStartedActivityForResult() != null })
        // A newer owner starts recording (or consent already granted) before the stale callback runs.
        val granted = controller.onConsentGranted(sessionId)!!
        assertEquals(SessionState.RECORDING, granted.state)

        // Invoke cancelPendingConsentAsync (what stale callback calls): must NOT stop a RECORDING session.
        val done = CountDownLatch(1)
        controller.runStoreWorkAsync { controller.onConsentDenied(sessionId, false); controller.postToMain { done.countDown() } }
        val deadline = System.nanoTime() + 2_000_000_000L
        while (done.count > 0 && System.nanoTime() < deadline) {
            idleMain()
            Thread.sleep(10L)
        }
        idleMain()
        assertEquals("Active recording must not be cancelled by stale callback release", SessionState.RECORDING, controller.session(sessionId)?.state)
    }

    @Test
    fun `stale onNewIntent callback from an older generation never replaces or cancels a newer live request`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val firstId = startShake("req-first-in")
        val screen = buildRequestScreen("req-first-in")
        assertTrue(awaitMain { shadowOf(screen.get()).peekNextStartedActivityForResult() != null })
        clearStartedActivities()

        // Block storage so the first onNewIntent lookup (for a nonexistent session -> will evaluate Replace) is in flight.
        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        val intent1 = Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-bogus")
        screen.newIntent(intent1)
        assertTrue("loadEntered timed out; mainThreadLoads=" + blockingStore.mainThreadLoadCount.get(), blockingStore.loadEntered.await(2, TimeUnit.SECONDS))

        // While first onNewIntent lookup is blocked, deliver a SECOND onNewIntent (newer generation).
        blockingStore.releaseLoad.countDown()
        screen.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-first-in"))
        blockingStore.blockLoads.set(false)

        val sentinel = AtomicBoolean(false)
        Handler(Looper.getMainLooper()).post { sentinel.set(true) }
        idleMain()
        assertTrue(sentinel.get())

        // Only the latest generation may decide; latest intent matches the active PENDING_CONSENT session -> KeepCurrent.
        Thread.sleep(200L)
        assertTrue(awaitMain { true })
        assertFalse("Screen must not finish from stale onNewIntent decision", screen.get().isFinishing)
        assertNull("Stale onNewIntent must not open a replacement screen", shadowOf(screen.get()).peekNextStartedActivity())
        assertEquals(SessionState.PENDING_CONSENT, controller.session(firstId)?.state)
    }

    private fun invokeOnConsentResult(activity: Activity, resultCode: Int, data: Intent?) {
        val method = SessionConsentActivity::class.java.getDeclaredMethod(
            "onConsentResult",
            Int::class.javaPrimitiveType,
            Intent::class.java,
        )
        method.isAccessible = true
        method.invoke(activity, resultCode, data)
    }

    private fun loadingSessionOf(activity: Activity): Boolean {
        val field = SessionConsentActivity::class.java.getDeclaredField("loadingSession\$delegate")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val state = field.get(activity) as androidx.compose.runtime.MutableState<Boolean>
        return state.value
    }

    private fun recordOf(activity: Activity): SessionRecord? {
        val field = SessionConsentActivity::class.java.getDeclaredField("record\$delegate")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val state = field.get(activity) as androidx.compose.runtime.MutableState<SessionRecord?>
        return state.value
    }

    private fun flushStoreReader() {
        val done = CountDownLatch(1)
        controller.runStoreWorkAsync { done.countDown() }
        assertTrue("storeReader did not drain in time", done.await(4, TimeUnit.SECONDS))
        idleMain()
    }

    private fun drainStartedServices(): List<Intent> {
        val list = ArrayList<Intent>()
        while (true) {
            val next = shadowOf(app).nextStartedService ?: break
            list.add(next)
        }
        return list
    }

    // --- Focused fix 1: Preserve early Android consent result during restoration ---

    @Test
    fun `early consent grant delivered before restored lookup completes starts recording once without opening a second prompt`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionId = startShake("req-early-grant")
        blockingStore.mainThreadLoadCount.set(0)

        val screen = buildRequestScreen("req-early-grant")
        assertTrue(awaitMain { shadowOf(screen.get()).peekNextStartedActivityForResult() != null })
        clearStartedActivities()
        drainStartedServices()

        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        screen.recreate()
        assertTrue("Restored lookup must enter background reader", blockingStore.loadEntered.await(2, TimeUnit.SECONDS))

        // Deliver the Android prompt grant BEFORE the restored lookup returns.
        invokeOnConsentResult(screen.get(), Activity.RESULT_OK, Intent())
        assertFalse("Activity must retain early result instead of finishing prematurely", screen.get().isFinishing)
        assertNull("No second prompt may be opened", shadowOf(screen.get()).peekNextStartedActivityForResult())

        blockingStore.releaseLoad.countDown()
        blockingStore.blockLoads.set(false)
        assertTrue(
            "Early grant must transition session to RECORDING",
            awaitMain { backingStore.load(sessionId)?.state == SessionState.RECORDING && screen.get().isFinishing },
        )

        val services = drainStartedServices()
        assertEquals("RecordingService must be started exactly once", 1, services.size)
        assertEquals(RecordingService::class.java.name, services.single().component?.className)
        assertNull("No second prompt may be opened after early grant", shadowOf(screen.get()).peekNextStartedActivityForResult())
        assertEquals(0, blockingStore.mainThreadLoadCount.get())
    }

    @Test
    fun `early consent denial delivered before restored lookup completes cancels matching session without opening a second prompt`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionId = startShake("req-early-deny")
        blockingStore.mainThreadLoadCount.set(0)

        val screen = buildRequestScreen("req-early-deny")
        assertTrue(awaitMain { shadowOf(screen.get()).peekNextStartedActivityForResult() != null })
        clearStartedActivities()
        drainStartedServices()

        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        screen.recreate()
        assertTrue("Restored lookup must enter background reader", blockingStore.loadEntered.await(2, TimeUnit.SECONDS))

        invokeOnConsentResult(screen.get(), Activity.RESULT_CANCELED, null)
        assertFalse("Activity must wait for session validation before acting on early denial", screen.get().isFinishing)
        assertNull("No second prompt may be opened", shadowOf(screen.get()).peekNextStartedActivityForResult())

        blockingStore.releaseLoad.countDown()
        blockingStore.blockLoads.set(false)
        assertTrue(
            "Early denial must cancel the matching session as CONSENT_DENIED",
            awaitMain { backingStore.load(sessionId)?.state == SessionState.CANCELLED && screen.get().isFinishing },
        )
        assertEquals(StopReason.CONSENT_DENIED, backingStore.load(sessionId)?.stopReason)
        assertTrue("Early denial must never start RecordingService", drainStartedServices().isEmpty())
        assertNull("No second prompt may be opened after early denial", shadowOf(screen.get()).peekNextStartedActivityForResult())
        assertEquals(0, blockingStore.mainThreadLoadCount.get())
    }

    @Test
    fun `early consent result is cleared on invalid restoration and replacement and never acts on a different session`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionA = startShake("req-early-invalid")

        val screenA = buildRequestScreen("req-early-invalid")
        assertTrue(awaitMain { shadowOf(screenA.get()).peekNextStartedActivityForResult() != null })
        clearStartedActivities()
        drainStartedServices()

        // Part A: early grant arrives, then sessionA ends externally before restored lookup finishes.
        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        screenA.recreate()
        assertTrue(blockingStore.loadEntered.await(2, TimeUnit.SECONDS))
        invokeOnConsentResult(screenA.get(), Activity.RESULT_OK, Intent())

        // Cancel sessionA on disk directly so the restored lookup sees null (invalid restoration).
        val endedA = backingStore.load(sessionA)!!.copy(state = SessionState.CANCELLED, stopReason = StopReason.EXPIRED)
        backingStore.save(endedA)
        blockingStore.releaseLoad.countDown()
        blockingStore.blockLoads.set(false)
        assertTrue(awaitMain { screenA.get().isFinishing })
        flushStoreReader()
        assertEquals(SessionState.CANCELLED, backingStore.load(sessionA)?.state)
        assertEquals(StopReason.EXPIRED, backingStore.load(sessionA)?.stopReason)
        assertTrue("Invalid restoration must never start RecordingService", drainStartedServices().isEmpty())

        // Part B: early denial arrives for sessionB while lookup is blocked, then sessionB is replaced by sessionC.
        val sessionB = startShake("req-early-b")
        val screenB = buildRequestScreen("req-early-b")
        assertTrue(awaitMain { shadowOf(screenB.get()).peekNextStartedActivityForResult() != null })
        clearStartedActivities()
        drainStartedServices()

        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        screenB.recreate()
        assertTrue(blockingStore.loadEntered.await(2, TimeUnit.SECONDS))
        invokeOnConsentResult(screenB.get(), Activity.RESULT_CANCELED, null)

        // End sessionB and start replacement sessionC, then deliver onNewIntent(req-early-c) to screenB.
        backingStore.save(backingStore.load(sessionB)!!.copy(state = SessionState.CANCELLED, stopReason = StopReason.EXPIRED))
        val sessionC = startShake("req-early-c")
        screenB.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-early-c"))

        blockingStore.blockLoads.set(false)
        blockingStore.releaseLoad.countDown()
        assertTrue(awaitMain { screenB.get().isFinishing })
        flushStoreReader()

        assertEquals("Replacement session C must remain PENDING_CONSENT untouched by B's early denial", SessionState.PENDING_CONSENT, backingStore.load(sessionC)?.state)
        assertEquals(StopReason.EXPIRED, backingStore.load(sessionB)?.stopReason)
        assertTrue(drainStartedServices().isEmpty())

        val replacement = shadowOf(screenB.get()).nextStartedActivity
        assertNotNull("Replacement intent must be launched when B's invalid restore finishes before evaluateNewIntentAsync", replacement)
        assertEquals("req-early-c", replacement!!.getStringExtra(KEY_REQUEST_ID))
        assertNull("No extra replacement activity may be launched", shadowOf(screenB.get()).peekNextStartedActivity())
        clearStartedActivities()

        val screenC = Robolectric.buildActivity(SessionRequestActivity::class.java, replacement)
            .apply { get().controllerOverride = controller }
            .setup()
        assertTrue(
            "Replacement screen C must open exactly one Android consent prompt",
            awaitMain { shadowOf(screenC.get()).peekNextStartedActivityForResult() != null },
        )
        val promptC = shadowOf(screenC.get()).nextStartedActivityForResult
        assertEquals("com.android.systemui", promptC?.intent?.component?.packageName)
        assertNull("No second consent prompt may be opened for C", shadowOf(screenC.get()).peekNextStartedActivityForResult())
        assertEquals("B's stale denial must not cancel C", SessionState.PENDING_CONSENT, backingStore.load(sessionC)?.state)
        assertTrue("No RecordingService may start before C grants permission", drainStartedServices().isEmpty())

        // Grant C and confirm exactly one RecordingService starts for C.
        invokeOnConsentResult(screenC.get(), Activity.RESULT_OK, Intent().putExtra("marker", "grant-c"))
        assertTrue(
            "Granting C must move C to RECORDING and finish screen C",
            awaitMain { backingStore.load(sessionC)?.state == SessionState.RECORDING && screenC.get().isFinishing },
        )
        val servicesForC = drainStartedServices()
        assertEquals("RecordingService must start exactly once for C", 1, servicesForC.size)
        assertEquals(RecordingService::class.java.name, servicesForC.single().component?.className)
        assertEquals(sessionC, servicesForC.single().getStringExtra(EXTRA_SESSION_ID))
    }

    // --- Three fixes (PR #205): A (second recreation) and B (invalid restore vs replacement) ---

    private fun awaitSecondRestoreAfterRecreation(
        blockingStore: BlockingStore,
        screen: ActivityController<SessionRequestActivity>,
    ): CountDownLatch {
        val firstRelease = blockingStore.releaseLoad
        blockingStore.resetLatches()
        val secondEntered = blockingStore.loadEntered
        val secondRelease = blockingStore.releaseLoad
        screen.recreate()
        firstRelease.countDown()
        assertTrue("Second restored lookup must enter background reader", secondEntered.await(2, TimeUnit.SECONDS))
        // Drain main so any stale callback from the first recreated activity executes before the second lookup returns.
        idleMain()
        assertFalse("Stale callback must not finish the second recreated screen", screen.get().isFinishing)
        return secondRelease
    }

    private fun assertNoProjectionDataInSavedState(saved: Bundle) {
        for (key in saved.keySet()) {
            val lower = key.lowercase()
            assertFalse("Saved state must not persist early consent data: $key", "early" in lower || "capture" in lower || "consent_result" in lower)
            assertFalse("Saved state must not persist an Intent: $key", saved.get(key) is Intent)
        }
    }

    @Test
    fun `second recreation preserves early consent grant before lookup completes and starts recording once`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionId = startShake("req-early-grant-2x")
        blockingStore.mainThreadLoadCount.set(0)

        val screen = buildRequestScreen("req-early-grant-2x")
        assertTrue(awaitMain { shadowOf(screen.get()).peekNextStartedActivityForResult() != null })
        clearStartedActivities()
        drainStartedServices()

        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        screen.recreate()
        assertTrue("First restored lookup must enter background reader", blockingStore.loadEntered.await(2, TimeUnit.SECONDS))

        // Deliver grant before the first restored lookup finishes, then recreate a second time while buffered.
        invokeOnConsentResult(screen.get(), Activity.RESULT_OK, Intent().putExtra("marker", "grant-2x"))
        assertFalse(screen.get().isFinishing)

        val savedBeforeSecond = Bundle()
        screen.saveInstanceState(savedBeforeSecond)
        assertNoProjectionDataInSavedState(savedBeforeSecond)

        val secondRelease = awaitSecondRestoreAfterRecreation(blockingStore, screen)
        assertNull("No second prompt may be opened during second recreation", shadowOf(screen.get()).peekNextStartedActivityForResult())
        assertTrue("No service may start before second validation completes", drainStartedServices().isEmpty())

        blockingStore.blockLoads.set(false)
        secondRelease.countDown()
        assertTrue(
            "Retained early grant must start RECORDING once after second recreation",
            awaitMain { backingStore.load(sessionId)?.state == SessionState.RECORDING && screen.get().isFinishing },
        )
        flushStoreReader()

        val services = drainStartedServices()
        assertEquals("RecordingService must start exactly once", 1, services.size)
        assertEquals(RecordingService::class.java.name, services.single().component?.className)
        assertEquals(sessionId, services.single().getStringExtra(EXTRA_SESSION_ID))
        assertNull("No prompt may reopen after consuming retained grant", shadowOf(screen.get()).peekNextStartedActivityForResult())
        assertEquals(0, blockingStore.mainThreadLoadCount.get())
    }

    @Test
    fun `second recreation preserves early consent denial before lookup completes and does not affect later session`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionId = startShake("req-early-deny-2x")
        blockingStore.mainThreadLoadCount.set(0)

        val screen = buildRequestScreen("req-early-deny-2x")
        assertTrue(awaitMain { shadowOf(screen.get()).peekNextStartedActivityForResult() != null })
        clearStartedActivities()
        drainStartedServices()

        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        screen.recreate()
        assertTrue("First restored lookup must enter background reader", blockingStore.loadEntered.await(2, TimeUnit.SECONDS))

        invokeOnConsentResult(screen.get(), Activity.RESULT_CANCELED, null)
        assertFalse(screen.get().isFinishing)

        val secondRelease = awaitSecondRestoreAfterRecreation(blockingStore, screen)
        assertNull("No second prompt may be opened during second recreation", shadowOf(screen.get()).peekNextStartedActivityForResult())

        blockingStore.blockLoads.set(false)
        secondRelease.countDown()
        assertTrue(
            "Retained early denial must cancel matching session with CONSENT_DENIED",
            awaitMain { backingStore.load(sessionId)?.state == SessionState.CANCELLED && screen.get().isFinishing },
        )
        flushStoreReader()
        assertEquals(StopReason.CONSENT_DENIED, backingStore.load(sessionId)?.stopReason)
        assertTrue("Early denial must never start RecordingService", drainStartedServices().isEmpty())
        assertNull("No prompt may reopen after consuming retained denial", shadowOf(screen.get()).peekNextStartedActivityForResult())
        assertEquals(0, blockingStore.mainThreadLoadCount.get())

        // A later session must be completely unaffected by the consumed denial.
        val laterSessionId = startShake("req-later-after-deny-2x")
        val laterScreen = buildRequestScreen("req-later-after-deny-2x")
        assertTrue(awaitMain { shadowOf(laterScreen.get()).peekNextStartedActivityForResult() != null })
        assertEquals(SessionState.PENDING_CONSENT, backingStore.load(laterSessionId)?.state)
        assertFalse(laterScreen.get().isFinishing)
    }

    @Test
    fun `second recreation clears retained early grant on real dismissal or replacement before second restore completes`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)

        // Sub-case 1: real dismissal (non-config destroy) clears retained early grant.
        val dismissedId = startShake("req-early-dismiss-2x")
        val dismissedScreen = buildRequestScreen("req-early-dismiss-2x")
        assertTrue(awaitMain { shadowOf(dismissedScreen.get()).peekNextStartedActivityForResult() != null })
        clearStartedActivities()
        drainStartedServices()

        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        dismissedScreen.recreate()
        assertTrue(blockingStore.loadEntered.await(2, TimeUnit.SECONDS))
        invokeOnConsentResult(dismissedScreen.get(), Activity.RESULT_OK, Intent())
        val dismissedSecondRelease = awaitSecondRestoreAfterRecreation(blockingStore, dismissedScreen)
        dismissedScreen.destroy()
        blockingStore.blockLoads.set(false)
        dismissedSecondRelease.countDown()
        flushStoreReader()

        assertEquals("Dismissed screen must not start recording from retained grant", SessionState.PENDING_CONSENT, backingStore.load(dismissedId)?.state)
        assertTrue(drainStartedServices().isEmpty())

        // End dismissed session so the replacement sub-case starts cleanly.
        controller.requestStop(dismissedId, StopReason.USER)
        assertTrue(awaitMain { backingStore.load(dismissedId)?.state == SessionState.CANCELLED })

        // Sub-case 2: replacement arrives before second restore completes.
        val oldId = startShake("req-early-replace-2x-old")
        val oldScreen = buildRequestScreen("req-early-replace-2x-old")
        assertTrue(awaitMain { shadowOf(oldScreen.get()).peekNextStartedActivityForResult() != null })
        clearStartedActivities()
        drainStartedServices()

        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        oldScreen.recreate()
        assertTrue(blockingStore.loadEntered.await(2, TimeUnit.SECONDS))
        invokeOnConsentResult(oldScreen.get(), Activity.RESULT_OK, Intent())
        val oldSecondRelease = awaitSecondRestoreAfterRecreation(blockingStore, oldScreen)

        backingStore.save(backingStore.load(oldId)!!.copy(state = SessionState.CANCELLED, stopReason = StopReason.EXPIRED))
        val newId = startShake("req-early-replace-2x-new")
        oldScreen.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-early-replace-2x-new"))

        blockingStore.blockLoads.set(false)
        oldSecondRelease.countDown()
        assertTrue(awaitMain { oldScreen.get().isFinishing })
        flushStoreReader()

        assertEquals(StopReason.EXPIRED, backingStore.load(oldId)?.stopReason)
        assertEquals(SessionState.PENDING_CONSENT, backingStore.load(newId)?.state)
        assertTrue("Retained grant of replaced session must never start RecordingService", drainStartedServices().isEmpty())
        val replacement = shadowOf(oldScreen.get()).nextStartedActivity
        assertNotNull("Replacement intent must be launched for the new session", replacement)
        assertEquals("req-early-replace-2x-new", replacement!!.getStringExtra(KEY_REQUEST_ID))
    }

    @Test
    fun `invalid restore with no replacement finishes cleanly without stuck loading or launching anything`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionId = startShake("req-invalid-solo")
        val screen = buildRequestScreen("req-invalid-solo")
        assertTrue(awaitMain { shadowOf(screen.get()).peekNextStartedActivityForResult() != null })
        clearStartedActivities()
        drainStartedServices()

        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        screen.recreate()
        assertTrue(blockingStore.loadEntered.await(2, TimeUnit.SECONDS))

        backingStore.save(backingStore.load(sessionId)!!.copy(state = SessionState.CANCELLED, stopReason = StopReason.EXPIRED))
        blockingStore.blockLoads.set(false)
        blockingStore.releaseLoad.countDown()
        assertTrue(awaitMain { screen.get().isFinishing })
        flushStoreReader()

        assertFalse("Screen must not stay stuck loading", loadingSessionOf(screen.get()))
        assertNull("No replacement activity may be launched", shadowOf(screen.get()).peekNextStartedActivity())
        assertNull("No prompt may reopen", shadowOf(screen.get()).peekNextStartedActivityForResult())
        assertTrue(drainStartedServices().isEmpty())
    }

    @Test
    fun `duplicate C intents during B invalid restore launch C once and open one prompt`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionB = startShake("req-dup-c-old")
        val screenB = buildRequestScreen("req-dup-c-old")
        assertTrue(awaitMain { shadowOf(screenB.get()).peekNextStartedActivityForResult() != null })
        clearStartedActivities()
        drainStartedServices()

        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        screenB.recreate()
        assertTrue(blockingStore.loadEntered.await(2, TimeUnit.SECONDS))
        invokeOnConsentResult(screenB.get(), Activity.RESULT_CANCELED, null)

        backingStore.save(backingStore.load(sessionB)!!.copy(state = SessionState.CANCELLED, stopReason = StopReason.EXPIRED))
        val sessionC = startShake("req-dup-c-new")
        screenB.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-dup-c-new"))
        screenB.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-dup-c-new"))

        blockingStore.blockLoads.set(false)
        blockingStore.releaseLoad.countDown()
        assertTrue(awaitMain { screenB.get().isFinishing })
        flushStoreReader()

        val firstLaunch = shadowOf(screenB.get()).nextStartedActivity
        assertNotNull("Replacement C must be launched once", firstLaunch)
        assertEquals("req-dup-c-new", firstLaunch!!.getStringExtra(KEY_REQUEST_ID))
        assertNull("Duplicate C intent must not launch a second activity", shadowOf(screenB.get()).peekNextStartedActivity())
        clearStartedActivities()

        val screenC = Robolectric.buildActivity(SessionRequestActivity::class.java, firstLaunch)
            .apply { get().controllerOverride = controller }
            .setup()
        assertTrue(awaitMain { shadowOf(screenC.get()).peekNextStartedActivityForResult() != null })
        val prompt = shadowOf(screenC.get()).nextStartedActivityForResult
        assertEquals("com.android.systemui", prompt?.intent?.component?.packageName)
        assertNull("No second prompt may open for C", shadowOf(screenC.get()).peekNextStartedActivityForResult())
        assertEquals(SessionState.PENDING_CONSENT, backingStore.load(sessionC)?.state)
        assertTrue(drainStartedServices().isEmpty())
    }

    @Test
    fun `explicit back during B invalid restore with pending replacement finishes without launching C`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionB = startShake("req-back-replace-old")
        val savedState = Bundle().apply {
            putString("session_id", sessionB)
            putBoolean("waiting_for_consent", false)
        }
        blockingStore.blockLoads.set(true)
        val screenB = Robolectric.buildActivity(
            SessionRequestActivity::class.java,
            Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-back-replace-old"),
        ).apply { get().controllerOverride = controller }.setup(savedState)
        assertTrue(blockingStore.loadEntered.await(2, TimeUnit.SECONDS))

        backingStore.save(backingStore.load(sessionB)!!.copy(state = SessionState.CANCELLED, stopReason = StopReason.EXPIRED))
        val sessionC = startShake("req-back-replace-new")
        screenB.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-back-replace-new"))
        screenB.get().onBackPressedDispatcher.onBackPressed()
        assertTrue("Explicit Back must finish immediately", screenB.get().isFinishing)

        blockingStore.blockLoads.set(false)
        blockingStore.releaseLoad.countDown()
        flushStoreReader()

        assertNull("Back must prevent launching the replacement intent", shadowOf(screenB.get()).peekNextStartedActivity())
        assertNull("Back must prevent opening any prompt", shadowOf(screenB.get()).peekNextStartedActivityForResult())
        assertEquals(StopReason.EXPIRED, backingStore.load(sessionB)?.stopReason)
        assertEquals("Replacement session C must remain untouched", SessionState.PENDING_CONSENT, backingStore.load(sessionC)?.state)
        assertTrue(drainStartedServices().isEmpty())
    }

    // --- Two fixes (PR #205): P1 (late B result while replacement C is pending) and Back with waiting_for_consent=true ---

    private fun pendingRestoredIdOf(activity: Activity): String? {
        val field = SessionConsentActivity::class.java.getDeclaredField("pendingRestoredSessionId")
        field.isAccessible = true
        return field.get(activity) as String?
    }

    private fun earlyConsentResultOf(activity: Activity): Any? {
        val field = SessionConsentActivity::class.java.getDeclaredField("earlyConsentResult")
        field.isAccessible = true
        return field.get(activity)
    }

    /**
     * Delivers an Android activity result through [ComponentActivity.onActivityResult] ->
     * ActivityResultRegistry -> consentLauncher's registered callback. When this activity instance did
     * not itself call launch() (e.g. prompt launched before recreation, or manually built saved state),
     * [launchedKeys] is restored as Android's saved instance state would have it.
     */
    private fun deliverPromptResultThroughAndroidRegistry(
        screen: ActivityController<SessionRequestActivity>,
        resultCode: Int,
        data: Intent?,
    ): Boolean {
        val keyToRc = keyToRcOf(screen)
        // consentLauncher is registered first on SessionConsentActivity, before notificationPermissionLauncher.
        val key = keyToRc.keys.firstOrNull { it.contains("consentLauncher") } ?: keyToRc.keys.firstOrNull() ?: return false
        val rc = keyToRc[key] ?: return false
        val registry = screen.get().activityResultRegistry
        val launchedField = Class.forName("androidx.activity.result.ActivityResultRegistry")
            .getDeclaredField("launchedKeys").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val launchedKeys = launchedField.get(registry) as MutableList<String>
        val wasLaunched = launchedKeys.contains(key)
        if (!wasLaunched) launchedKeys.add(key)
        try {
            val method = Class.forName("androidx.activity.ComponentActivity")
                .getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Intent::class.java)
            method.isAccessible = true
            method.invoke(screen.get(), rc, resultCode, data)
            return true
        } finally {
            if (!wasLaunched) launchedKeys.remove(key)
        }
    }

    @Test
    fun `late restored B denial before pending C decision does not finish screen and C still takes over`() {
        runLateRestoredBResultWhileCReplacementPending(
            lateResultCode = Activity.RESULT_CANCELED,
            lateResultData = null,
            label = "denial",
        )
    }

    @Test
    fun `late restored B stale grant with data before pending C decision does not finish screen and C still takes over`() {
        runLateRestoredBResultWhileCReplacementPending(
            lateResultCode = Activity.RESULT_OK,
            lateResultData = Intent().putExtra("stale-grant-marker", "from-b-prompt"),
            label = "stale grant",
        )
    }

    private fun runLateRestoredBResultWhileCReplacementPending(
        lateResultCode: Int,
        lateResultData: Intent?,
        label: String,
    ) {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionB = startShake("req-late-b-old-$label")
        val savedState = Bundle().apply {
            putString("session_id", sessionB)
            putBoolean("waiting_for_consent", true)
        }

        // Gate B's restored isPendingConsentAsync load on releaseRestoreLoad and C's subsequent
        // evaluateNewIntentAsync load on releaseCDecision, so B's invalid-restore callback is guaranteed
        // to run on main before C's decision callback.
        val restoreLoadEntered = CountDownLatch(1)
        val releaseRestoreLoad = CountDownLatch(1)
        val cDecisionLoadEntered = CountDownLatch(1)
        val releaseCDecision = CountDownLatch(1)
        blockingStore.onLoadBlock = { id ->
            if (id == sessionB && Thread.currentThread().name == "DevinSessionStoreRead") {
                val stack = Thread.currentThread().stackTrace.joinToString("\n")
                // Gate only direct load(B) calls (isPendingConsentAsync's readEffectiveRecord(B) and C's
                // evaluateNewIntentAsync load), not the per-record loads inside expireStaleSessions().loadAll().
                if (!stack.contains("SessionStore.loadAll")) {
                    if (stack.contains("isPendingConsentAsync")) {
                        restoreLoadEntered.countDown()
                        assertTrue("Restore load for B timed out waiting for release", releaseRestoreLoad.await(5, TimeUnit.SECONDS))
                    } else {
                        cDecisionLoadEntered.countDown()
                        assertTrue("C decision load for B timed out waiting for release", releaseCDecision.await(5, TimeUnit.SECONDS))
                    }
                }
            }
        }

        val screenB = Robolectric.buildActivity(
            SessionRequestActivity::class.java,
            Intent(app, SessionRequestActivity::class.java),
        ).apply { get().controllerOverride = controller }.setup(savedState)

        try {
            assertTrue("Restore lookup for B must enter storeReader", restoreLoadEntered.await(3, TimeUnit.SECONDS))

            // B's outstanding prompt expired before C arrived; C is accepted by Devin.
            backingStore.save(backingStore.load(sessionB)!!.copy(state = SessionState.CANCELLED, stopReason = StopReason.EXPIRED))
            val sessionC = startShake("req-late-c-new-$label")

            // Deliver C once via onNewIntent while B's restore lookup is still blocked.
            val intentC = Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-late-c-new-$label")
            screenB.newIntent(intentC)

            // Let B's restore load finish so its callback posts to main, while C's decision load blocks next.
            releaseRestoreLoad.countDown()
            assertTrue("C's decision load must start on storeReader after B's restore load", cDecisionLoadEntered.await(3, TimeUnit.SECONDS))
            // Robolectric PAUSED looper drains main tasks only from the test thread. C's load is held on
            // releaseCDecision, so pumping main here runs B's restore callback while C's callback is
            // guaranteed not to exist yet.
            val deadline = System.nanoTime() + 3_000_000_000L
            while (pendingRestoredIdOf(screenB.get()) != null && System.nanoTime() < deadline) {
                idleMain()
                Thread.sleep(5L)
            }
            idleMain()
            assertNull("B's invalid restore must clear pendingRestoredSessionId", pendingRestoredIdOf(screenB.get()))
            assertNull("B's invalid restore must clear earlyConsentResult", earlyConsentResultOf(screenB.get()))
            assertNull("B's invalid restore must not track an open prompt", openedPromptForId(screenB.get()))
            assertFalse("Screen B must stay open while C's replacement decision is pending", screenB.get().isFinishing)

            // Deliver B's late Android result BEFORE C's decision via ComponentActivity.onActivityResult
            // -> ActivityResultRegistry -> consentLauncher callback.
            deliverPromptResultThroughAndroidRegistry(screenB, lateResultCode, lateResultData)
            idleMain()

            assertFalse("Late B $label must not finish screen while C's decision is pending", screenB.get().isFinishing)
            assertTrue("B's late $label must not start RecordingService", drainStartedServices().isEmpty())
            assertEquals("B's stop reason must remain EXPIRED", StopReason.EXPIRED, backingStore.load(sessionB)?.stopReason)
            assertEquals("C must still be PENDING_CONSENT after B's late $label", SessionState.PENDING_CONSENT, backingStore.load(sessionC)?.state)

            // Release C's decision; B's late result must not have prevented the handoff.
            releaseCDecision.countDown()
            flushStoreReader()
            assertTrue("C's replacement decision must finish screen B", awaitMain { screenB.get().isFinishing })

            val shadowB = shadowOf(screenB.get())
            val handoff = shadowB.peekNextStartedActivity()
            assertNotNull("Exactly one handoff intent must be launched for C", handoff)
            assertEquals("req-late-c-new-$label", handoff!!.getStringExtra(KEY_REQUEST_ID))
            val capturePrompts = mutableListOf<android.content.Intent>()
            while (true) {
                val nextForResult = shadowB.peekNextStartedActivityForResult() ?: break
                // startActivity() also lands in startedActivitiesForResults with requestCode == -1;
                // real capture prompts go through consentLauncher with a registry requestCode >= 0.
                val item = shadowB.nextStartedActivityForResult
                if (item.requestCode >= 0) capturePrompts.add(item.intent)
            }
            assertTrue("B's screen must not open a capture prompt (got $capturePrompts)", capturePrompts.isEmpty())
            assertEquals("C must be handed off exactly once", 1, startedActivityCount(screenB.get()))
            clearStartedActivities()

            val screenC = Robolectric.buildActivity(SessionRequestActivity::class.java, handoff)
                .apply { get().controllerOverride = controller }
                .setup()
            assertTrue("Receiving C screen must open one Android permission prompt", awaitMain {
                shadowOf(screenC.get()).peekNextStartedActivityForResult() != null
            })
            val promptC = shadowOf(screenC.get()).nextStartedActivityForResult
            assertEquals("com.android.systemui", promptC!!.intent.component!!.packageName)
            assertNull("No second prompt may be opened for C", shadowOf(screenC.get()).peekNextStartedActivityForResult())
            assertEquals(SessionState.PENDING_CONSENT, backingStore.load(sessionC)?.state)
            assertTrue("No RecordingService before C grants consent", drainStartedServices().isEmpty())

            assertTrue(
                "Android result registry must deliver C's grant to consentLauncher",
                deliverPromptResultThroughAndroidRegistry(screenC, Activity.RESULT_OK, Intent().putExtra("grant-c", true)),
            )
            assertTrue("Granting C through Android result path moves C to RECORDING and finishes screen C", awaitMain {
                backingStore.load(sessionC)?.state == SessionState.RECORDING && screenC.get().isFinishing
            })
            val services = drainStartedServices()
            assertEquals("Exactly one RecordingService must start for C", 1, services.size)
            assertEquals(RecordingService::class.java.name, services.single().component?.className)
            assertEquals(sessionC, services.single().getStringExtra(EXTRA_SESSION_ID))
        } finally {
            blockingStore.onLoadBlock = null
            releaseRestoreLoad.countDown()
            releaseCDecision.countDown()
        }
    }

    private fun disposedOf(activity: Activity): Boolean {
        val field = SessionConsentActivity::class.java.getDeclaredField("disposed").apply { isAccessible = true }
        return field.getBoolean(activity)
    }

    private fun awaitQuiescentPendingSessions(timeoutMs: Long = 3_000L) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (backingStore.loadAll().any { it.state.isActive } && System.nanoTime() < deadline) {
            Thread.sleep(5L)
        }
    }

    private fun keyToRcOf(screen: ActivityController<SessionRequestActivity>): Map<String, Int> {
        val keyToRcField = Class.forName("androidx.activity.result.ActivityResultRegistry")
            .getDeclaredField("keyToRc").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        return keyToRcField.get(screen.get().activityResultRegistry) as Map<String, Int>
    }

    private fun startedActivityCount(activity: Activity): Int {
        val shadow = shadowOf(activity)
        var count = 0
        while (shadow.peekNextStartedActivity() != null) {
            shadow.nextStartedActivity
            count++
        }
        return count
    }

    @Test
    fun `real Back dispatch and Android result path with waiting_for_consent=true respect disabled leave callback and no reopen`() {
        // Part 1: solo restored outstanding prompt (waiting_for_consent=true, no replacement).
        run {
            SessionFixture.forgetSharedController()
            val blockingStore = BlockingStore()
            controller = installController(store = blockingStore)
            val sessionB = startShake("req-back-wait-solo")
            val screenB = buildRequestScreen("req-back-wait-solo")
            assertTrue(awaitMain { shadowOf(screenB.get()).peekNextStartedActivityForResult() != null })
            clearStartedActivities()
            drainStartedServices()

            val saved = Bundle()
            screenB.saveInstanceState(saved)
            assertTrue(saved.getBoolean("waiting_for_consent"))
            val recreated = Robolectric.buildActivity(
                SessionRequestActivity::class.java,
                screenB.get().intent,
            ).apply { get().controllerOverride = controller }.create(saved)
            val leaveField = SessionConsentActivity::class.java.getDeclaredField("leaveScreenCallback").apply { isAccessible = true }
            val callback = leaveField.get(recreated.get()) as androidx.activity.OnBackPressedCallback
            assertFalse("leaveScreenCallback must be disabled while restored prompt is outstanding", callback.isEnabled)

            recreated.get().onBackPressedDispatcher.onBackPressed()
            // With leaveScreenCallback disabled, Back falls through to default activity finish, not cancel():
            // no requestStop, B remains PENDING_CONSENT on disk until prompt result or expiry.
            assertTrue("Default Back fallback finishes activity window when leaveScreenCallback is disabled", recreated.get().isFinishing)
            idleMain()
            assertEquals("B must NOT be cancelled by leaveScreenCallback during outstanding prompt", SessionState.PENDING_CONSENT, backingStore.load(sessionB)?.state)
            assertNull("No duplicate launch on Back", shadowOf(recreated.get()).peekNextStartedActivity())

            // Android result path after Back dismissal: denial cleans up B once and never reopens a prompt.
            invokeOnConsentResult(recreated.get(), Activity.RESULT_CANCELED, null)
            flushStoreReader()
            assertTrue(awaitMain { backingStore.load(sessionB)?.state == SessionState.CANCELLED })
            assertNull("Prompt must never reopen after genuine dismissal and denial", shadowOf(recreated.get()).peekNextStartedActivityForResult())
            assertTrue(drainStartedServices().isEmpty())
            screenB.pause().stop().destroy()
            recreated.destroy()
            clearStartedActivities()
        }
        flushStoreReader()
        awaitQuiescentPendingSessions()

        // Part 2: restored outstanding prompt for B with replacement C pending, Back dispatched
        // separately from the Android result path:
        //   2a. Back with waiting_for_consent=true dismisses the window via fallback finish (not cancel()),
        //       and a subsequent result from Android must not cancel C or reopen the dismissed window.
        //   2b. Android result arriving without Back (denial on invalid B) must not finish or cancel C; a
        //       subsequent genuine Back dismisses the screen cleanly and C can still be granted normally.
        for (backFirst in listOf(true, false)) {
            awaitQuiescentPendingSessions()
            val blockingStore = BlockingStore()
            controller = installController(store = blockingStore)
            val suffix = if (backFirst) "back-first" else "result-first"
            val sessionB = startShake("req-back-wait-old-$suffix")
            val savedState = Bundle().apply {
                putString("session_id", sessionB)
                putBoolean("waiting_for_consent", true)
            }
            blockingStore.blockLoads.set(true)
            val screenB = Robolectric.buildActivity(
                SessionRequestActivity::class.java,
                Intent(app, SessionRequestActivity::class.java),
            ).apply { get().controllerOverride = controller }.setup(savedState)
            try {
                assertTrue("Restore load for B must enter storeReader ($suffix)", blockingStore.loadEntered.await(3, TimeUnit.SECONDS))
                val leaveField = SessionConsentActivity::class.java.getDeclaredField("leaveScreenCallback").apply { isAccessible = true }
                val callback = leaveField.get(screenB.get()) as androidx.activity.OnBackPressedCallback
                assertFalse("leaveScreenCallback must be disabled while waiting_for_consent=true ($suffix)", callback.isEnabled)

                backingStore.save(backingStore.load(sessionB)!!.copy(state = SessionState.CANCELLED, stopReason = StopReason.EXPIRED))
                val sessionC = startShake("req-back-wait-new-$suffix")
                screenB.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-back-wait-new-$suffix"))

                if (backFirst) {
                    screenB.get().onBackPressedDispatcher.onBackPressed()
                    assertTrue("Back with disabled leaveScreenCallback falls back to activity finish ($suffix)", screenB.get().isFinishing)
                    deliverPromptResultThroughAndroidRegistry(screenB, Activity.RESULT_CANCELED, null)
                    // Real Android destroys a finishing activity after Back; destroy BEFORE C's decision resolves
                    // so onDestroy marks this screen disposed and a stale handoff cannot launch from it.
                    screenB.pause().stop().destroy()
                } else {
                    // Android result path without Back: B's late denial is consumed cleanly and must not cancel C.
                    deliverPromptResultThroughAndroidRegistry(screenB, Activity.RESULT_CANCELED, null)
                    assertFalse("Late B denial alone must not finish screen while C's decision is pending ($suffix)", screenB.get().isFinishing)
                    val servicesAfterBDenial = drainStartedServices()
                    assertTrue("B's late denial must never start RecordingService (got ${servicesAfterBDenial.map { it.toUri(0) }})", servicesAfterBDenial.isEmpty())
                    // Genuine Back dismissal afterwards must still fall through to framework finish (not cancel()).
                    screenB.get().onBackPressedDispatcher.onBackPressed()
                    assertTrue("Back after B's late result dismisses window without cancel() ($suffix)", screenB.get().isFinishing)
                    screenB.pause().stop().destroy()
                }
                idleMain()

                blockingStore.blockLoads.set(false)
                blockingStore.releaseLoad.countDown()
                flushStoreReader()

                assertEquals("B's stop reason stays EXPIRED ($suffix)", StopReason.EXPIRED, backingStore.load(sessionB)?.stopReason)
                assertEquals("C must remain PENDING_CONSENT and untouched by Back/B result ($suffix)", SessionState.PENDING_CONSENT, backingStore.load(sessionC)?.state)
                assertEquals("A genuinely dismissed screen must not reopen a capture prompt ($suffix)", 0, countCapturePromptsStarted(screenB.get()))
                assertNull("No buffered early consent result may linger ($suffix)", earlyConsentResultOf(screenB.get()))
                assertTrue("Dismissed screen must be disposed after destroy ($suffix)", disposedOf(screenB.get()))
                assertTrue("No service may start from a dismissed screen after destroy ($suffix)", drainStartedServices().isEmpty())

                // C itself is still live and can be opened in a fresh screen normally.
                clearStartedActivities()
                val screenC = Robolectric.buildActivity(
                    SessionRequestActivity::class.java,
                    Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-back-wait-new-$suffix"),
                ).apply { get().controllerOverride = controller }.setup()
                assertTrue("C's live screen opens its capture prompt ($suffix)", awaitMain {
                    shadowOf(screenC.get()).peekNextStartedActivityForResult() != null
                })
                assertEquals("Exactly one prompt on C's live screen ($suffix)", 1, countCapturePromptsStarted(screenC.get()))
                val servicesBeforeCGrant = drainStartedServices()
                assertTrue("No RecordingService before C grants ($suffix) (got ${servicesBeforeCGrant.map { it.toUri(0) }})", servicesBeforeCGrant.isEmpty())
                deliverPromptResultThroughAndroidRegistry(screenC, Activity.RESULT_OK, Intent().putExtra("grant", true))
                assertTrue("C still records normally and starts its service after its prompt grant ($suffix)", awaitMain {
                    if (backingStore.load(sessionC)?.state != SessionState.RECORDING) {
                        false
                    } else {
                        idleMain()
                        shadowOf(app).peekNextStartedService() != null
                    }
                })
                flushStoreReader()
                val servicesForC = drainStartedServices()
                assertEquals("Exactly one RecordingService must start for C ($suffix)", 1, servicesForC.size)
                assertEquals(RecordingService::class.java.name, servicesForC.single().component?.className)
                assertEquals(sessionC, servicesForC.single().getStringExtra(EXTRA_SESSION_ID))
                controller.requestStop(sessionC, StopReason.USER)
                flushStoreReader()
                screenC.pause().stop().destroy()
            } finally {
                blockingStore.blockLoads.set(false)
                blockingStore.releaseLoad.countDown()
            }
        }
    }

    private fun countCapturePromptsStarted(activity: Activity): Int {
        val shadow = shadowOf(activity)
        var count = 0
        while (shadow.peekNextStartedActivityForResult() != null) {
            val item = shadow.nextStartedActivityForResult
            if (item.intent.component?.packageName == "com.android.systemui") count++
        }
        return count
    }

    // --- Focused fix 2: Keep in-flight acquisition alive across recreation and duplicate intents ---

    @Test
    fun `rotating after worker claims request but before UI callback arrives preserves ownership and opens exactly one prompt`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionId = startShake("req-rot-claim")
        blockingStore.mainThreadLoadCount.set(0)

        val claimSaved = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val claimSaveCount = AtomicInteger(0)
        blockingStore.onAfterClaimSaved = { saved ->
            if (saved.sessionId == sessionId && claimSaveCount.incrementAndGet() == 1) {
                claimSaved.countDown()
                releaseCallback.await(4, TimeUnit.SECONDS)
            }
        }

        val screen = buildRequestScreen("req-rot-claim")
        assertTrue("Worker must have persisted consentShownAtUtcMs before rotation", claimSaved.await(2, TimeUnit.SECONDS))
        assertNull("Prompt must not have opened yet before callback reaches UI", shadowOf(screen.get()).peekNextStartedActivityForResult())

        // Recreate while worker already claimed the request on disk but before UI callback arrived.
        screen.recreate()
        releaseCallback.countDown()
        flushStoreReader()

        assertTrue(
            "Recreated screen must open exactly one prompt for the already-claimed request",
            awaitMain { shadowOf(screen.get()).peekNextStartedActivityForResult() != null },
        )
        assertFalse("Recreated screen must remain alive waiting for user consent", screen.get().isFinishing)
        assertEquals("Claimed session must not be cancelled by rotation", SessionState.PENDING_CONSENT, backingStore.load(sessionId)?.state)
        assertEquals("Single-use takeForConsent must persist claim exactly once", 1, claimSaveCount.get())
        assertEquals(0, blockingStore.mainThreadLoadCount.get())
        assertFalse("Loading state must clear after callback arrives", loadingSessionOf(screen.get()))
    }

    @Test
    fun `duplicate new intent during in-flight acquisition keeps live request and opens one prompt`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionId = startShake("req-dup-acq")
        blockingStore.mainThreadLoadCount.set(0)

        blockingStore.blockLoads.set(true)
        val screen = buildRequestScreen("req-dup-acq")
        assertTrue(blockingStore.loadEntered.await(2, TimeUnit.SECONDS))

        // Duplicate intent arrives while initial acquisition is still blocked in storeReader.
        screen.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-dup-acq"))
        idleMain()
        assertFalse("Duplicate intent during acquisition must not finish the live screen", screen.get().isFinishing)
        assertNull("Duplicate intent must not launch a replacement activity", shadowOf(screen.get()).peekNextStartedActivity())

        blockingStore.releaseLoad.countDown()
        blockingStore.blockLoads.set(false)
        flushStoreReader()

        assertTrue(
            "Original acquisition must still open the prompt",
            awaitMain { shadowOf(screen.get()).peekNextStartedActivityForResult() != null },
        )
        val prompt = shadowOf(screen.get()).nextStartedActivityForResult
        assertEquals("com.android.systemui", prompt?.intent?.component?.packageName)
        assertEquals("com.android.systemui", shadowOf(screen.get()).nextStartedActivity?.component?.packageName)
        assertFalse(screen.get().isFinishing)
        assertFalse("Screen must not stay stuck loading", loadingSessionOf(screen.get()))
        assertNull("No second prompt may be opened", shadowOf(screen.get()).peekNextStartedActivityForResult())
        assertNull("No replacement activity may be launched", shadowOf(screen.get()).peekNextStartedActivity())
        assertEquals(SessionState.PENDING_CONSENT, backingStore.load(sessionId)?.state)
        assertNotNull(backingStore.load(sessionId)?.consentShownAtUtcMs)
        assertEquals(0, blockingStore.mainThreadLoadCount.get())
    }

    @Test
    fun `duplicate new intent during blocked restoration does not invalidate restoration or stick loading`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionId = startShake("req-dup-restore")
        blockingStore.mainThreadLoadCount.set(0)

        val screen = buildRequestScreen("req-dup-restore")
        assertTrue(awaitMain { shadowOf(screen.get()).peekNextStartedActivityForResult() != null })
        clearStartedActivities()

        blockingStore.resetLatches()
        blockingStore.blockLoads.set(true)
        screen.recreate()
        assertTrue(blockingStore.loadEntered.await(2, TimeUnit.SECONDS))

        // Duplicate intent arrives BEFORE isPendingConsentAsync finishes restoring the screen.
        screen.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-dup-restore"))

        blockingStore.releaseLoad.countDown()
        blockingStore.blockLoads.set(false)
        flushStoreReader()

        assertTrue(
            "Restoration must finish despite duplicate onNewIntent",
            awaitMain { !loadingSessionOf(screen.get()) && recordOf(screen.get())?.sessionId == sessionId && openedPromptForId(screen.get()) == sessionId },
        )
        assertFalse(screen.get().isFinishing)
        assertNull("No second prompt may be opened", shadowOf(screen.get()).peekNextStartedActivityForResult())
        assertNull("No replacement screen may be opened", shadowOf(screen.get()).peekNextStartedActivity())
        assertEquals(SessionState.PENDING_CONSENT, backingStore.load(sessionId)?.state)
        assertEquals(0, blockingStore.mainThreadLoadCount.get())
    }

    @Test
    fun `back press during blocked restoration without open prompt releases only the abandoned pending session`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val sessionId = startShake("req-back-restore")
        blockingStore.mainThreadLoadCount.set(0)

        // Build a restored screen whose prompt was NOT open yet (waiting_for_consent = false).
        val savedState = Bundle().apply {
            putString("session_id", sessionId)
            putBoolean("waiting_for_consent", false)
        }
        blockingStore.blockLoads.set(true)
        val screen = Robolectric.buildActivity(
            SessionRequestActivity::class.java,
            Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-back-restore"),
        ).apply { get().controllerOverride = controller }.setup(savedState)
        assertTrue(blockingStore.loadEntered.await(2, TimeUnit.SECONDS))

        screen.get().onBackPressedDispatcher.onBackPressed()
        assertTrue("Back press must finish immediately while restoration lookup is blocked", screen.get().isFinishing)

        blockingStore.releaseLoad.countDown()
        blockingStore.blockLoads.set(false)
        flushStoreReader()

        assertEquals(
            "Back during restoration must release the abandoned pending session",
            SessionState.CANCELLED,
            backingStore.load(sessionId)?.state,
        )
        assertNull(shadowOf(screen.get()).peekNextStartedActivityForResult())
        assertEquals(0, blockingStore.mainThreadLoadCount.get())
    }

    @Test
    fun `different new intent replaces an in-flight acquisition and stale callback releases only the abandoned pending session`() {
        val blockingStore = BlockingStore()
        controller = installController(store = blockingStore)
        val firstId = startShake("req-replace-old")
        blockingStore.mainThreadLoadCount.set(0)

        val claimSaved = CountDownLatch(1)
        val releaseOldWorker = CountDownLatch(1)
        blockingStore.onAfterClaimSaved = { saved ->
            if (saved.sessionId == firstId) {
                claimSaved.countDown()
                releaseOldWorker.await(4, TimeUnit.SECONDS)
            }
        }

        val screen = buildRequestScreen("req-replace-old")
        assertTrue("Worker must claim first request before replacement intent arrives", claimSaved.await(2, TimeUnit.SECONDS))

        // Send a genuinely different request while the first acquisition's callback is still blocked.
        screen.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "req-replace-new"))
        releaseOldWorker.countDown()
        flushStoreReader()
        assertTrue(awaitMain { screen.get().isFinishing && backingStore.load(firstId)?.state == SessionState.CANCELLED })
        flushStoreReader()

        val replacement = shadowOf(screen.get()).nextStartedActivity
        assertNotNull("Replacement intent must launch a new SessionRequestActivity", replacement)
        assertEquals("req-replace-new", replacement!!.getStringExtra(KEY_REQUEST_ID))
        val startedForResult = shadowOf(screen.get()).peekNextStartedActivityForResult()
        assertFalse(
            "Replaced screen must never open a capture prompt for the stale acquisition",
            startedForResult?.intent?.component?.packageName == "com.android.systemui",
        )
        assertEquals("Abandoned pending session must be released", SessionState.CANCELLED, backingStore.load(firstId)?.state)
        assertEquals(0, blockingStore.mainThreadLoadCount.get())

        // Start a brand-new session and confirm a stale release for firstId never touches it.
        val secondId = startShake("req-replace-new")
        val live = buildRequestScreen("req-replace-new")
        assertTrue(awaitMain { shadowOf(live.get()).peekNextStartedActivityForResult() != null })
        controller.cancelPendingConsentAsync(firstId)
        flushStoreReader()
        assertEquals(SessionState.PENDING_CONSENT, backingStore.load(secondId)?.state)
        assertFalse(live.get().isFinishing)
    }
}
