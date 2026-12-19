package com.khosravi.devin.shake

/**
 * What [DevinShake] did. Sent to [DevinShakeConfig.listener].
 *
 * A session that Devin started is reported once, with the state Devin gave it. A request that
 * Devin answered with an error is reported as [RequestRejected]: its [RequestRejected.status] is a
 * protocol status, named by the `STATUS_` constants of this class, never a session state.
 */
sealed class DevinShakeEvent {

    /** The device was shaken while an Activity of this app was resumed. */
    class ShakeDetected : DevinShakeEvent()

    /** Devin accepted the request and its consent screen was started. */
    class SessionLaunched(val requestId: String, val sessionId: String?) : DevinShakeEvent()

    /**
     * Devin answered a call with [status], and nothing was started or followed. [status] is one of
     * the protocol statuses, named by the `STATUS_` constants of [DevinShakeEvent]: with `OUTDATED`,
     * the installed Devin App speaks another version of the protocol; with `DUPLICATE`, another
     * request or session is active. A status that is added later is reported as it is named.
     */
    class RequestRejected(val status: String, val detail: String?) : DevinShakeEvent()

    /** The state Devin gave to the session it started for this app: for example `recording`. */
    class SessionState(val state: String) : DevinShakeEvent()

    /** No request was made or nothing was started, because of [reason]: one of the `REASON_` names. */
    class Failed(val reason: String, val detail: String? = null) : DevinShakeEvent()

    companion object {
        /** The Devin App is not installed. Installing it is the fix. */
        const val REASON_DEVIN_NOT_INSTALLED = "devin_not_installed"

        /** The Devin App is installed, but it has no session provider or no consent screen, so it
         * is older than session recording. Updating it is the fix. */
        const val REASON_DEVIN_OUTDATED = "devin_outdated"

        /** The request could not be sent, or Devin did not answer it. */
        const val REASON_REQUEST_FAILED = "request_failed"

        /** Devin accepted the request after this app had left the foreground. The request was given back. */
        const val REASON_HOST_NOT_IN_FOREGROUND = "host_not_in_foreground"

        /** Devin accepted the request, but its consent screen could not be opened. The request was given back. */
        const val REASON_DEVIN_ACTIVITY_MISSING = "devin_activity_missing"

        /** Devin accepted the request, but its consent screen refused to open: Android does not let
         * this app start it. The request was given back. */
        const val REASON_DEVIN_ACTIVITY_RESTRICTED = "devin_activity_restricted"

        /** The device has no accelerometer, so it cannot report a shake. Reported once. */
        const val REASON_NO_ACCELEROMETER = "no_accelerometer"

        /** Devin stopped answering while the session it started was followed. Detection is back,
         * and a new shake asks again. */
        const val REASON_SESSION_STATE_UNAVAILABLE = "session_state_unavailable"

        // The protocol statuses, as [RequestRejected.status] reports them. A status that a later
        // Devin App adds is reported as it is named.

        /** The request reached Devin after the 10 seconds it is valid for. */
        const val STATUS_EXPIRED = "EXPIRED"

        /** Another request or session of this app is active, so Devin did not record this request. */
        const val STATUS_DUPLICATE = "DUPLICATE"

        /** The installed Devin App speaks another version of the protocol. Updating it is the fix. */
        const val STATUS_OUTDATED = "OUTDATED"

        /** Devin does not accept the host app as the caller of the request. */
        const val STATUS_UNAUTHORIZED = "UNAUTHORIZED"

        /** Devin has no record of the request it is asked about. */
        const val STATUS_NOT_FOUND = "NOT_FOUND"

        /** Devin could not read the request: a key is missing or has the wrong type. */
        const val STATUS_INVALID_REQUEST = "INVALID_REQUEST"
    }
}
