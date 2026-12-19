package com.khosravi.devin.present.session

import android.net.Uri
import android.os.Bundle

/**
 * The session request contract with the `devin-shake` module. Method names, keys and status codes
 * must stay identical to `SessionContract` in that module.
 */
object SessionContract {
    const val AUTHORITY = "com.khosravi.devin.present.session"
    const val PROTOCOL_VERSION = 1

    /** How long a request may be used, counted on the elapsed realtime clock. */
    const val REQUEST_VALIDITY_MS = 10_000L

    const val METHOD_START = "startSession"
    const val METHOD_STATE = "getSessionState"
    const val METHOD_CANCEL = "cancelSession"

    const val KEY_PROTOCOL_VERSION = "devin.protocol_version"
    const val KEY_REQUEST_ID = "devin.request_id"
    const val KEY_HOST_RUN_ID = "devin.host_run_id"
    const val KEY_CREATED_AT_UTC_MS = "devin.created_at_utc_ms"
    const val KEY_CREATED_AT_ELAPSED_MS = "devin.created_at_elapsed_ms"
    const val KEY_HOST_PACKAGE = "devin.host_package"
    const val KEY_HOST_VERSION_CODE = "devin.host_version_code"
    const val KEY_HOST_VERSION_NAME = "devin.host_version_name"
    const val KEY_HOST_BUILD_LABEL = "devin.host_build_label"
    const val KEY_SDK_VERSION = "devin.sdk_version"

    /**
     * Where an app that may be recorded declares the label of its build, as a `meta-data` entry
     * of its manifest. Devin reads it when it starts a session itself, since no request of the app
     * tells it then. An app that declares none, as an older build, has an unknown label.
     */
    const val META_HOST_BUILD_LABEL = "devin.qa.host_build_label"

    const val KEY_STATUS = "devin.status"
    const val KEY_SESSION_ID = "devin.session_id"
    const val KEY_SESSION_STATE = "devin.session_state"
    const val KEY_DETAIL = "devin.detail"
    const val KEY_MIN_PROTOCOL_VERSION = "devin.min_protocol_version"
    const val KEY_MAX_PROTOCOL_VERSION = "devin.max_protocol_version"

    const val STATUS_OK = "OK"
    const val STATUS_EXPIRED = "EXPIRED"
    const val STATUS_DUPLICATE = "DUPLICATE"
    const val STATUS_OUTDATED = "OUTDATED"
    const val STATUS_UNAUTHORIZED = "UNAUTHORIZED"
    const val STATUS_NOT_FOUND = "NOT_FOUND"

    /** The request cannot be read: a key is missing or has the wrong type. Nothing is started. */
    const val STATUS_INVALID_REQUEST = "INVALID_REQUEST"

    /** The notification's Stop action, sent to [SessionActionReceiver]. */
    const val ACTION_STOP = "com.khosravi.devin.present.session.STOP"

    /** Devin's own extras, between its own components. */
    const val EXTRA_SESSION_ID = "devin.session_id"

    val SESSION_URI: Uri = Uri.parse("content://$AUTHORITY")

    fun response(status: String, detail: String? = null): Bundle = Bundle().apply {
        putString(KEY_STATUS, status)
        detail?.let { putString(KEY_DETAIL, it) }
    }

    fun sessionResponse(sessionId: String, state: SessionState): Bundle = Bundle().apply {
        putString(KEY_STATUS, STATUS_OK)
        putString(KEY_SESSION_ID, sessionId)
        putString(KEY_SESSION_STATE, state.wireName)
    }
}
