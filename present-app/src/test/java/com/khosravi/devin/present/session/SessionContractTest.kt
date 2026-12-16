package com.khosravi.devin.present.session

import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.khosravi.devin.present.data.AppPref
import com.khosravi.devin.present.testing.DevinDbFixture
import com.khosravi.devin.present.testing.ProviderFixture
import com.khosravi.devin.present.testing.ProviderFixture.onWorker
import com.khosravi.devin.present.testing.SessionRequestFixture
import com.khosravi.devin.present.testing.SessionRequestFixture.REQUEST_ID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * The three methods of Devin's session provider, as the `devin-shake` module calls them:
 * `startSession`, `getSessionState` and `cancelSession`.
 *
 * A stand-in decides who is calling, because Robolectric cannot answer the package manager's
 * questions about certificates; that part is covered on a device. The sessions are stored in real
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
        controller = SessionController(
            app,
            ApprovedCallers(app, CLIENT_UID to CLIENT, OTHER_UID to OTHER_CLIENT),
        )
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
    fun `an unapproved caller is refused before its request is read`() {
        assertEquals(SessionContract.STATUS_UNAUTHORIZED, start(callingUid = UNKNOWN_UID).status())
        assertEquals(SessionContract.STATUS_UNAUTHORIZED, start(extras = null, callingUid = UNKNOWN_UID).status())
        assertTrue(sessions().isEmpty())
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

    private companion object {
        const val CLIENT = "cab.snapp.passenger"
        const val CLIENT_UID = 10_123
        const val OTHER_CLIENT = "com.khosravi.sample.devin"
        const val OTHER_UID = 10_124
        const val UNKNOWN_UID = 10_999
    }
}

/**
 * Decides who is calling without the package manager, which Robolectric cannot ask about
 * certificates. Each UID stands for its package, as long as that package is a registered client.
 */
private class ApprovedCallers(context: Context, vararg callers: Pair<Int, String>) :
    SessionCallerResolver(context, AppPref(context)) {

    private val packages = callers.toMap()

    override fun resolve(callingUid: Int, registeredClients: Set<String>): String? =
        packages[callingUid]?.takeIf { it in registeredClients }
}
