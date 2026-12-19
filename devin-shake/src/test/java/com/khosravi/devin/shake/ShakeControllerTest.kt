package com.khosravi.devin.shake

import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * [ShakeController] against a stand-in for the Devin App. Each test follows the real sequence:
 * a shake on the controller thread, Devin's answer, the start of the consent screen on the main
 * thread, then the follow of the session.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShakeControllerTest {

    private lateinit var app: Application
    private lateinit var controller: ShakeController
    private val listener = RecordingListener()
    private val provider = FakeDevinProvider()

    /** Stands for an Activity of the host app. It keeps the intents it is asked to start. */
    class HostActivity : Activity() {
        val started = CopyOnWriteArrayList<Intent>()

        /** Thrown by the next start, as when the screen that is started is gone or not allowed. */
        var startFailure: RuntimeException? = null

        override fun startActivity(intent: Intent) {
            startFailure?.let { throw it }
            started += intent
        }
    }

    private val hostActivity = Robolectric.buildActivity(HostActivity::class.java).get()
    private val accelerometer = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        FakeDevinProvider.register(provider, app)
        installDevin()
        addAccelerometer()
        controller = ShakeController(app, DevinShakeConfig(HOST_BUILD_LABEL, listener))
        controller.start()
    }

    @After
    fun tearDown() {
        controller.stop()
    }

    // --- What the device and Devin are ---

    @Test
    fun `no request is sent while Devin is not installed`() {
        removeDevin()
        resumeHost()

        shake()

        assertEquals(listOf(DevinShakeEvent.REASON_DEVIN_NOT_INSTALLED), listener.failures.map { it.reason })
        assertTrue("nothing is sent to an app that cannot take a request", provider.calls.isEmpty())
    }

    @Test
    fun `no request is sent while Devin is older than session recording`() {
        removeDevin()
        installDevin(withConsentScreen = false)
        resumeHost()

        shake()

        assertEquals(listOf(DevinShakeEvent.REASON_DEVIN_OUTDATED), listener.failures.map { it.reason })
        assertTrue(provider.calls.isEmpty())
    }

    @Test
    fun `a device without an accelerometer reports it once`() {
        shadowOf(app.getSystemService(SensorManager::class.java)).removeSensor(accelerometer)

        resumeHost()
        pauseHost()
        resumeHost()

        assertEquals(listOf(DevinShakeEvent.REASON_NO_ACCELEROMETER), listener.failures.map { it.reason })
        assertTrue(provider.calls.isEmpty())
    }

    // --- Requests ---

    @Test
    fun `a shake in the foreground sends one request and starts Devin's consent screen`() {
        resumeHost()

        shake()
        settle()

        val start = provider.starts.single()
        assertEquals(SessionContract.METHOD_START, start.method)
        assertFalse("the request is sent off the main thread", start.onMainThread)
        val requestId = start.requestId!!
        val intent = hostActivity.started.single()
        assertEquals(SessionContract.SESSION_COMPONENT, intent.component)
        assertEquals(requestId, intent.getStringExtra(SessionContract.KEY_REQUEST_ID))
        assertTrue("the shake is reported first", listener.all.first() is DevinShakeEvent.ShakeDetected)
        assertEquals(requestId, listener.launches.single().requestId)
        assertEquals("session-1", listener.launches.single().sessionId)
    }

    @Test
    fun `rapid shakes send one request at most`() {
        resumeHost()

        repeat(5) { shake() }
        settle()

        assertEquals(1, provider.starts.size)
        assertEquals(1, hostActivity.started.size)
    }

    @Test
    fun `nothing is sent while the host is in the background`() {
        resumeHost()
        pauseHost()

        shake()

        assertTrue(provider.calls.isEmpty())
        assertTrue(listener.all.isEmpty())
    }

    @Test
    fun `a rejected request is reported as a protocol status, not as a session state`() {
        resumeHost()
        provider.start = { FakeDevinProvider.rejected(SessionContract.STATUS_DUPLICATE, "Session s is recording") }

        shake()
        settle()

        val rejection = listener.rejections.single()
        assertEquals(SessionContract.STATUS_DUPLICATE, rejection.status)
        assertEquals("Session s is recording", rejection.detail)
        assertTrue("nothing is started and nothing is followed", hostActivity.started.isEmpty())
        assertTrue(provider.states.isEmpty())
    }

    @Test
    fun `a request Devin does not answer is a failure, and no consent screen is started`() {
        resumeHost()

        // No answer at all, then an answer that carries no status.
        provider.start = { null }
        shake()
        assertEquals(listOf(DevinShakeEvent.REASON_REQUEST_FAILED), listener.failures.map { it.reason })

        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        provider.start = { Bundle() }
        shake()

        assertEquals(2, listener.failures.size)
        assertEquals(List(2) { DevinShakeEvent.REASON_REQUEST_FAILED }, listener.failures.map { it.reason })
        assertTrue(listener.rejections.isEmpty())
        assertTrue(hostActivity.started.isEmpty())
    }

    @Test
    fun `after a failure, a new request waits for the cooldown`() {
        resumeHost()
        removeDevin()
        shake()
        assertEquals(1, listener.failures.size)

        // Devin is installed again, but the cooldown that follows a failure is not over.
        installDevin()
        shake()
        assertTrue("no request during the cooldown", provider.calls.isEmpty())

        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        shake()
        settle()

        assertEquals(1, provider.starts.size)
        assertEquals(1, listener.launches.size)
    }

    @Test
    fun `an accepted request whose consent screen cannot open is cancelled off the main thread`() {
        resumeHost()
        hostActivity.startFailure = ActivityNotFoundException("Devin's consent screen")

        shake()
        settle()

        assertEquals(listOf(DevinShakeEvent.REASON_DEVIN_ACTIVITY_MISSING), listener.failures.map { it.reason })
        assertRequestCancelled(provider.starts.single())
        assertTrue(listener.launches.isEmpty())
    }

    @Test
    fun `an accepted request whose consent screen refuses to open is given back once, and a shake may ask again`() {
        resumeHost()
        hostActivity.startFailure = SecurityException("Permission Denial: starting the consent screen")

        shake()
        settle()

        assertEquals(listOf(DevinShakeEvent.REASON_DEVIN_ACTIVITY_RESTRICTED), listener.failures.map { it.reason })
        assertRequestCancelled(provider.starts.single())
        assertTrue(listener.launches.isEmpty())
        assertTrue("nothing is followed", provider.states.isEmpty())

        hostActivity.startFailure = null
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        shake()
        settle()

        assertEquals("a new shake sends a new request", 2, provider.starts.size)
        assertEquals(1, listener.launches.size)
        assertEquals(1, hostActivity.started.size)
        assertEquals("the refusal is reported once", 1, listener.failures.size)
    }

    @Test
    fun `a consent screen that fails to open in another way is given back too`() {
        resumeHost()
        hostActivity.startFailure = IllegalStateException("The consent screen did not start")

        shake()
        settle()

        assertEquals(listOf(DevinShakeEvent.REASON_DEVIN_ACTIVITY_RESTRICTED), listener.failures.map { it.reason })
        assertRequestCancelled(provider.starts.single())
        assertTrue(listener.launches.isEmpty())
    }

    @Test
    fun `an accepted request is given back when the resumed Activity is finishing`() {
        resumeHost()
        hostActivity.finish()

        shake()
        settle()

        assertEquals(listOf(DevinShakeEvent.REASON_HOST_NOT_IN_FOREGROUND), listener.failures.map { it.reason })
        assertRequestCancelled(provider.starts.single())
        assertTrue(listener.launches.isEmpty())
        assertTrue("nothing is started from a finishing Activity", hostActivity.started.isEmpty())
    }

    // --- The session the request became ---

    @Test
    fun `an active session keeps shakes from asking again`() {
        resumeHost()
        shake()
        settle()
        provider.state = { FakeDevinProvider.sessionState("recording") }

        // The tester comes back to the host while Devin still records.
        pauseHost()
        resumeHost()
        awaitEvent { provider.states.isNotEmpty() }
        shake()

        assertEquals(1, provider.starts.size)
        assertTrue(listener.sessionStates.isEmpty())
    }

    @Test
    fun `a session that is over is reported, and a shake may ask again`() {
        resumeHost()
        shake()
        settle()
        provider.state = { FakeDevinProvider.sessionState("cancelled") }

        pauseHost()
        resumeHost()
        awaitEvent { listener.sessionStates.isNotEmpty() }
        shake()

        assertEquals(listOf("cancelled"), listener.sessionStates.map { it.state })
        assertEquals("a new shake sends a new request", 2, provider.starts.size)
        assertNotEquals(provider.starts[0].requestId, provider.starts[1].requestId)
    }

    @Test
    fun `a protocol error while following is a rejection, not a session state`() {
        resumeHost()
        shake()
        settle()
        provider.state = { FakeDevinProvider.rejected(SessionContract.STATUS_OUTDATED, "Update Devin") }

        pauseHost()
        resumeHost()
        awaitEvent { listener.rejections.isNotEmpty() }

        assertEquals(listOf(SessionContract.STATUS_OUTDATED), listener.rejections.map { it.status })
        assertTrue(listener.sessionStates.isEmpty())
    }

    @Test
    fun `Devin that stops answering ends the follow, and a shake may ask again`() {
        resumeHost()
        shake()
        settle()
        provider.state = { null }

        // Each poll is 3 seconds after the one before it. The first poll Devin misses starts the
        // count, so the follow ends with the eleventh, 30 seconds later.
        repeat(10) { poll() }
        assertTrue("the follow outlasts an outage shorter than 30 seconds", listener.failures.isEmpty())
        shake()
        assertEquals("the session is still followed, so the shake is ignored", 1, provider.starts.size)

        poll()
        assertEquals(listOf(DevinShakeEvent.REASON_SESSION_STATE_UNAVAILABLE), listener.failures.map { it.reason })

        provider.state = { FakeDevinProvider.sessionState("ready") }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2))
        shake()
        settle()

        assertEquals(2, provider.starts.size)
        assertEquals(2, listener.launches.size)
    }

    @Test
    fun `one missed poll after a minute of answers does not end the follow`() {
        resumeHost()
        shake()
        settle()

        // Devin answers for a minute, then misses one poll.
        repeat(20) { poll() }
        provider.state = { null }
        poll()
        shake()
        assertEquals("the session is still followed, so the shake is ignored", 1, provider.starts.size)
        assertTrue(listener.failures.isEmpty())
        assertTrue(listener.sessionStates.isEmpty())

        // Devin answers again, and the follow goes on where it was.
        provider.state = { FakeDevinProvider.sessionState("recording") }
        poll()
        shake()
        assertEquals(1, provider.starts.size)
        assertTrue(listener.failures.isEmpty())

        provider.state = { FakeDevinProvider.sessionState("ready") }
        poll()
        assertEquals(listOf("ready"), listener.sessionStates.map { it.state })
    }

    @Test
    fun `Devin that answers again after a few missed polls is still followed`() {
        resumeHost()
        shake()
        settle()
        provider.state = { null }
        repeat(3) { poll() }

        provider.state = { FakeDevinProvider.sessionState("recording") }
        poll()
        shake()
        assertTrue(listener.failures.isEmpty())
        assertEquals(1, provider.starts.size)

        // A new outage is counted from its own first missed poll, not from the one before.
        provider.state = { null }
        repeat(10) { poll() }
        assertTrue("the earlier missed polls do not count", listener.failures.isEmpty())

        poll()
        assertEquals(listOf(DevinShakeEvent.REASON_SESSION_STATE_UNAVAILABLE), listener.failures.map { it.reason })
    }

    @Test
    fun `rapid shakes during a followed session send no second request`() {
        resumeHost()
        shake()
        settle()

        repeat(20) { poll() }
        repeat(5) { shake() }

        assertEquals(1, provider.starts.size)
        assertEquals(1, hostActivity.started.size)
        assertTrue(listener.failures.isEmpty())
    }

    @Test
    fun `no call and no event is ever made on the main thread`() {
        resumeHost()
        shake()
        settle()
        pauseHost()
        resumeHost()
        awaitEvent { provider.states.isNotEmpty() }
        shake()

        assertTrue(provider.calls.isNotEmpty())
        assertFalse(provider.calls.any { it.onMainThread })
        assertFalse(listener.events.any { it.onMainThread })
    }

    // --- Helpers ---

    private fun installDevin(withConsentScreen: Boolean = true) {
        val packageManager = shadowOf(app.packageManager)
        packageManager.installPackage(PackageInfo().apply { packageName = SessionContract.DEVIN_PACKAGE })
        packageManager.addOrUpdateProvider(FakeDevinProvider.providerInfo(SessionContract.DEVIN_PACKAGE))
        if (withConsentScreen) {
            packageManager.addOrUpdateActivity(
                ActivityInfo().apply {
                    packageName = SessionContract.DEVIN_PACKAGE
                    name = SessionContract.SESSION_ACTIVITY
                    // Other apps may start the screen, as the Devin App declares it.
                    exported = true
                },
            )
        }
    }

    private fun removeDevin() = shadowOf(app.packageManager).removePackage(SessionContract.DEVIN_PACKAGE)

    private fun addAccelerometer() {
        shadowOf(app.getSystemService(SensorManager::class.java)).addSensor(Sensor.TYPE_ACCELEROMETER, accelerometer)
    }

    private fun resumeHost() {
        controller.lifecycleCallbacks.onActivityResumed(hostActivity)
        awaitController()
        awaitController()
    }

    private fun pauseHost() {
        controller.lifecycleCallbacks.onActivityPaused(hostActivity)
        awaitController()
        awaitController()
    }

    /** A shake, as [ShakeDetector] reports it on the controller thread. */
    private fun shake() {
        controller.runOnThread { controller.onShake() }
        awaitController()
    }

    /**
     * Moves the clock past the next poll of the session, 3 seconds as in the module, and waits for
     * Devin to be asked once more. It fails when no poll follows, for example because the follow ended.
     */
    private fun poll() {
        val asked = CountDownLatch(1)
        val answer = provider.state
        provider.state = { asked.countDown(); answer(it) }
        ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
        assertTrue("Devin was not asked about the session again", asked.await(AWAIT_SECONDS, TimeUnit.SECONDS))
        settle()
    }

    /** Runs what the controller posted to the main thread, then waits for what it posts back. */
    private fun settle() {
        shadowOf(Looper.getMainLooper()).idle()
        awaitController()
    }

    /** Waits until the controller thread has finished everything posted before now. */
    private fun awaitController() {
        val done = CountDownLatch(1)
        controller.runOnThread { done.countDown() }
        assertTrue("the controller thread did not finish its work", done.await(AWAIT_SECONDS, TimeUnit.SECONDS))
    }

    /** Waits until [condition] holds, for work the controller does after a delay or on its own. */
    private fun awaitEvent(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + AWAIT_SECONDS * 1_000
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (SystemClock.elapsedRealtime() > deadline) throw AssertionError("The controller did not do what was expected")
            Thread.sleep(20)
        }
        settle()
    }

    private fun assertRequestCancelled(start: FakeDevinProvider.Call) {
        val cancel = provider.cancels.single()
        assertEquals(SessionContract.METHOD_CANCEL, cancel.method)
        assertFalse(cancel.onMainThread)
        assertEquals(start.requestId, cancel.requestId)
    }

    private companion object {
        const val HOST_BUILD_LABEL = "DevCloudQADebug"
        const val AWAIT_SECONDS = 10L
    }
}
