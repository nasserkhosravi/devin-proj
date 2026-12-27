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

    @Test
    fun `polling continues when consent screen becomes unavailable after session launch`() {
        resumeHost()
        shake()
        settle()

        // Consent screen is disabled after launch while the session provider remains active.
        shadowOf(app.packageManager).addOrUpdateActivity(
            ActivityInfo().apply {
                packageName = SessionContract.DEVIN_PACKAGE
                name = SessionContract.SESSION_ACTIVITY
                exported = true
                enabled = false
            },
        )
        provider.state = { FakeDevinProvider.sessionState("recording") }
        poll()
        assertTrue("Disabling consent screen during active session aborted polling", listener.failures.isEmpty())
        shake()
        assertEquals("Active session must keep suppressing duplicate shakes", 1, provider.starts.size)

        provider.state = { FakeDevinProvider.sessionState("ready") }
        poll()
        assertEquals(listOf("ready"), listener.sessionStates.map { it.state })

        // Re-enabling the consent screen allows the next shake to launch a new request.
        shadowOf(app.packageManager).addOrUpdateActivity(
            ActivityInfo().apply {
                packageName = SessionContract.DEVIN_PACKAGE
                name = SessionContract.SESSION_ACTIVITY
                exported = true
                enabled = true
            },
        )
        shake()
        settle()
        assertEquals(2, provider.starts.size)
    }

    @Test
    fun `host remains usable across multi-activity transitions and without Devin installed`() {
        removeDevin()
        val secondActivity = org.robolectric.Robolectric.buildActivity(HostActivity::class.java).get()

        // Host transitions between activities and shakes repeatedly without Devin installed.
        controller.lifecycleCallbacks.onActivityResumed(hostActivity)
        controller.lifecycleCallbacks.onActivityResumed(secondActivity)
        controller.lifecycleCallbacks.onActivityPaused(hostActivity)
        awaitController()

        shake()
        assertEquals(listOf(DevinShakeEvent.REASON_DEVIN_NOT_INSTALLED), listener.failures.map { it.reason })

        // Leaving foreground completely unregisters sensor and ignores shakes cleanly.
        controller.lifecycleCallbacks.onActivityPaused(secondActivity)
        awaitController()
        shake()
        assertEquals(1, listener.failures.size)
        assertTrue(provider.calls.isEmpty())
    }

    @Test
    fun `transient provider lookup failure after a minute of polling respects grace period and recovers`() {
        val flakyPm = FlakyProviderPackageManager(app.packageManager)
        val wrappedApp = object : Application() {
            init {
                attachBaseContext(app)
            }
            override fun getPackageManager(): android.content.pm.PackageManager = flakyPm
            override fun getPackageName(): String = app.packageName
        }
        controller.stop()
        controller = ShakeController(wrappedApp, DevinShakeConfig(HOST_BUILD_LABEL, listener))
        controller.start()

        resumeHost()
        shake()
        settle()

        // 60 seconds of healthy polling.
        repeat(20) { poll() }

        // Transient PackageManager binder error + unanswered provider for 9 seconds (< 30 s grace period).
        flakyPm.failResolveProvider = true
        provider.state = { null }
        repeat(3) {
            ShadowSystemClock.advanceBy(Duration.ofSeconds(3))
            awaitController()
            settle()
        }
        assertTrue("Transient lookup failure bypassed the 30-second polling grace period: ${listener.failures}", listener.failures.isEmpty())
        shake()
        assertEquals("Duplicate shake during grace period must stay suppressed", 1, provider.starts.size)

        // Lookup and provider recover: session remains followed until completion.
        flakyPm.failResolveProvider = false
        provider.state = { FakeDevinProvider.sessionState("recording") }
        poll()
        assertTrue(listener.failures.isEmpty())

        provider.state = { FakeDevinProvider.sessionState("ready") }
        poll()
        assertEquals(listOf("ready"), listener.sessionStates.map { it.state })
    }

    @Test
    fun `cancelling an accepted request still notifies Devin when consent screen goes missing before launch`() {
        resumeHost()
        provider.start = { call ->
            // Between provider acceptance and main-thread startActivity, the consent screen becomes disabled.
            shadowOf(app.packageManager).addOrUpdateActivity(
                ActivityInfo().apply {
                    packageName = SessionContract.DEVIN_PACKAGE
                    name = SessionContract.SESSION_ACTIVITY
                    exported = false
                },
            )
            FakeDevinProvider.ok("session-1")
        }
        hostActivity.startFailure = SecurityException("Consent screen is no longer exported")

        shake()
        settle()

        assertEquals(listOf(DevinShakeEvent.REASON_DEVIN_ACTIVITY_RESTRICTED), listener.failures.map { it.reason })
        assertRequestCancelled(provider.starts.single())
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

@Suppress("DEPRECATION")
private class FlakyProviderPackageManager(
    private val delegate: android.content.pm.PackageManager,
) : android.content.pm.PackageManager() {
    @Volatile
    var failResolveProvider = false

    override fun resolveContentProvider(name: String, flags: Int): android.content.pm.ProviderInfo? {
        if (failResolveProvider) throw RuntimeException("Transient PackageManager binder failure")
        return delegate.resolveContentProvider(name, flags)
    }

    override fun getPackageInfo(packageName: String, flags: Int): PackageInfo = delegate.getPackageInfo(packageName, flags)
    override fun getPackageInfo(packageName: String, flags: PackageInfoFlags): PackageInfo = delegate.getPackageInfo(packageName, flags)
    override fun getPackageInfo(versionedPackage: android.content.pm.VersionedPackage, flags: Int): PackageInfo = delegate.getPackageInfo(versionedPackage, flags)
    override fun currentToCanonicalPackageNames(names: Array<out String>): Array<String> = delegate.currentToCanonicalPackageNames(names)
    override fun canonicalToCurrentPackageNames(names: Array<out String>): Array<String> = delegate.canonicalToCurrentPackageNames(names)
    override fun getLaunchIntentForPackage(packageName: String): Intent? = delegate.getLaunchIntentForPackage(packageName)
    override fun getLeanbackLaunchIntentForPackage(packageName: String): Intent? = delegate.getLeanbackLaunchIntentForPackage(packageName)
    override fun getPackageGids(packageName: String): IntArray = delegate.getPackageGids(packageName)
    override fun getPackageGids(packageName: String, flags: Int): IntArray = delegate.getPackageGids(packageName, flags)
    override fun getPackageUid(packageName: String, flags: Int): Int = delegate.getPackageUid(packageName, flags)
    override fun getPermissionInfo(name: String, flags: Int) = delegate.getPermissionInfo(name, flags)
    override fun queryPermissionsByGroup(permissionGroup: String?, flags: Int) = delegate.queryPermissionsByGroup(permissionGroup, flags)
    override fun getPermissionGroupInfo(name: String, flags: Int) = delegate.getPermissionGroupInfo(name, flags)
    override fun getAllPermissionGroups(flags: Int) = delegate.getAllPermissionGroups(flags)
    override fun getApplicationInfo(packageName: String, flags: Int) = delegate.getApplicationInfo(packageName, flags)
    override fun getActivityInfo(component: android.content.ComponentName, flags: Int) = delegate.getActivityInfo(component, flags)
    override fun getReceiverInfo(component: android.content.ComponentName, flags: Int) = delegate.getReceiverInfo(component, flags)
    override fun getServiceInfo(component: android.content.ComponentName, flags: Int) = delegate.getServiceInfo(component, flags)
    override fun getProviderInfo(component: android.content.ComponentName, flags: Int) = delegate.getProviderInfo(component, flags)
    override fun getInstalledPackages(flags: Int) = delegate.getInstalledPackages(flags)
    override fun getPackagesHoldingPermissions(permissions: Array<out String>, flags: Int) = delegate.getPackagesHoldingPermissions(permissions, flags)
    override fun checkPermission(permName: String, pkgName: String) = delegate.checkPermission(permName, pkgName)
    override fun isPermissionRevokedByPolicy(permName: String, pkgName: String) = delegate.isPermissionRevokedByPolicy(permName, pkgName)
    override fun addPermission(info: android.content.pm.PermissionInfo) = delegate.addPermission(info)
    override fun addPermissionAsync(info: android.content.pm.PermissionInfo) = delegate.addPermissionAsync(info)
    override fun removePermission(name: String) = delegate.removePermission(name)
    override fun checkSignatures(pkg1: String, pkg2: String) = delegate.checkSignatures(pkg1, pkg2)
    override fun checkSignatures(uid1: Int, uid2: Int) = delegate.checkSignatures(uid1, uid2)
    override fun getPackagesForUid(uid: Int) = delegate.getPackagesForUid(uid)
    override fun getNameForUid(uid: Int) = delegate.getNameForUid(uid)
    override fun getInstalledApplications(flags: Int) = delegate.getInstalledApplications(flags)
    override fun isInstantApp() = delegate.isInstantApp
    override fun isInstantApp(packageName: String) = delegate.isInstantApp(packageName)
    override fun getInstantAppCookieMaxBytes() = delegate.instantAppCookieMaxBytes
    override fun getInstantAppCookie() = delegate.instantAppCookie
    override fun clearInstantAppCookie() = delegate.clearInstantAppCookie()
    override fun updateInstantAppCookie(cookie: ByteArray?) = delegate.updateInstantAppCookie(cookie)
    override fun getSystemSharedLibraryNames() = delegate.systemSharedLibraryNames
    override fun getSharedLibraries(flags: Int) = delegate.getSharedLibraries(flags)
    override fun getChangedPackages(sequenceNumber: Int) = delegate.getChangedPackages(sequenceNumber)
    override fun getSystemAvailableFeatures() = delegate.systemAvailableFeatures
    override fun hasSystemFeature(name: String) = delegate.hasSystemFeature(name)
    override fun hasSystemFeature(name: String, version: Int) = delegate.hasSystemFeature(name, version)
    override fun resolveActivity(intent: Intent, flags: Int) = delegate.resolveActivity(intent, flags)
    override fun queryIntentActivities(intent: Intent, flags: Int) = delegate.queryIntentActivities(intent, flags)
    override fun queryIntentActivityOptions(caller: android.content.ComponentName?, specifics: Array<out Intent>?, intent: Intent, flags: Int) = delegate.queryIntentActivityOptions(caller, specifics, intent, flags)
    override fun queryBroadcastReceivers(intent: Intent, flags: Int) = delegate.queryBroadcastReceivers(intent, flags)
    override fun resolveService(intent: Intent, flags: Int) = delegate.resolveService(intent, flags)
    override fun queryIntentServices(intent: Intent, flags: Int) = delegate.queryIntentServices(intent, flags)
    override fun queryIntentContentProviders(intent: Intent, flags: Int) = delegate.queryIntentContentProviders(intent, flags)
    override fun queryContentProviders(processName: String?, uid: Int, flags: Int) = delegate.queryContentProviders(processName, uid, flags)
    override fun getInstrumentationInfo(className: android.content.ComponentName, flags: Int) = delegate.getInstrumentationInfo(className, flags)
    override fun queryInstrumentation(targetPackage: String, flags: Int) = delegate.queryInstrumentation(targetPackage, flags)
    override fun getDrawable(packageName: String, resid: Int, appInfo: android.content.pm.ApplicationInfo?) = delegate.getDrawable(packageName, resid, appInfo)
    override fun getActivityIcon(activityName: android.content.ComponentName) = delegate.getActivityIcon(activityName)
    override fun getActivityIcon(intent: Intent) = delegate.getActivityIcon(intent)
    override fun getActivityBanner(activityName: android.content.ComponentName) = delegate.getActivityBanner(activityName)
    override fun getActivityBanner(intent: Intent) = delegate.getActivityBanner(intent)
    override fun getDefaultActivityIcon() = delegate.defaultActivityIcon
    override fun getApplicationIcon(info: android.content.pm.ApplicationInfo) = delegate.getApplicationIcon(info)
    override fun getApplicationIcon(packageName: String) = delegate.getApplicationIcon(packageName)
    override fun getApplicationBanner(info: android.content.pm.ApplicationInfo) = delegate.getApplicationBanner(info)
    override fun getApplicationBanner(packageName: String) = delegate.getApplicationBanner(packageName)
    override fun getActivityLogo(activityName: android.content.ComponentName) = delegate.getActivityLogo(activityName)
    override fun getActivityLogo(intent: Intent) = delegate.getActivityLogo(intent)
    override fun getApplicationLogo(info: android.content.pm.ApplicationInfo) = delegate.getApplicationLogo(info)
    override fun getApplicationLogo(packageName: String) = delegate.getApplicationLogo(packageName)
    override fun getUserBadgedIcon(icon: android.graphics.drawable.Drawable, user: android.os.UserHandle) = delegate.getUserBadgedIcon(icon, user)
    override fun getUserBadgedDrawableForDensity(drawable: android.graphics.drawable.Drawable, user: android.os.UserHandle, badgeLocation: android.graphics.Rect?, badgeDensity: Int) = delegate.getUserBadgedDrawableForDensity(drawable, user, badgeLocation, badgeDensity)
    override fun getUserBadgedLabel(label: CharSequence, user: android.os.UserHandle) = delegate.getUserBadgedLabel(label, user)
    override fun getText(packageName: String, resid: Int, appInfo: android.content.pm.ApplicationInfo?) = delegate.getText(packageName, resid, appInfo)
    override fun getXml(packageName: String, resid: Int, appInfo: android.content.pm.ApplicationInfo?) = delegate.getXml(packageName, resid, appInfo)
    override fun getApplicationLabel(info: android.content.pm.ApplicationInfo) = delegate.getApplicationLabel(info)
    override fun getResourcesForActivity(activityName: android.content.ComponentName) = delegate.getResourcesForActivity(activityName)
    override fun getResourcesForApplication(app: android.content.pm.ApplicationInfo) = delegate.getResourcesForApplication(app)
    override fun getResourcesForApplication(packageName: String) = delegate.getResourcesForApplication(packageName)
    override fun verifyPendingInstall(id: Int, verificationCode: Int) = delegate.verifyPendingInstall(id, verificationCode)
    override fun extendVerificationTimeout(id: Int, verificationCodeAtTimeout: Int, millisecondsToDelay: Long) = delegate.extendVerificationTimeout(id, verificationCodeAtTimeout, millisecondsToDelay)
    override fun setInstallerPackageName(targetPackage: String, installerPackageName: String?) = delegate.setInstallerPackageName(targetPackage, installerPackageName)
    override fun getInstallerPackageName(packageName: String) = delegate.getInstallerPackageName(packageName)
    override fun addPackageToPreferred(packageName: String) = delegate.addPackageToPreferred(packageName)
    override fun removePackageFromPreferred(packageName: String) = delegate.removePackageFromPreferred(packageName)
    @Deprecated("Deprecated in Java")
    override fun getPreferredPackages(flags: Int) = delegate.getPreferredPackages(flags)
    @Deprecated("Deprecated in Java")
    override fun addPreferredActivity(filter: android.content.IntentFilter, match: Int, set: Array<out android.content.ComponentName>?, activity: android.content.ComponentName) = delegate.addPreferredActivity(filter, match, set, activity)
    @Deprecated("Deprecated in Java")
    override fun clearPackagePreferredActivities(packageName: String) = delegate.clearPackagePreferredActivities(packageName)
    @Deprecated("Deprecated in Java")
    override fun getPreferredActivities(outFilters: MutableList<android.content.IntentFilter>, outActivities: MutableList<android.content.ComponentName>, packageName: String?) = delegate.getPreferredActivities(outFilters, outActivities, packageName)
    override fun setComponentEnabledSetting(componentName: android.content.ComponentName, newState: Int, flags: Int) = delegate.setComponentEnabledSetting(componentName, newState, flags)
    override fun getComponentEnabledSetting(componentName: android.content.ComponentName) = delegate.getComponentEnabledSetting(componentName)
    override fun setApplicationEnabledSetting(packageName: String, newState: Int, flags: Int) = delegate.setApplicationEnabledSetting(packageName, newState, flags)
    override fun getApplicationEnabledSetting(packageName: String) = delegate.getApplicationEnabledSetting(packageName)
    override fun isSafeMode() = delegate.isSafeMode
    override fun setApplicationCategoryHint(packageName: String, categoryHint: Int) = delegate.setApplicationCategoryHint(packageName, categoryHint)
    override fun getPackageInstaller() = delegate.packageInstaller
    override fun canRequestPackageInstalls() = delegate.canRequestPackageInstalls()
}
