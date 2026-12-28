package com.khosravi.devin.present.session

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import com.khosravi.devin.present.data.AppPref
import com.khosravi.devin.present.session.SessionContract.EXTRA_SESSION_ID
import com.khosravi.devin.present.session.SessionContract.KEY_REQUEST_ID
import com.khosravi.devin.present.session.SessionContract.KEY_SESSION_ID
import com.khosravi.devin.present.session.SessionContract.KEY_STATUS
import com.khosravi.devin.present.testing.DevinDbFixture
import com.khosravi.devin.present.testing.ProviderFixture
import com.khosravi.devin.present.testing.ScreenTestApplication
import com.khosravi.devin.present.testing.SessionFixture
import com.khosravi.devin.present.testing.SessionFixture.CLIENT
import com.khosravi.devin.present.testing.SessionFixture.CLIENT_UID
import com.khosravi.devin.present.testing.SessionFixture.OTHER_CLIENT
import com.khosravi.devin.present.testing.SessionRequestFixture
import com.khosravi.devin.present.testing.SessionRequestFixture.REQUEST_ID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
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
import org.robolectric.shadows.ShadowActivity

/**
 * Devin's two consent screens, with the sessions in real files.
 *
 * The request screen is the one any app can open, so what it accepts is checked here first:
 * it takes one thing, the id of a request Devin already accepted. The rest is what both screens
 * do with Android's capture prompt, which Robolectric records without opening.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = ScreenTestApplication::class)
class SessionConsentTest {

    private lateinit var app: Application
    private lateinit var controller: SessionController

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        SessionFixture.forgetSharedController()
        ProviderFixture.register()
        DevinDbFixture.useInMemory(app)
        ProviderFixture.putClient(app, CLIENT)
        shadowOf(app.packageManager).setPackagesForUid(CLIENT_UID, CLIENT)
        controller = SessionController.get(app)
    }

    @After
    fun tearDown() {
        DevinDbFixture.resetSingleton()
    }

    /** A request a client app sent, as Devin accepted it: a session that waits for consent. */
    private fun startShakeSession(): String {
        val response = controller.startFromRequest(SessionRequestFixture.request(), CLIENT_UID)
        assertEquals(SessionContract.STATUS_OK, response.getString(KEY_STATUS))
        return response.getString(KEY_SESSION_ID)!!
    }

    /** Opens the request screen the way a client app does: for [requestId], and with nothing else. */
    private fun openRequestScreen(requestId: String?, configure: Intent.() -> Unit = {}): ActivityController<SessionRequestActivity> {
        val controllerToUse = controller
        val screen = Robolectric.buildActivity(
            SessionRequestActivity::class.java,
            Intent(app, SessionRequestActivity::class.java).apply {
                putExtra(KEY_REQUEST_ID, requestId)
                configure()
            },
        ).apply { get().controllerOverride = controllerToUse }.setup()
        // Do not consume nextStartedActivityForResult while polling: assertions read it below.
        awaitMain {
            screen.get().isFinishing ||
                controllerToUse.sessions().any { it.consentShownAtUtcMs != null }
        }
        return screen
    }

    private fun openStartScreen(configure: Intent.() -> Unit = {}): ActivityController<SessionStartActivity> =
        Robolectric.buildActivity(SessionStartActivity::class.java, Intent(app, SessionStartActivity::class.java).apply(configure)).apply { get().controllerOverride = controller }.setup().also { screen ->
            val deadline = System.nanoTime() + 2_000_000_000L
            while (!screen.get().isFinishing && controller.activeSession()?.consentShownAtUtcMs == null && System.nanoTime() < deadline) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                Thread.sleep(10L)
            }
            shadowOf(android.os.Looper.getMainLooper()).idle()
        }

    private fun record(sessionId: String): SessionRecord = controller.session(sessionId)!!

    /** Bounded main-looper polling so async callbacks posted to the main thread are observed deterministically. */
    private fun awaitMain(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            if (condition()) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                return true
            }
            Thread.sleep(10L)
        }
        shadowOf(android.os.Looper.getMainLooper()).idle()
        return condition()
    }

    /**
     * Android hands the answer of a started activity to this screen. Robolectric keeps the prompts
     * all screens started in one list, so a test reads each prompt where that screen was opened.
     */
    private fun answer(screen: Activity, prompt: ShadowActivity.IntentForResult, resultCode: Int, data: Intent?) {
        shadowOf(screen).receiveResult(prompt.intent, resultCode, data)
    }

    // --- What the screens are, and who can open them ---

    @Test
    fun `only the request screen can be opened by another app`() {
        val manager = app.packageManager
        fun activityIsExported(type: Class<*>) = manager.getActivityInfo(ComponentName(app, type), 0).exported

        assertTrue(activityIsExported(SessionRequestActivity::class.java))
        assertFalse(activityIsExported(SessionStartActivity::class.java))
        assertFalse(activityIsExported(SessionActivity::class.java))
        assertFalse(manager.getServiceInfo(ComponentName(app, RecordingService::class.java), 0).exported)
        assertFalse(manager.getReceiverInfo(ComponentName(app, SessionActionReceiver::class.java), 0).exported)
    }

    // --- The request screen: the public entry point ---

    @Test
    fun `an empty or unknown request id opens no prompt and starts nothing`() {
        listOf(null, "", "   ", "no-such-request").forEach { requestId ->
            val screen = openRequestScreen(requestId)
            assertTrue("A request id of <$requestId> was answered", screen.get().isFinishing)
            assertNull("A prompt was opened for <$requestId>", shadowOf(screen.get()).nextStartedActivityForResult)
        }
        assertTrue(controller.sessions().isEmpty())
    }

    @Test
    fun `a session id takes no session on the public path`() {
        val sessionId = startShakeSession()
        val before = record(sessionId)

        val screen = openRequestScreen(null) { putExtra(EXTRA_SESSION_ID, sessionId) }

        assertTrue(screen.get().isFinishing)
        assertNull(shadowOf(screen.get()).nextStartedActivityForResult)
        assertEquals(before, record(sessionId))
    }

    @Test
    fun `an accepted request opens Android's capture prompt at once`() {
        val sessionId = startShakeSession()

        val screen = openRequestScreen(REQUEST_ID)

        assertFalse(screen.get().isFinishing)
        val prompt = shadowOf(screen.get()).nextStartedActivityForResult
        assertNotNull(prompt)
        assertEquals("com.android.systemui", prompt!!.intent.component!!.packageName)
        assertEquals(SessionState.PENDING_CONSENT, record(sessionId).state)
        assertNotNull(record(sessionId).consentShownAtUtcMs)
    }

    @Test
    fun `a request opens Android's prompt once`() {
        val sessionId = startShakeSession()
        val screen = openRequestScreen(REQUEST_ID)
        assertNotNull("The accepted request did not open the prompt", shadowOf(screen.get()).nextStartedActivityForResult)
        assertTrue(awaitMain { record(sessionId).consentShownAtUtcMs != null })
        val taken = record(sessionId)

        // The same request arrives again, as when the client app sent it twice.
        val again = openRequestScreen(REQUEST_ID)

        assertTrue(again.get().isFinishing)
        assertNull("The request opened a second prompt", shadowOf(again.get()).nextStartedActivityForResult)
        assertEquals(taken, record(sessionId))
    }

    // --- A request that reaches a screen left open ---

    /** A second request, accepted while no session is active, and the id of its session. */
    private fun secondShakeRequest(requestId: String): String =
        controller.startFromRequest(SessionRequestFixture.request(requestId = requestId), CLIENT_UID)
            .getString(KEY_SESSION_ID)!!

    @Test
    fun `a new request that reaches a screen left open is asked for by a new screen`() {
        val first = startShakeSession()
        val screen = openRequestScreen(REQUEST_ID)
        assertNotNull(shadowOf(screen.get()).nextStartedActivityForResult)
        // Android's prompt is the last activity this screen started.
        assertNotNull(shadowOf(screen.get()).nextStartedActivity)
        // Android's prompt of the first session was closed while this screen stayed in the background:
        // its answer reaches the screen only when it comes to the front, or never. The first session
        // ended meanwhile, so Devin accepts a new request, and Android hands it to the open screen.
        controller.onConsentDenied(first, declined = false)
        val secondId = "0c9b8a7d-6e5f-4321-9fed-cba987654321"
        val second = secondShakeRequest(secondId)

        screen.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, secondId))

        // The open screen steps aside for a new one, which asks for the new session.
        assertTrue("The screen of the ended session stayed open", awaitMain { screen.get().isFinishing })
        val reopened = shadowOf(screen.get()).nextStartedActivity
        assertNotNull("No new screen was opened for the request", reopened)
        assertEquals(SessionRequestActivity::class.java.name, reopened!!.component!!.className)
        assertEquals(secondId, reopened.getStringExtra(KEY_REQUEST_ID))
        assertEquals(SessionState.PENDING_CONSENT, record(second).state)
        assertNull("The screen that stepped aside asked for the new session", record(second).consentShownAtUtcMs)

        val fresh = Robolectric.buildActivity(SessionRequestActivity::class.java, reopened).apply { get().controllerOverride = controller }.setup()
        assertTrue(awaitMain { fresh.get().isFinishing || record(second).consentShownAtUtcMs != null })
        assertNotNull("The new screen opened no prompt", shadowOf(fresh.get()).nextStartedActivityForResult)
        assertEquals(second, controller.activeSession()!!.sessionId)
    }

    @Test
    fun `the answer of the old prompt that reaches the screen which stepped aside ends nothing`() {
        val first = startShakeSession()
        val screen = openRequestScreen(REQUEST_ID)
        val prompt = shadowOf(screen.get()).nextStartedActivityForResult!!
        controller.onConsentDenied(first, declined = false)
        val second = secondShakeRequest("0c9b8a7d-6e5f-4321-9fed-cba987654321")

        screen.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, "0c9b8a7d-6e5f-4321-9fed-cba987654321"))
        // The answer of the first prompt arrives when the old screen comes to the front, after the new one took over.
        answer(screen.get(), prompt, Activity.RESULT_CANCELED, null)

        assertEquals(SessionState.PENDING_CONSENT, record(second).state)
        assertNull("The old screen asked for a recording service", shadowOf(app).nextStartedService)
    }

    @Test
    fun `a screen whose session still waits for consent keeps it`() {
        val sessionId = startShakeSession()
        val screen = openRequestScreen(REQUEST_ID)
        assertNotNull(shadowOf(screen.get()).nextStartedActivityForResult)
        assertNotNull(shadowOf(screen.get()).nextStartedActivity)

        // The request is sent again, or the screen is opened once more from its task.
        screen.newIntent(Intent(app, SessionRequestActivity::class.java).putExtra(KEY_REQUEST_ID, REQUEST_ID))

        assertFalse(screen.get().isFinishing)
        assertNull("A second prompt was opened", shadowOf(screen.get()).nextStartedActivityForResult)
        assertNull("A second screen was opened", shadowOf(screen.get()).nextStartedActivity)
        assertEquals(SessionState.PENDING_CONSENT, record(sessionId).state)
    }

    @Test
    fun `a screen left while the prompt is open gives the same answer as one that stayed`() {
        val sessionId = startShakeSession()
        val screen = openRequestScreen(REQUEST_ID)
        val prompt = shadowOf(screen.get()).nextStartedActivityForResult!!

        // The screen is recreated while Android's prompt is open, as after a rotation.
        screen.recreate()
        val recreated = screen.get()
        answer(recreated, prompt, Activity.RESULT_CANCELED, null)

        assertTrue(awaitMain { record(sessionId).state == SessionState.CANCELLED })
        assertEquals(StopReason.CONSENT_DENIED, record(sessionId).stopReason)
        assertTrue(recreated.isFinishing)
    }

    @Test
    fun `an approval arrives at a screen recreated while the prompt was open`() {
        val sessionId = startShakeSession()
        val screen = openRequestScreen(REQUEST_ID)
        val prompt = shadowOf(screen.get()).nextStartedActivityForResult!!

        // Save state explicitly while the prompt is open so recreation restores the restored-session path.
        screen.saveInstanceState(Bundle())
        screen.recreate()
        val restoredOk = awaitMain { !screen.get().isFinishing }
        assertTrue(restoredOk)
        // The recreated screen did not ask again: Android's prompt is still the one started before.
        assertNull(shadowOf(screen.get()).nextStartedActivityForResult)
        answer(screen.get(), prompt, Activity.RESULT_OK, Intent("screen-capture-permission"))

        // The recreated screen asked for Devin's recording service, for the same session.
        val hasService = awaitMain { shadowOf(app).peekNextStartedService() != null }
        org.junit.Assert.assertTrue("hasService=$hasService state=${record(sessionId)} finishing=${screen.get().isFinishing}", hasService)
        val service = shadowOf(app).nextStartedService
        assertNotNull("The recording service was not asked to start", service)
        assertEquals(sessionId, service!!.getStringExtra(EXTRA_SESSION_ID))
        assertNotEquals(SessionState.PENDING_CONSENT, record(sessionId).state)
    }

    // --- Devin's own start screen ---

    @Test
    fun `Devin's start screen records the app picked in Devin, whatever its intent says`() {
        AppPref(app).sessionTestClientId = CLIENT

        val screen = openStartScreen { putExtra("package", OTHER_CLIENT) }
        val session = record(controller.activeSession()!!.sessionId)

        assertEquals(SessionSource.NOTIFICATION, session.source)
        assertEquals(CLIENT, session.clientPackage)
        assertFalse(screen.get().isFinishing)
        // Start screen asks first: no prompt is open until the tester presses Start.
        assertNull(shadowOf(screen.get()).nextStartedActivityForResult)
    }

    @Test
    fun `Devin's start screen starts nothing when no app was picked`() {
        AppPref(app).sessionTestClientId = null

        val screen = openStartScreen()

        assertTrue(screen.get().isFinishing)
        assertTrue(controller.sessions().isEmpty())
    }

    @Test
    fun `leaving Devin's start screen gives the session back`() {
        AppPref(app).sessionTestClientId = CLIENT
        val screen = openStartScreen()
        val sessionId = controller.activeSession()!!.sessionId

        screen.get().onBackPressedDispatcher.onBackPressed()

        assertTrue(awaitMain { record(sessionId).state == SessionState.CANCELLED })
        assertEquals(StopReason.USER, record(sessionId).stopReason)
        assertNull(controller.activeSession())
        assertTrue(screen.get().isFinishing)
    }

    @Test
    fun `Devin's start screen comes back from a rotation with the same session`() {
        AppPref(app).sessionTestClientId = CLIENT
        val screen = openStartScreen()
        val sessionId = controller.activeSession()!!.sessionId

        screen.saveInstanceState(Bundle())
        screen.recreate()

        assertEquals(1, controller.sessions().size)
        assertEquals(sessionId, controller.activeSession()!!.sessionId)
        assertFalse(screen.get().isFinishing)
    }

    @Test
    fun `Devin's start screen does not block onCreate on the main thread when client lookup is slow and cancels if closed early`() {
        AppPref(app).sessionTestClientId = CLIENT
        val lookupStarted = java.util.concurrent.CountDownLatch(1)
        val releaseLookup = java.util.concurrent.CountDownLatch(1)
        val blockedMainThread = java.util.concurrent.atomic.AtomicBoolean(false)

        val slowController = SessionController(
            app,
            registeredClients = {
                lookupStarted.countDown()
                releaseLookup.await(3, java.util.concurrent.TimeUnit.SECONDS)
                setOf(CLIENT)
            },
        )
        val instanceField = SessionController::class.java.getDeclaredField("instance").apply { isAccessible = true }
        instanceField.set(null, slowController)
        controller = slowController

        val watchdog = Thread {
            try {
                Thread.sleep(500L)
                if (releaseLookup.count > 0) {
                    blockedMainThread.set(true)
                    releaseLookup.countDown()
                }
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; start() }

        val screen = Robolectric.buildActivity(SessionStartActivity::class.java, Intent(app, SessionStartActivity::class.java)).apply { get().controllerOverride = slowController }.setup()
        watchdog.interrupt()

        assertFalse("SessionStartActivity.onCreate blocked the main thread waiting for client lookup", blockedMainThread.get())
        assertTrue("Background client lookup did not start", lookupStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))

        // User backs out while lookup is still in flight: no orphan active session may remain once lookup finishes.
        screen.get().onBackPressedDispatcher.onBackPressed()
        assertTrue(screen.get().isFinishing)
        releaseLookup.countDown()
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(15L)
        }
        assertNull("Closing SessionStartActivity during slow startup left an orphan active session", controller.activeSession())
    }
}
