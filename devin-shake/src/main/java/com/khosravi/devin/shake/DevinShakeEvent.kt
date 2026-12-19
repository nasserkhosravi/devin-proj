package com.khosravi.devin.shake

/**
 * What [DevinShake] did. Sent to [DevinShakeConfig.listener].
 *
 * A session that Devin started is reported once, with the state Devin gave it. A request that
 * Devin answered with an error is reported as [RequestRejected]: its [RequestRejected.status] is a
 * protocol status of `SessionContract`, never a session state.
 */
sealed class DevinShakeEvent {

    /** The device was shaken while an Activity of this app was resumed. */
    class ShakeDetected : DevinShakeEvent()

    /** Devin accepted the request and its consent screen was started. */
    class SessionLaunched(val requestId: String, val sessionId: String?) : DevinShakeEvent()

    /**
     * Devin answered a call with [status], and nothing was started or followed. With `OUTDATED`,
     * the installed Devin App speaks another version of the protocol; with `DUPLICATE`, another
     * request or session is active.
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
    }
}
