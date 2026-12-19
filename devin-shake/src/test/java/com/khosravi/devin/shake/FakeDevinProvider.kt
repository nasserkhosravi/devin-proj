package com.khosravi.devin.shake

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import org.robolectric.shadows.ShadowContentResolver

/**
 * Devin's session provider, as the controller sees it. Records every call, and whether it was
 * made on the main thread, and answers from [answer].
 */
internal class FakeDevinProvider : ContentProvider() {

    class Call(val method: String, val extras: Bundle?, val onMainThread: Boolean) {
        val requestId: String? get() = extras?.getString(SessionContract.KEY_REQUEST_ID)
    }

    val calls = java.util.concurrent.CopyOnWriteArrayList<Call>()

    var answer: (Call) -> Bundle? = { call ->
        when (call.method) {
            SessionContract.METHOD_START -> start(call)
            SessionContract.METHOD_STATE -> state(call)
            else -> ok()
        }
    }

    /** What `startSession` answers. */
    var start: (Call) -> Bundle? = { ok("session-1") }

    /** What `getSessionState` answers. */
    var state: (Call) -> Bundle? = { sessionState("recording") }

    val starts get() = calls.filter { it.method == SessionContract.METHOD_START }
    val cancels get() = calls.filter { it.method == SessionContract.METHOD_CANCEL }
    val states get() = calls.filter { it.method == SessionContract.METHOD_STATE }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? = null

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = answer(record(method, extras))

    override fun call(authority: String, method: String, arg: String?, extras: Bundle?): Bundle? = answer(record(method, extras))

    private fun record(method: String, extras: Bundle?): Call {
        // A copy is kept: the caller may change its Bundle after the call.
        val call = Call(method, extras?.let { Bundle(it) }, Looper.myLooper() == Looper.getMainLooper())
        calls += call
        return call
    }

    companion object {
        fun ok(sessionId: String? = null) = Bundle().apply {
            putString(SessionContract.KEY_STATUS, SessionContract.STATUS_OK)
            sessionId?.let { putString(SessionContract.KEY_SESSION_ID, it) }
        }

        fun sessionState(state: String) = ok("session-1").apply {
            putString(SessionContract.KEY_SESSION_STATE, state)
        }

        fun rejected(status: String, detail: String? = null) = Bundle().apply {
            putString(SessionContract.KEY_STATUS, status)
            detail?.let { putString(SessionContract.KEY_DETAIL, it) }
        }

        /** Registers [provider] as the app that holds Devin's session authority. */
        fun register(provider: FakeDevinProvider, app: android.app.Application) {
            ShadowContentResolver.registerProviderInternal(SessionContract.SESSION_AUTHORITY, provider)
        }

        /** The provider declaration of the Devin App, for a PackageInfo that stands for it. */
        fun providerInfo(packageName: String, authority: String = SessionContract.SESSION_AUTHORITY) =
            ProviderInfo().apply {
                this.packageName = packageName
                this.authority = authority
                name = "com.khosravi.devin.present.session.SessionProvider"
            }
    }
}
