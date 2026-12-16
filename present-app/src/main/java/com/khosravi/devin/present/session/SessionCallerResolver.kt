package com.khosravi.devin.present.session

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.khosravi.devin.present.data.AppPref
import java.security.MessageDigest

/**
 * Decides which app is calling Devin's session provider, and whether it may start a session.
 *
 * The caller is identified by its UID, which the binder supplies and which cannot be forged,
 * and then by that package's signing certificate. A package name alone proves nothing: any
 * app can be published under a chosen name.
 *
 * A caller is approved when both hold:
 *
 * - it is a registered Devin client, meaning it has written to Devin's log provider before;
 * - its signing certificate is one of the certificates the tester approved for it in Devin's
 *   Session screen, or it is the certificate Devin itself is signed with. The second rule
 *   covers two debug builds made on one workstation, which share the debug key.
 *
 * The class is open and [resolve] can be replaced, so that tests can decide the caller without
 * the package manager.
 */
open class SessionCallerResolver(
    private val context: Context,
    private val appPref: AppPref,
) {
    private val packageManager = context.packageManager

    /** The package name of the app behind [callingUid], when it is an approved client. */
    open fun resolve(callingUid: Int, registeredClients: Set<String>): String? {
        val packages = packageManager.getPackagesForUid(callingUid) ?: return null
        // A shared user ID maps one UID to several packages. Each is judged by its own certificate,
        // and the UID is accepted only when exactly one of them qualifies.
        return packages.filter { it in registeredClients && isApproved(it) }.singleOrNull()
    }

    /** Whether [packageName] is signed with an approved certificate, or with Devin's own. */
    fun isApproved(packageName: String): Boolean = hasApprovedCertificate(packageName)

    /** Whether this installed app is signed with [sha256Hex]. */
    fun isSignedWith(packageName: String, sha256Hex: String): Boolean =
        isSignedWithDigest(packageName, hexToBytes(normalize(sha256Hex)))

    /** The SHA-256 digest of the certificate [packageName] is signed with, in lowercase hex. */
    fun certificateDigestOf(packageName: String): String? {
        val signatures = try {
            val info = packageManager.getPackageInfo(packageName, signingFlags())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners.orEmpty()
            } else {
                @Suppress("DEPRECATION")
                info.signatures.orEmpty()
            }
        } catch (exception: PackageManager.NameNotFoundException) {
            return null
        }
        return signatures.firstOrNull()?.let { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }

    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    /** The SHA-256 digest of Devin's own signing certificate, in lowercase hex. */
    fun ownCertificateDigest(): String? = certificateDigestOf(context.packageName)

    private fun hasApprovedCertificate(packageName: String): Boolean {
        val approved = appPref.approvedSessionCallers.filter { it.substringBefore('|') == packageName }
        if (approved.any { entry -> isSignedWith(packageName, entry.substringAfter('|')) }) return true
        val ownDigest = ownCertificateDigest() ?: return false
        return isSignedWith(packageName, ownDigest)
    }

    private fun isSignedWithDigest(packageName: String, digest: ByteArray): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageManager.hasSigningCertificate(packageName, digest, PackageManager.CERT_INPUT_SHA256)
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures.orEmpty()
                .any { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).contentEquals(digest) }
        }
    } catch (exception: PackageManager.NameNotFoundException) {
        false
    }

    private fun normalize(digest: String) = digest.filter { it.isLetterOrDigit() }.lowercase()

    private fun hexToBytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
