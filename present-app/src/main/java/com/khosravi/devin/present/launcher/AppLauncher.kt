package com.khosravi.devin.present.launcher

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri

sealed interface LaunchResult {
    data object Success : LaunchResult
    data class Failure(val reason: Reason) : LaunchResult

    enum class Reason { NoHandler, NotExported }
}

/**
 * The exact intent a client receives for [input]: the deeplink as [Intent.ACTION_VIEW], restricted to
 * [packageId], with its JSON as a String extra when a key and value are both set. Shared by normal launches and
 * home-screen shortcuts so the payload is never built twice.
 */
fun clientLaunchIntent(packageId: String, input: LaunchInput): Intent {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(input.deeplink)).setPackage(packageId)
    if (input.extraKey != null && input.extraValue != null) intent.putExtra(input.extraKey, input.extraValue)
    return intent
}

/**
 * Opens [input]'s deeplink in the client [packageId] only (never a browser or another app), with its JSON as a
 * String extra when one is set. Fails when no exported activity of the client handles the link.
 */
fun launchClient(context: Context, packageId: String, input: LaunchInput): LaunchResult {
    val intent = clientLaunchIntent(packageId, input)
    return try {
        context.startActivity(intent)
        LaunchResult.Success
    } catch (_: ActivityNotFoundException) {
        LaunchResult.Failure(LaunchResult.Reason.NoHandler)
    } catch (_: SecurityException) {
        // The matching activity isn't exported.
        LaunchResult.Failure(LaunchResult.Reason.NotExported)
    }
}
