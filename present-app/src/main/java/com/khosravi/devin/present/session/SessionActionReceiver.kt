package com.khosravi.devin.present.session

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.khosravi.devin.present.session.SessionContract.ACTION_STOP
import com.khosravi.devin.present.session.SessionContract.EXTRA_SESSION_ID

/** Handles the Stop action of the recording notification. The stop itself goes through [SessionController]. */
class SessionActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_STOP) return
        val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: return
        SessionController.get(context.applicationContext as Application).requestStop(sessionId, StopReason.USER)
    }
}
