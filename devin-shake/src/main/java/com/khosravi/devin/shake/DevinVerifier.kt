package com.khosravi.devin.shake

import android.content.pm.PackageManager
import android.os.Build
import android.util.Log

/**
 * Finds the Devin App and checks that it is one of the builds this host trusts, by package name and
 * signing certificate. A package name can be copied by another app; a signing key can't.
 */
internal class DevinVerifier(
    private val packageManager: PackageManager,
    trustedCertificates: List<String>,
) {
    private val trustedDigests: List<ByteArray> = trustedCertificates.map(::hexToBytes)

    private var warned = false

    /** The Devin App's package name, or `null` when it is not installed or not a trusted build. */
    fun trustedDevinPackage(): String? {
        val holder = try {
            packageManager.resolveContentProvider(SessionContract.SESSION_AUTHORITY, 0)?.packageName
        } catch (exception: Exception) {
            null
        }
        if (holder != SessionContract.DEVIN_PACKAGE) return null
        val trusted = trustedDigests.any { isSignedWith(packageManager, holder, it) }
        if (!trusted && !warned) {
            warned = true
            Log.w(TAG, "Session requests are not sent: '$holder' holds Devin's session authority " +
                    "but its signing certificate is not in DevinShakeConfig.")
        }
        return if (trusted) holder else null
    }

    private fun hexToBytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** The platform's check on API 28 and newer (it handles key rotation), SHA-256 of the signatures below. */
    private fun isSignedWith(packageManager: PackageManager, packageName: String, digest: ByteArray): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageManager.hasSigningCertificate(packageName, digest, PackageManager.CERT_INPUT_SHA256)
        } else {
            @Suppress("DEPRECATION")
            val signatures = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures.orEmpty()
            signatures.any { signature ->
                java.security.MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).contentEquals(digest)
            }
        }
    } catch (exception: PackageManager.NameNotFoundException) {
        false
    }

    private companion object {
        private const val TAG = "DevinShake"
    }
}
