package com.khosravi.devin.present.session

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import com.khosravi.devin.present.R
import com.khosravi.devin.present.arch.BaseActivity
import com.khosravi.devin.present.uikit.layout.DevinScreen
import com.khosravi.devin.present.uikit.theme.spacing

/**
 * Devin's consent screen. A session request from a client app (a shake) opens Android's capture
 * prompt at once, with nothing in between. A session started from Devin's notification shows
 * what the tester needs to know first, and asks before the prompt opens.
 *
 * The screen takes the request once, and only while it is valid, so launching it again with
 * the same request shows nothing. Android's permission is asked for on every start.
 */
class SessionRequestActivity : BaseActivity() {

    private val controller by lazy { SessionController.get(application as android.app.Application) }

    private var record by mutableStateOf<SessionRecord?>(null)
    private var appLabel by mutableStateOf("")
    private var notificationsEnabled by mutableStateOf(true)
    private var waitingForConsent by mutableStateOf(false)

    private val consentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        onConsentResult(result.resultCode, result.data)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { refreshNotificationState() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val restoredId = savedInstanceState?.getString(STATE_SESSION_ID)
        if (restoredId != null) {
            // Recreated while Android's prompt was open (a rotation): keep waiting, never ask twice.
            val current = controller.session(restoredId)
            if (current?.state != SessionState.PENDING_CONSENT) {
                finish()
                return
            }
            record = current
            waitingForConsent = true
        } else {
            val clientId = intent?.getStringExtra(SessionContract.EXTRA_CLIENT_ID)
            val taken = if (clientId != null) {
                // Devin's "Record session" notification: the session is created here, for the app picked in Devin.
                val created = controller.startFromDevin(clientId)
                if (created == null) {
                    // Another session is active: Devin allows one at a time.
                    Toast.makeText(this, R.string.session_already_active, Toast.LENGTH_LONG).show()
                    finish()
                    return
                }
                controller.takeForConsent(requestId = null, sessionId = created.sessionId)
            } else {
                controller.takeForConsent(
                    requestId = intent?.getStringExtra(SessionContract.KEY_REQUEST_ID),
                    sessionId = intent?.getStringExtra(SessionContract.EXTRA_SESSION_ID),
                )
            }
            if (taken == null) {
                // Nothing is left to ask consent for: the request expired, was already used, or is unknown.
                Toast.makeText(this, R.string.session_request_unavailable, Toast.LENGTH_LONG).show()
                finish()
                return
            }
            record = taken
            if (taken.source == SessionSource.SHAKE) {
                // Record immediately: Android's prompt opens with no screen of Devin in between.
                waitingForConsent = true
                askForConsent()
            }
        }
        appLabel = clientLabel(record?.clientPackage.orEmpty())
        refreshNotificationState()
        setContent {
            DevinScreen {
                SessionConsentScreen(
                    appLabel = appLabel,
                    notificationsEnabled = notificationsEnabled,
                    waitingForConsent = waitingForConsent,
                    onEnableNotifications = ::requestNotifications,
                    onStartClick = ::askForConsent,
                    onCancelClick = ::cancel,
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_SESSION_ID, record?.sessionId)
        super.onSaveInstanceState(outState)
    }

    private fun askForConsent() {
        val current = record ?: return finish()
        try {
            // A new permission is requested every time: Android's answer counts for one session only.
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
            waitingForConsent = true
            consentLauncher.launch(manager.createScreenCaptureIntent())
        } catch (exception: Exception) {
            controller.onConsentDenied(current.sessionId, declined = false)
            Toast.makeText(this, R.string.session_recording_not_started, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun onConsentResult(resultCode: Int, data: Intent?) {
        val current = record ?: return finish()
        if (resultCode == Activity.RESULT_OK && data != null) {
            val granted = controller.onConsentGranted(current.sessionId)
            if (granted != null) {
                try {
                    RecordingService.start(this, granted, resultCode, data)
                    // Started from Devin: the app under test comes to the front for the tester.
                    if (granted.source == SessionSource.NOTIFICATION) openClient(granted.clientPackage)
                } catch (exception: Exception) {
                    controller.onRecordingFailedToStart(granted.sessionId, "The recording service could not start: ${exception.message}")
                    Toast.makeText(this, R.string.session_recording_not_started, Toast.LENGTH_LONG).show()
                }
            }
        } else {
            controller.onConsentDenied(current.sessionId, declined = true)
        }
        record = null
        finish()
    }

    /** The tester leaves before Android's prompt: the request is given back unused. */
    private fun cancel() {
        record?.let { controller.requestStop(it.sessionId, StopReason.USER) }
        record = null
        finish()
    }

    private fun openClient(packageName: String) {
        try {
            packageManager.getLaunchIntentForPackage(packageName)?.let {
                startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        } catch (exception: ActivityNotFoundException) {
            // The app has no screen to open: the recording runs, and the tester opens it by hand.
        }
    }

    private fun refreshNotificationState() {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        notificationsEnabled = granted && NotificationManagerCompat.from(this).areNotificationsEnabled()
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        // The permission is given but Devin's notifications are off, or the device is older: system settings.
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", packageName, null))
        }
        try {
            startActivity(intent)
        } catch (exception: ActivityNotFoundException) {
            // No settings screen for it on this device: the in-app Stop control remains.
        }
    }

    private fun clientLabel(packageName: String): String = try {
        val info = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(info).toString()
    } catch (exception: PackageManager.NameNotFoundException) {
        packageName
    }

    private companion object {
        private const val STATE_SESSION_ID = "session_id"
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionConsentScreen(
    appLabel: String,
    notificationsEnabled: Boolean,
    waitingForConsent: Boolean,
    onEnableNotifications: () -> Unit,
    onStartClick: () -> Unit,
    onCancelClick: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(title = { Text(stringResource(R.string.session_consent_title)) })
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(MaterialTheme.spacing.medium),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (waitingForConsent) {
                Text(
                    text = stringResource(R.string.session_consent_waiting_title, appLabel),
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(MaterialTheme.spacing.medium))
                Text(text = stringResource(R.string.session_consent_waiting_body), style = MaterialTheme.typography.bodyMedium)
            } else {
                Text(
                    text = stringResource(R.string.session_consent_intro_title, appLabel),
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(MaterialTheme.spacing.medium))
                Text(text = stringResource(R.string.session_consent_intro_body), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(MaterialTheme.spacing.medium))

                // Shown before the test, so the tester knows how to stop when the notification can't be shown.
                if (notificationsEnabled) {
                    Text(text = stringResource(R.string.session_notification_available), style = MaterialTheme.typography.bodyMedium)
                } else {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(MaterialTheme.spacing.medium)) {
                            Text(text = stringResource(R.string.session_notification_unavailable_title), style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.height(MaterialTheme.spacing.small))
                            Text(text = stringResource(R.string.session_notification_unavailable_body), style = MaterialTheme.typography.bodySmall)
                            TextButton(onClick = onEnableNotifications) {
                                Text(stringResource(R.string.session_notification_enable), color = MaterialTheme.colorScheme.onErrorContainer)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(MaterialTheme.spacing.large))
                Button(onClick = onStartClick, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.session_action_start))
                }
                TextButton(onClick = onCancelClick, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.session_action_cancel))
                }
            }
        }
    }
}
