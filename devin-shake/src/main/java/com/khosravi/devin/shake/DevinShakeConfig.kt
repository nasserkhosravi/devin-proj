package com.khosravi.devin.shake

/**
 * Settings for [DevinShake.init].
 *
 * @property hostBuildLabel Flavor and build type of this app, for example `DevCloudQADebug`.
 * Devin stores it with the session. It is information only, never a proof of identity.
 * @property listener Receives what the module does, for diagnostics. Never called on the main thread.
 */
class DevinShakeConfig(
    val hostBuildLabel: String,
    val listener: Listener? = null,
) {

    init {
        require(hostBuildLabel.isNotBlank()) { "hostBuildLabel must not be blank" }
    }

    interface Listener {
        fun onEvent(event: DevinShakeEvent)
    }
}
