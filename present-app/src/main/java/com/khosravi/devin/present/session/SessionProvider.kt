package com.khosravi.devin.present.session

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.util.Log
import com.khosravi.devin.present.session.SessionContract.METHOD_CANCEL
import com.khosravi.devin.present.session.SessionContract.METHOD_START
import com.khosravi.devin.present.session.SessionContract.METHOD_STATE
import com.khosravi.devin.present.session.SessionContract.STATUS_INVALID_REQUEST

/**
 * The entry point for session requests from client apps (the `devin-shake` module). It is
 * exported without a permission on purpose: the caller is identified by its UID, which the
 * binder supplies, and is accepted only when it is a registered client. See [SessionCallerResolver].
 *
 * The provider holds no data of its own, so `query`, `insert`, `update` and `delete` do nothing.
 */
class SessionProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    /** The client's method call. Android 29 and newer uses the first form, older versions the second. */
    override fun call(authority: String, method: String, arg: String?, extras: Bundle?): Bundle? = handleCall(method, extras)

    @Deprecated("Called on Android 9 and older")
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = handleCall(method, extras)

    private fun handleCall(method: String, extras: Bundle?): Bundle? {
        val app = context?.applicationContext as? Application
            ?: return SessionContract.response(STATUS_INVALID_REQUEST, "Devin is not ready")
        return try {
            val controller = SessionController.get(app)
            val callingUid = Binder.getCallingUid()
            when (method) {
                METHOD_START -> controller.startFromRequest(extras, callingUid)
                METHOD_STATE -> controller.stateOfRequest(extras, callingUid)
                METHOD_CANCEL -> controller.cancelRequest(extras, callingUid)
                else -> SessionContract.response(STATUS_INVALID_REQUEST, "Unknown method $method")
            }
        } catch (exception: Exception) {
            // A request that cannot be read is rejected. It must never crash Devin.
            Log.w(TAG, "A session request was rejected", exception)
            SessionContract.response(STATUS_INVALID_REQUEST, "The request could not be read")
        }
    }

    override fun getType(uri: Uri): String? = null

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private companion object {
        private const val TAG = "SessionProvider"
    }
}
