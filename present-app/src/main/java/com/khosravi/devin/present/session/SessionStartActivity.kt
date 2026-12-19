package com.khosravi.devin.present.session

import android.content.Intent
import android.widget.Toast
import com.khosravi.devin.present.R

/**
 * Devin's own start screen, for a session the tester starts from Devin's notification or from
 * its session screen. It is not exported: only Devin can open it.
 *
 * The app to record is the one the tester picked in Devin, read here from Devin's own settings.
 * The intent carries nothing that could choose another app. The screen shows what the tester
 * needs to know and asks before Android's capture prompt opens.
 */
class SessionStartActivity : SessionConsentActivity() {

    override fun takeSession(intent: Intent?): SessionRecord? {
        val clientPackage = appPref.sessionTestClientId
            ?: run {
                Toast.makeText(this, R.string.session_pick_test_app_first, Toast.LENGTH_LONG).show()
                return null
            }
        val created = controller.startFromDevin(clientPackage)
            ?: run {
                // Another session is active: Devin allows one at a time. Or the app is no client.
                Toast.makeText(this, R.string.session_already_active, Toast.LENGTH_LONG).show()
                return null
            }
        val taken = controller.takeForConsent(requestId = null, sessionId = created.sessionId)
        if (taken == null) Toast.makeText(this, R.string.session_request_unavailable, Toast.LENGTH_LONG).show()
        return taken
    }
}
