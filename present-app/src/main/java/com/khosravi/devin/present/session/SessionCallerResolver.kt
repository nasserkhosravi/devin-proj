package com.khosravi.devin.present.session

import android.content.Context

/**
 * Decides which app is calling Devin's session provider.
 *
 * The caller is identified by its UID, which the binder supplies and which no other app can
 * forge. The UID is accepted only when exactly one of its packages is a registered client,
 * meaning an app that has written to Devin's log provider before. That package is then the
 * caller, and its logs are the ones a report reads. A UID with no registered client, or with
 * more than one, is refused: in the second case Devin cannot tell which app is calling.
 *
 * Devin does not check which signing certificate a caller was built with. A debug build and a
 * release build of one app are the same client here.
 *
 * The class is open and [resolve] can be replaced, so that a test can decide the caller without
 * the package manager.
 */
open class SessionCallerResolver(context: Context) {

    private val packageManager = context.packageManager

    /** The package name of the app behind [callingUid], when it is exactly one registered client. */
    open fun resolve(callingUid: Int, registeredClients: Set<String>): String? =
        packageManager.getPackagesForUid(callingUid)
            // A shared user ID maps one UID to several packages. Each is judged on its own, and the
            // UID is accepted only when exactly one of them is a registered client.
            ?.filter { it in registeredClients }
            ?.singleOrNull()
}
