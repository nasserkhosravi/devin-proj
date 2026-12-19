package com.khosravi.devin.present.session

import android.app.Application
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.khosravi.devin.present.session.SessionContract
import com.khosravi.devin.present.session.StopReason
import com.khosravi.devin.present.testing.DevinDbFixture
import com.khosravi.devin.present.testing.MappedCallers
import com.khosravi.devin.present.testing.ProviderFixture
import com.khosravi.devin.present.testing.ProviderFixture.onWorker
import com.khosravi.devin.present.testing.SessionFixture.CLIENT
import com.khosravi.devin.present.testing.SessionFixture.CLIENT_UID
import com.khosravi.devin.present.testing.SessionFixture.OTHER_CLIENT
import com.khosravi.devin.present.testing.SessionFixture.OTHER_UID
import com.khosravi.devin.present.testing.SessionFixture.UNKNOWN_UID
import com.khosravi.devin.present.testing.SessionRequestFixture
import com.khosravi.devin.present.testing.SessionRequestFixture.REQUEST_ID
import com.khosravi.devin.read.DevinUriHelper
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
import java.time.Duration

/**
 * The three methods of Devin's session provider, as the `devin-shake` module calls them:
 * `startSession`, `getSessionState` and `cancelSession`. Then the same sessions as Devin
 * starts them itself, from its notification, where no request is read.
 *
 * Most cases name the app behind a UID through a stand-in resolver, which keeps them about the
 * request and answer; the real resolver is checked against Robolectric's package manager in
 * [the caller is the one registered client behind the UID]. The sessions are stored in real
 * files, and the list of registered clients comes from the real provider.
 */
@RunWith(RobolectricTestRunner::class)
class SessionContractTest {

    private lateinit var app: Application
    private lateinit var controller: SessionController

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        ProviderFixture.register()
        ProviderFixture.putClient(app, CLIENT)
        ProviderFixture.putClient(app, OTHER_CLIENT)
        controller = SessionController(app, MappedCallers(app, CLIENT_UID to CLIENT, OTHER_UID to OTHER_CLIENT))
    }

    @After
    fun tearDown() {
        DevinDbFixture.resetSingleton()
    }

    // In Devin these calls arrive off the main thread, and the database rejects the main thread.
    private fun start(extras: Bundle? = SessionRequestFixture.request(), callingUid: Int = CLIENT_UID): Bundle =
        onWorker { controller.startFromRequest(extras, callingUid) }

    private fun state(extras: Bundle?, callingUid: Int = CLIENT_UID): Bundle =
        onWorker { controller.stateOfRequest(extras, callingUid) }

    private fun cancel(extras: Bundle?, callingUid: Int = CLIENT_UID): Bundle =
        onWorker { controller.cancelRequest(extras, callingUid) }

    private fun sessions(): List<SessionRecord> = controller.sessions()

    private fun Bundle.status() = getString(SessionContract.KEY_STATUS)

    private fun Bundle.detail() = getString(SessionContract.KEY_DETAIL)

    private fun Bundle.sessionId() = getString(SessionContract.KEY_SESSION_ID)!!

    // --- startSession ---

    @Test
    fun `a caller that is no registered client is refused before its request is read`() {
        assertEquals(SessionContract.STATUS_UNAUTHORIZED, start(callingUid = UNKNOWN_UID).status())
        assertEquals(SessionContract.STATUS_UNAUTHORIZED, start(extras = null, callingUid = UNKNOWN_UID).status())
        assertEquals(SessionContract.STATUS_UNAUTHORIZED, state(null, callingUid = UNKNOWN_UID).status())
        assertEquals(SessionContract.STATUS_UNAUTHORIZED, cancel(null, callingUid = UNKNOWN_UID).status())
        assertTrue(sessions().isEmpty())
    }

    @Test
    fun `the caller is the one registered client behind its UID`() {
        // Devin's own resolver asks the package manager which packages share the UID.
        shadowOf(app.packageManager).setPackagesForUid(CLIENT_UID, CLIENT)
        shadowOf(app.packageManager).setPackagesForUid(OTHER_UID, OTHER_CLIENT, "com.khosravi.sample.other")
        shadowOf(app.packageManager).setPackagesForUid(UNKNOWN_UID, "com.android.settings")
        controller = SessionController(app)

        assertEquals(SessionContract.STATUS_OK, start().status())
        assertEquals(CLIENT, sessions().single().clientPackage)

        // One registered client and one other app share a UID: the client is the caller.
        assertEquals(SessionContract.STATUS_NOT_FOUND, state(SessionRequestFixture.reference(), callingUid = OTHER_UID).status())

        // An app that never wrote to Devin is no client, whatever it says of itself.
        assertEquals(SessionContract.STATUS_UNAUTHORIZED, start(callingUid = UNKNOWN_UID).status())
        assertEquals(1, sessions().size)
    }

    @Test
    fun `a UID shared by two registered clients is refused, since Devin cannot tell which is calling`() {
        shadowOf(app.packageManager).setPackagesForUid(10_500, CLIENT, OTHER_CLIENT)
        controller = SessionController(app)

        assertEquals(SessionContract.STATUS_UNAUTHORIZED, start(callingUid = 10_500).status())
        assertTrue(sessions().isEmpty())
    }

    @Test
    fun `a caller that stopped being a client is refused`() {
        shadowOf(app.packageManager).setPackagesForUid(CLIENT_UID, CLIENT)
        controller = SessionController(app)
        assertEquals(SessionContract.STATUS_OK, start().status())

        // The tester removed the app's data in Devin: it is no longer a client.
        ProviderFixture.onWorker { app.contentResolver.delete(DevinUriHelper.getClientListUri(), null, null) }
        DevinDbFixture.resetSingleton()

        assertEquals(SessionContract.STATUS_UNAUTHORIZED, state(SessionRequestFixture.reference()).status())
    }

    @Test
    fun `a request that cannot be read is invalid and starts nothing`() {
        val response = start(null)

        assertEquals(SessionContract.STATUS_INVALID_REQUEST, response.status())
        assertEquals("The request is empty", response.detail())
        assertTrue(sessions().isEmpty())
    }

    @Test
    fun `a request with a missing field is invalid and starts nothing`() {
        val extras = SessionRequestFixture.request().apply { remove(SessionContract.KEY_SDK_VERSION) }

        val response = start(extras)

        assertEquals(SessionContract.STATUS_INVALID_REQUEST, response.status())
        assertEquals("These fields are missing or have the wrong type: devin.sdk_version", response.detail())
        assertTrue(sessions().isEmpty())
    }

    @Test
    fun `a request without a request id is invalid`() {
        val response = start(SessionRequestFixture.request(requestId = " "))

        assertEquals(SessionContract.STATUS_INVALID_REQUEST, response.status())
        assertEquals("request_id is missing", response.detail())
        assertTrue(sessions().isEmpty())
    }

    @Test
    fun `a request of another protocol version is outdated`() {
        val response = start(SessionRequestFixture.request(protocolVersion = 2))

        assertEquals(SessionContract.STATUS_OUTDATED, response.status())
        assertEquals(SessionContract.PROTOCOL_VERSION, response.getInt(SessionContract.KEY_MIN_PROTOCOL_VERSION))
        assertEquals(SessionContract.PROTOCOL_VERSION, response.getInt(SessionContract.KEY_MAX_PROTOCOL_VERSION))
        assertTrue(sessions().isEmpty())
    }

    @Test
    fun `a valid request starts a session that waits for consent`() {
        val extras = SessionRequestFixture.request()

        val response = start(extras)

        assertEquals(SessionContract.STATUS_OK, response.status())
        assertEquals("pending_consent", response.getString(SessionContract.KEY_SESSION_STATE))

        val record = sessions().single()
        assertEquals(response.sessionId(), record.sessionId)
        assertEquals(SessionState.PENDING_CONSENT, record.state)
        assertEquals(SessionSource.SHAKE, record.source)
        assertEquals(CLIENT, record.clientPackage)
        assertEquals(REQUEST_ID, record.requestId)
        assertEquals(extras.getLong(SessionContract.KEY_CREATED_AT_UTC_MS), record.requestedAtUtcMs)
        assertEquals(extras.getLong(SessionContract.KEY_CREATED_AT_ELAPSED_MS), record.requestedAtElapsedMs)
        assertEquals("run-42", record.hostRunId)
        assertEquals("15.1.0", record.hostVersionName)
        assertEquals(1_234L, record.hostVersionCode)
        assertEquals("DevCloudQA", record.hostBuildLabel)
        assertEquals("0.1.0", record.sdkVersion)
    }

    @Test
    fun `a request older than ten seconds is expired`() {
        val extras = SessionRequestFixture.request(createdAtElapsedMs = SystemClock.elapsedRealtime() - 10_001L)

        assertEquals(SessionContract.STATUS_EXPIRED, start(extras).status())
        assertTrue(sessions().isEmpty())
    }

    @Test
    fun `a request dated more than ten seconds ahead is expired`() {
        val extras = SessionRequestFixture.request(createdAtElapsedMs = SystemClock.elapsedRealtime() + 10_001L)

        assertEquals(SessionContract.STATUS_EXPIRED, start(extras).status())
        assertTrue(sessions().isEmpty())
    }

    @Test
    fun `the same request sent again is a duplicate`() {
        val first = start()
        val second = start()

        assertEquals(SessionContract.STATUS_OK, first.status())
        assertEquals(SessionContract.STATUS_DUPLICATE, second.status())
        assertEquals("This request was already accepted", second.detail())
        assertEquals(1, sessions().size)
    }

    @Test
    fun `another request while a session is active is a duplicate`() {
        val first = start()
        val second = start(SessionRequestFixture.request(requestId = "another-request"))

        assertEquals(SessionContract.STATUS_OK, first.status())
        assertEquals(SessionContract.STATUS_DUPLICATE, second.status())
        assertEquals("Session ${first.sessionId()} is pending_consent", second.detail())
        assertEquals(1, sessions().size)
    }

    @Test
    fun `a request that was used before is expired`() {
        assertEquals(SessionContract.STATUS_OK, start().status())
        assertEquals(SessionContract.STATUS_OK, cancel(SessionRequestFixture.reference()).status())

        val response = start()

        assertEquals(SessionContract.STATUS_EXPIRED, response.status())
        assertEquals("This request was already used", response.detail())
        assertEquals(1, sessions().size)
    }

    // --- getSessionState and cancelSession ---

    @Test
    fun `a call without a readable reference is invalid`() {
        val withoutRequestId = Bundle().apply { putInt(SessionContract.KEY_PROTOCOL_VERSION, SessionContract.PROTOCOL_VERSION) }
        val versionAsText = SessionRequestFixture.reference().apply { putString(SessionContract.KEY_PROTOCOL_VERSION, "1") }
        val unreadable = listOf(null, Bundle(), withoutRequestId, versionAsText)

        unreadable.forEach { extras ->
            assertEquals(SessionContract.STATUS_INVALID_REQUEST, state(extras).status())
            assertEquals(SessionContract.STATUS_INVALID_REQUEST, cancel(extras).status())
        }
        assertEquals("protocol_version and request_id are needed", state(null).detail())
        assertTrue(sessions().isEmpty())
    }

    @Test
    fun `a reference of another protocol version is outdated`() {
        val reference = SessionRequestFixture.reference(protocolVersion = 2)

        assertEquals(SessionContract.STATUS_OUTDATED, state(reference).status())
        assertEquals(SessionContract.STATUS_OUTDATED, cancel(reference).status())
    }

    @Test
    fun `an unknown request is not found`() {
        val reference = SessionRequestFixture.reference(requestId = "no-such-request")

        assertEquals(SessionContract.STATUS_NOT_FOUND, state(reference).status())
        assertEquals("No session has this request", state(reference).detail())
        assertEquals(SessionContract.STATUS_NOT_FOUND, cancel(reference).status())
    }

    @Test
    fun `the client that made a request is told where it went`() {
        val sessionId = start().sessionId()

        val response = state(SessionRequestFixture.reference())

        assertEquals(SessionContract.STATUS_OK, response.status())
        assertEquals(sessionId, response.sessionId())
        assertEquals("pending_consent", response.getString(SessionContract.KEY_SESSION_STATE))
    }

    @Test
    fun `another client is answered as if the request did not exist`() {
        val sessionId = start().sessionId()
        val reference = SessionRequestFixture.reference()

        assertEquals(SessionContract.STATUS_NOT_FOUND, state(reference, callingUid = OTHER_UID).status())
        assertEquals(SessionContract.STATUS_NOT_FOUND, cancel(reference, callingUid = OTHER_UID).status())
        assertEquals(SessionState.PENDING_CONSENT, controller.session(sessionId)!!.state)
    }

    @Test
    fun `cancel ends the waiting request, and cancelling again is not an error`() {
        val sessionId = start().sessionId()
        val reference = SessionRequestFixture.reference()

        assertEquals(SessionContract.STATUS_OK, cancel(reference).status())
        assertEquals(SessionContract.STATUS_OK, cancel(reference).status())

        val record = sessions().single()
        assertEquals(sessionId, record.sessionId)
        assertEquals(SessionState.CANCELLED, record.state)
        assertEquals(StopReason.HOST_CANCELLED, record.stopReason)
    }

    @Test
    fun `a request that never reached the consent screen expires`() {
        val sessionId = start().sessionId()

        ShadowSystemClock.advanceBy(Duration.ofSeconds(11))
        val response = state(SessionRequestFixture.reference())

        assertEquals(SessionContract.STATUS_OK, response.status())
        assertEquals("cancelled", response.getString(SessionContract.KEY_SESSION_STATE))
        val record = controller.session(sessionId)!!
        assertEquals(SessionState.CANCELLED, record.state)
        assertEquals(StopReason.EXPIRED, record.stopReason)
    }

    // --- Starts from Devin itself: its notification and its screen ---

    /** The app as Devin's package manager would answer for it after an install. */
    private fun installed(versionName: String, versionCode: Long) = PackageInfo().apply {
        packageName = CLIENT
        this.versionName = versionName
        setLongVersionCode(versionCode)
    }

    /** The installed client, whose manifest declares [buildLabel], as a recording flavor of Passenger does. */
    private fun installed(versionName: String, versionCode: Long, buildLabel: String) = installed(versionName, versionCode).apply {
        applicationInfo = ApplicationInfo().apply {
            packageName = CLIENT
            metaData = Bundle().apply { putString(SessionContract.META_HOST_BUILD_LABEL, buildLabel) }
        }
    }

    @Test
    fun `Devin starts a session for a registered client, with the version that is installed`() {
        shadowOf(app.packageManager).installPackage(installed("16.2.1", 7_000L))

        val record = controller.startFromDevin(CLIENT)!!

        assertEquals(SessionSource.NOTIFICATION, record.source)
        assertEquals(CLIENT, record.clientPackage)
        assertNull(record.requestId)
        assertEquals("16.2.1", record.hostVersionName)
        assertEquals(7_000L, record.hostVersionCode)
        // No request came, so nothing is known of the app's run, its build or the SDK.
        assertNull(record.hostRunId)
        assertNull(record.hostBuildLabel)
        assertNull(record.sdkVersion)
        assertEquals(SessionState.PENDING_CONSENT, record.state)
        assertEquals(record, sessions().single())
    }

    @Test
    fun `Devin writes the build label that the installed app declares in its manifest`() {
        shadowOf(app.packageManager).installPackage(installed("16.2.1", 7_000L, buildLabel = "DevCloudQADebug"))

        val record = controller.startFromDevin(CLIENT)!!

        // No request of the app came, so this was read from the package that is installed.
        assertEquals("DevCloudQADebug", record.hostBuildLabel)
        assertEquals(record, sessions().single())
    }

    @Test
    fun `Devin writes the label of the app that is installed now, not the one an earlier start saw`() {
        shadowOf(app.packageManager).installPackage(installed("16.2.1", 7_000L, buildLabel = "DevCloudQADebug"))
        val first = controller.startFromDevin(CLIENT)!!
        controller.requestStop(first.sessionId, StopReason.USER)

        // The tester replaced the app by another flavor, which has the same id.
        shadowOf(app.packageManager).installPackage(installed("16.2.1", 7_000L, buildLabel = "ProdMonitoringDebug"))

        assertEquals("ProdMonitoringDebug", controller.startFromDevin(CLIENT)!!.hostBuildLabel)
    }

    @Test
    fun `a label that is not text, as a resource, is not taken for one`() {
        shadowOf(app.packageManager).installPackage(installed("16.2.1", 7_000L).apply {
            applicationInfo = ApplicationInfo().apply {
                packageName = CLIENT
                metaData = Bundle().apply { putInt(SessionContract.META_HOST_BUILD_LABEL, 0x7F00_0001) }
            }
        })

        assertNull(controller.startFromDevin(CLIENT)!!.hostBuildLabel)
    }

    @Test
    fun `Devin starts no session for an app that is no client`() {
        assertNull(controller.startFromDevin("com.khosravi.never.wrote.logs"))
        assertTrue(sessions().isEmpty())
    }

    @Test
    fun `Devin writes no version for a client that is not installed`() {
        val record = controller.startFromDevin(OTHER_CLIENT)!!

        assertNull(record.hostVersionName)
        assertNull(record.hostVersionCode)
    }

    @Test
    fun `Devin starts no second session while one is active`() {
        controller.startFromDevin(CLIENT)

        assertNull(controller.startFromDevin(OTHER_CLIENT))
        // A request from a client app gives the same answer as while any other session is active.
        assertEquals(SessionContract.STATUS_DUPLICATE, start().status())
        assertEquals(1, sessions().size)
        assertEquals(SessionSource.NOTIFICATION, sessions().single().source)
    }

    @Test
    fun `the session Devin started waits for consent once, like a requested one`() {
        val sessionId = controller.startFromDevin(CLIENT)!!.sessionId

        val taken = controller.takeForConsent(requestId = null, sessionId = sessionId)

        assertEquals(SessionState.PENDING_CONSENT, taken!!.state)
        assertNotNull(taken.consentShownAtUtcMs)
        // The consent screen takes it once: a second launch of it has nothing to show.
        assertNull(controller.takeForConsent(requestId = null, sessionId = sessionId))
    }
}
