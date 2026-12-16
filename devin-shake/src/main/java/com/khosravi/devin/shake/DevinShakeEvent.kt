package com.khosravi.devin.shake

/** What [DevinShake] did. Sent to [DevinShakeConfig.listener]. */
sealed class DevinShakeEvent {

    /** The device was shaken while an Activity of this app was resumed. */
    class ShakeDetected : DevinShakeEvent()

    /** Devin accepted the request and its consent screen was started. */
    class SessionLaunched(val requestId: String, val sessionId: String?) : DevinShakeEvent()

    /** Devin answered the request with [status], and nothing was started. */
    class RequestRejected(val status: String, val detail: String?) : DevinShakeEvent()

    /** Devin's state of the last started session. `NOT_FOUND` when Devin has no record of it. */
    class SessionState(val state: String) : DevinShakeEvent()

    /** No request was made or nothing was started, because of [reason]. */
    class Failed(val reason: String) : DevinShakeEvent()
}
