package com.khosravi.devin.present.session

import android.os.Bundle
import com.khosravi.devin.present.testing.SessionRequestFixture
import com.khosravi.devin.present.testing.SessionRequestFixture.REQUEST_ID
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** `SessionRequest.parse`: a request is read field by field, and a field counts only with its exact type. */
@RunWith(RobolectricTestRunner::class)
class SessionRequestTest {

    private fun parse(extras: Bundle?) = SessionRequest.parse(extras)

    /** The message of the refusal, or makes the test fail when [extras] is accepted. */
    private fun refusalOf(extras: Bundle?): String = try {
        parse(extras)
        throw AssertionError("The request was accepted")
    } catch (exception: IllegalArgumentException) {
        exception.message!!
    }

    @Test
    fun `every field is read with its own type`() {
        val request = parse(SessionRequestFixture.request())

        assertEquals(SessionContract.PROTOCOL_VERSION, request.protocolVersion)
        assertEquals(REQUEST_ID, request.requestId)
        assertEquals("run-42", request.hostRunId)
        assertEquals(1_762_000_000_000L, request.createdAtUtcMs)
        assertEquals("cab.snapp.passenger", request.hostPackage)
        assertEquals(1_234L, request.hostVersionCode)
        assertEquals("15.1.0", request.hostVersionName)
        assertEquals("DevCloudQA", request.hostBuildLabel)
        assertEquals("0.1.0", request.sdkVersion)
    }

    @Test
    fun `no extras is not a request`() {
        assertEquals("The request is empty", refusalOf(null))
    }

    @Test
    fun `empty extras are not a request`() {
        assertEquals(
            "These fields are missing or have the wrong type: devin.protocol_version, devin.request_id, " +
                "devin.host_run_id, devin.created_at_utc_ms, devin.created_at_elapsed_ms, devin.host_package, " +
                "devin.host_version_code, devin.host_version_name, devin.host_build_label, devin.sdk_version",
            refusalOf(Bundle()),
        )
    }

    @Test
    fun `a missing field makes the request invalid and the message names it`() {
        val extras = SessionRequestFixture.request().apply { remove(SessionContract.KEY_HOST_VERSION_NAME) }

        assertEquals(
            "These fields are missing or have the wrong type: devin.host_version_name",
            refusalOf(extras),
        )
    }

    @Test
    fun `a field sent as null counts as missing`() {
        val extras = SessionRequestFixture.request().apply { putString(SessionContract.KEY_SDK_VERSION, null) }

        assertEquals(
            "These fields are missing or have the wrong type: devin.sdk_version",
            refusalOf(extras),
        )
    }

    @Test
    fun `a field of another type makes the request invalid and the message names it`() {
        val requestAsNumber = SessionRequestFixture.request().apply { putInt(SessionContract.KEY_REQUEST_ID, 7) }
        assertEquals(
            "These fields are missing or have the wrong type: devin.request_id",
            refusalOf(requestAsNumber),
        )

        val versionAsLong = SessionRequestFixture.request().apply { putLong(SessionContract.KEY_PROTOCOL_VERSION, 1L) }
        assertEquals(
            "These fields are missing or have the wrong type: devin.protocol_version",
            refusalOf(versionAsLong),
        )

        val versionCodeAsText = SessionRequestFixture.request().apply { putString(SessionContract.KEY_HOST_VERSION_CODE, "1234") }
        assertEquals(
            "These fields are missing or have the wrong type: devin.host_version_code",
            refusalOf(versionCodeAsText),
        )
    }

    @Test
    fun `every unreadable field is named once, in the order of the request`() {
        val extras = SessionRequestFixture.request().apply {
            remove(SessionContract.KEY_HOST_RUN_ID)
            putString(SessionContract.KEY_HOST_VERSION_CODE, "1234")
            remove(SessionContract.KEY_SDK_VERSION)
        }

        assertEquals(
            "These fields are missing or have the wrong type: devin.host_run_id, devin.host_version_code, " +
                "devin.sdk_version",
            refusalOf(extras),
        )
    }

    @Test
    fun `a field Devin does not know changes nothing`() {
        val extras = SessionRequestFixture.request().apply {
            putString("devin.future_field", "some value")
            putInt("another_app_field", 1)
        }

        assertEquals(REQUEST_ID, parse(extras).requestId)
    }

    @Test
    fun `a blank request id is read, and refusing it is up to the controller`() {
        assertEquals("   ", parse(SessionRequestFixture.request(requestId = "   ")).requestId)
    }
}
