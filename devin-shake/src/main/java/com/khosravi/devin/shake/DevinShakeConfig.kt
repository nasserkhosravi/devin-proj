package com.khosravi.devin.shake

/**
 * Settings for [DevinShake.init].
 *
 * @property trustedDevinCertificates SHA-256 digests of the signing certificates of the Devin App
 * builds this app may start a session from. A Devin App signed with another certificate is not
 * used. Digests are accepted with or without `:` separators, as printed by `keytool -list -v` or
 * `apksigner verify --print-certs`. At least one is required.
 * @property hostBuildLabel Flavor and build type of this app, for example `DevCloudQADebug`.
 * Devin stores it with the session. It is information only, never a proof of identity.
 * @property listener Receives what the module does, for diagnostics. Never called on the main thread.
 */
class DevinShakeConfig(
    devinCertificates: List<String>,
    val hostBuildLabel: String,
    val listener: Listener? = null,
) {
    internal val trustedDevinCertificates: List<String> = devinCertificates.map(::normalizeDigest)

    init {
        require(devinCertificates.isNotEmpty()) { "At least one Devin certificate digest is needed" }
        require(hostBuildLabel.isNotBlank()) { "hostBuildLabel must not be blank" }
    }

    interface Listener {
        fun onEvent(event: DevinShakeEvent)
    }

    private companion object {
        private fun normalizeDigest(digest: String): String {
            val hex = digest.filter { it.isLetterOrDigit() }.lowercase()
            require(hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }) {
                "A SHA-256 certificate digest has 64 hex characters: $digest"
            }
            return hex
        }
    }
}
