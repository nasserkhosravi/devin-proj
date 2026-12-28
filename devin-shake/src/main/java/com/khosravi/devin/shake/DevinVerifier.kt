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
     * `null` when the Devin App can take a new session request and open its consent screen. Else
     * [DevinShakeEvent.REASON_DEVIN_NOT_INSTALLED] or [DevinShakeEvent.REASON_DEVIN_OUTDATED],
     * also when the consent screen exists but another app cannot open it.
     */
    fun unavailableReason(): String? {
        try {
            packageManager.getPackageInfo(SessionContract.DEVIN_PACKAGE, 0)
        } catch (exception: PackageManager.NameNotFoundException) {
            return DevinShakeEvent.REASON_DEVIN_NOT_INSTALLED
        }
        // A request is sent to the app that holds Devin's session authority, so it must be Devin.
        val provider = try {
            packageManager.resolveContentProvider(SessionContract.SESSION_AUTHORITY, 0)
        } catch (exception: Exception) {
            null
        }
        val consentScreen = try {
            packageManager.getActivityInfo(SessionContract.SESSION_COMPONENT, 0)
        } catch (exception: Exception) {
            null
        }
        // A screen that Android refuses to start is no use: the request would be given back at once.
        val hasProvider = provider?.packageName == SessionContract.DEVIN_PACKAGE && provider.isEnabled
        val hasConsentScreen = consentScreen?.let(::isOpenToOtherApps) == true
        return if (hasProvider && hasConsentScreen) null
        else DevinShakeEvent.REASON_DEVIN_OUTDATED
    }

    /**
     * `null` when an already-accepted session request may still be polled or cancelled through
     * Devin's session provider, or when a transient PackageManager lookup failure prevents
     * deciding (so the controller's polling grace period applies instead of aborting early).
     *
     * Unlike [unavailableReason], this does not require the consent Activity, which is only used
     * when launching a new request.
     */
    fun unavailableForSessionCall(): String? {
        try {
            packageManager.getPackageInfo(SessionContract.DEVIN_PACKAGE, 0)
        } catch (exception: PackageManager.NameNotFoundException) {
            return DevinShakeEvent.REASON_DEVIN_NOT_INSTALLED
        } catch (exception: Exception) {
            // Transient PackageManager failure: let the provider call and polling grace period decide.
            return null
        }
        val provider = try {
            packageManager.resolveContentProvider(SessionContract.SESSION_AUTHORITY, 0)
        } catch (exception: Exception) {
            // Transient lookup failure must not masquerade as an outdated Devin installation.
            return null
        }
        val hasProvider = provider?.packageName == SessionContract.DEVIN_PACKAGE && provider.isEnabled
        return if (hasProvider) null else DevinShakeEvent.REASON_DEVIN_OUTDATED
    }

    /**
     * Whether another app may start [screen]. One that is not exported, is disabled or is protected
     * by a permission is there, but Android refuses to start it from another app, so no request may
     * be sent.
     */
    private fun isOpenToOtherApps(screen: ActivityInfo): Boolean =
        screen.exported && screen.isEnabled && screen.permission == null
}
