package com.khosravi.devin.shake

import android.content.ComponentName
import android.net.Uri

/**
 * The session request contract with the Devin App. Names, keys and codes must stay identical to
 * `SessionContract` in present-app.
 */
internal object SessionContract {
    const val DEVIN_PACKAGE = "com.khosravi.devin.present"
    const val SESSION_AUTHORITY = "com.khosravi.devin.present.session"
    const val SESSION_ACTIVITY = "com.khosravi.devin.present.session.SessionRequestActivity"
    const val PROTOCOL_VERSION = 1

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

    const val KEY_STATUS = "devin.status"
    const val KEY_SESSION_ID = "devin.session_id"
    const val KEY_SESSION_STATE = "devin.session_state"
    const val KEY_DETAIL = "devin.detail"
    /** The range of protocol versions a Devin App accepts. Sent with `OUTDATED`. */
    const val KEY_MIN_PROTOCOL_VERSION = "devin.min_protocol_version"
    const val KEY_MAX_PROTOCOL_VERSION = "devin.max_protocol_version"

    /** Status codes: answers about a call, never the state of a session. */
    const val STATUS_OK = "OK"
    const val STATUS_EXPIRED = "EXPIRED"
    const val STATUS_DUPLICATE = "DUPLICATE"
    const val STATUS_OUTDATED = "OUTDATED"
    const val STATUS_UNAUTHORIZED = "UNAUTHORIZED"
    const val STATUS_NOT_FOUND = "NOT_FOUND"
    /** The call could not be read: a key is missing or has the wrong type. */
    const val STATUS_INVALID_REQUEST = "INVALID_REQUEST"

    /** Session states in which Devin still owns the request, so no new one may be sent. */
    val ACTIVE_STATES = setOf("pending_consent", "recording", "finalizing")

    /** Every session state a Devin App of this protocol reports. */
    val KNOWN_STATES = ACTIVE_STATES + setOf("ready", "incomplete", "cancelled")

    val SESSION_URI: Uri = Uri.parse("content://$SESSION_AUTHORITY")
    val SESSION_COMPONENT = ComponentName(DEVIN_PACKAGE, SESSION_ACTIVITY)
}
