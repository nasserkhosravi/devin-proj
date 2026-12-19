package com.khosravi.devin.shake

import android.content.pm.ActivityInfo
import android.content.pm.PackageManager

/**
 * Finds the Devin App and checks that it can take a session request: it is installed, its package
 * holds the session provider, and it has the consent screen, open to other apps.
 *
 * The module does not check which signing certificate the Devin App was built with, so it works
 * with any Devin build: a debug build and a release build need no signing key in common.
 *
 * Whether the Devin App speaks this module's version of the protocol is answered by the Devin App
 * itself, with `OUTDATED`.
 */
internal class DevinVerifier(private val packageManager: PackageManager) {

    /**
     * `null` when the Devin App can take a session request. Else [DevinShakeEvent.REASON_DEVIN_NOT_INSTALLED]
     * or [DevinShakeEvent.REASON_DEVIN_OUTDATED], also when the consent screen exists but another
     * app cannot open it.
     */
    fun unavailableReason(): String? {
        try {
            packageManager.getPackageInfo(SessionContract.DEVIN_PACKAGE, 0)
        } catch (exception: PackageManager.NameNotFoundException) {
            return DevinShakeEvent.REASON_DEVIN_NOT_INSTALLED
        }
        // A request is sent to the app that holds Devin's session authority, so it must be Devin.
        val providerPackage = try {
            packageManager.resolveContentProvider(SessionContract.SESSION_AUTHORITY, 0)?.packageName
        } catch (exception: Exception) {
            null
        }
        val consentScreen = try {
            packageManager.getActivityInfo(SessionContract.SESSION_COMPONENT, 0)
        } catch (exception: PackageManager.NameNotFoundException) {
            null
        }
        // A screen that Android refuses to start is no use: the request would be given back at once.
        val hasConsentScreen = consentScreen?.let(::isOpenToOtherApps) == true
        return if (providerPackage == SessionContract.DEVIN_PACKAGE && hasConsentScreen) null
        else DevinShakeEvent.REASON_DEVIN_OUTDATED
    }

    /**
     * Whether another app may start [screen]. One that is not exported, is disabled or is protected
     * by a permission is there, but Android refuses to start it from another app, so no request may
     * be sent.
     */
    private fun isOpenToOtherApps(screen: ActivityInfo): Boolean =
        screen.exported && screen.isEnabled && screen.permission == null
}
