package com.khosravi.devin.present.testing

import android.os.Bundle
import android.os.SystemClock
import com.khosravi.devin.present.session.SessionContract
import com.khosravi.devin.present.session.SessionContract.KEY_CREATED_AT_ELAPSED_MS
import com.khosravi.devin.present.session.SessionContract.KEY_CREATED_AT_UTC_MS
import com.khosravi.devin.present.session.SessionContract.KEY_HOST_BUILD_LABEL
import com.khosravi.devin.present.session.SessionContract.KEY_HOST_PACKAGE
import com.khosravi.devin.present.session.SessionContract.KEY_HOST_RUN_ID
import com.khosravi.devin.present.session.SessionContract.KEY_HOST_VERSION_CODE
import com.khosravi.devin.present.session.SessionContract.KEY_HOST_VERSION_NAME
import com.khosravi.devin.present.session.SessionContract.KEY_PROTOCOL_VERSION
import com.khosravi.devin.present.session.SessionContract.KEY_REQUEST_ID
import com.khosravi.devin.present.session.SessionContract.KEY_SDK_VERSION

/** Builds the extras of a session call the way the `devin-shake` module sends them. */
object SessionRequestFixture {

    const val REQUEST_ID = "6f1d5a2e-0b3c-4d1e-9a7f-2c5b8e4d1a30"

    /** A complete and valid `startSession` request, made now. */
    fun request(
        requestId: String = REQUEST_ID,
        protocolVersion: Int = SessionContract.PROTOCOL_VERSION,
        createdAtElapsedMs: Long = SystemClock.elapsedRealtime(),
    ): Bundle = Bundle().apply {
        putInt(KEY_PROTOCOL_VERSION, protocolVersion)
        putString(KEY_REQUEST_ID, requestId)
        putString(KEY_HOST_RUN_ID, "run-42")
        putLong(KEY_CREATED_AT_UTC_MS, 1_762_000_000_000L)
        putLong(KEY_CREATED_AT_ELAPSED_MS, createdAtElapsedMs)
        putString(KEY_HOST_PACKAGE, "cab.snapp.passenger")
        putLong(KEY_HOST_VERSION_CODE, 1_234L)
        putString(KEY_HOST_VERSION_NAME, "15.1.0")
        putString(KEY_HOST_BUILD_LABEL, "DevCloudQA")
        putString(KEY_SDK_VERSION, "0.1.0")
    }

    /** The extras of `getSessionState` and `cancelSession`: the two fields that name a request. */
    fun reference(
        requestId: String = REQUEST_ID,
        protocolVersion: Int = SessionContract.PROTOCOL_VERSION,
    ): Bundle = Bundle().apply {
        putInt(KEY_PROTOCOL_VERSION, protocolVersion)
        putString(KEY_REQUEST_ID, requestId)
    }
}
