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

    override fun takeSession(intent: Intent?): SessionRecord? = null

    override fun takeSessionAsync(intent: Intent?, onResolved: (SessionRecord?) -> Unit): Boolean {
        val clientPackage = appPref.sessionTestClientId
            ?: run {
                Toast.makeText(this, R.string.session_pick_test_app_first, Toast.LENGTH_LONG).show()
                return false
            }
        appLabel = clientLabel(clientPackage)
        controller.startAndTakeFromDevinAsync(clientPackage) { outcome ->
            when (outcome) {
                is SessionController.StartConsentResult.Taken -> onResolved(outcome.record)
                SessionController.StartConsentResult.AlreadyActiveOrNotClient -> {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, R.string.session_already_active, Toast.LENGTH_LONG).show()
                    }
                    onResolved(null)
                }
                SessionController.StartConsentResult.Unavailable -> {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, R.string.session_request_unavailable, Toast.LENGTH_LONG).show()
                    }
                    onResolved(null)
                }
            }
        }
        return true
    }
}
