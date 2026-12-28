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
import androidx.activity.OnBackPressedCallback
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
 * What Devin's two consent screens share: Android's capture prompt, what happens when it is
 * answered, and the screen the tester sees while no prompt is open.
 *
 * A session is taken once, so the same request never asks twice. Android's permission is asked
 * for on every start, since its answer counts for one capture only. When the screen is
 * recreated while it is open, a rotation for example, its state is restored as it was: a prompt
 * that was open still is, and its answer arrives here; a screen that waited for the tester's
 * Start shows that again.
 */
abstract class SessionConsentActivity : BaseActivity() {

    protected open val controller: SessionController
        get() = controllerOverride ?: SessionController.get(application as android.app.Application)

    /** Test seam so Robolectric screens can share a single store/controller with assertions. */
    internal var controllerOverride: SessionController? = null

    private var record by mutableStateOf<SessionRecord?>(null)
    protected var appLabel by mutableStateOf("")
    private var notificationsEnabled by mutableStateOf(true)
    private var loadingSession by mutableStateOf(false)

    /** Monotonic token: only the latest acquisition/lookup may touch this activity instance. */
    private var acquisitionGeneration = 0L
    private var pendingRestoredSessionId: String? = null
    private var disposed = false

    // Leaving the screen before Android's prompt opens gives the session back. While the prompt
    // is open, back does nothing here: the prompt is Android's, and its answer ends this screen.
    private val leaveScreenCallback = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = cancel()
    }

    /** Whether Android's capture prompt is open. Back is ignored from the moment it is asked for. */
    private val waitingForConsentState = mutableStateOf(false)
    private var waitingForConsent: Boolean
        get() = waitingForConsentState.value
        set(promptIsOpen) {
            waitingForConsentState.value = promptIsOpen
            leaveScreenCallback.isEnabled = !promptIsOpen
        }

    /** True once a prompt was opened for [record]; only that prompt's answer may be handled. */
    private var openedPromptForSessionId: String? = null

    private val consentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        onConsentResult(result.resultCode, result.data)
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { refreshNotificationState() }

    /**
     * The session to ask consent for, or `null` when there is nothing left to ask for. A screen
     * that returns `null` says why before it does.
     */
    protected open fun takeSession(intent: Intent?): SessionRecord? = null

    /**
     * Non-blocking session acquisition. The default implementation runs [takeSession] on
     * Devin's store reader and delivers on the main thread, so screens never block main on storage.
     * Returns `false` only when a subclass handles acquisition itself and returns `true`.
     */
    protected open fun takeSessionAsync(intent: Intent?, onResolved: (SessionRecord?) -> Unit): Boolean {
        controller.runStoreWorkAsync {
            val taken = try {
                takeSession(intent)
            } catch (exception: Exception) {
                null
            }
            controller.postToMain { onResolved(taken) }
        }
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val generation = ++acquisitionGeneration
        val restoredId = savedInstanceState?.getString(STATE_SESSION_ID)
        pendingRestoredSessionId = restoredId
        if (restoredId != null) {
            loadingSession = true
            controller.isPendingConsentAsync(restoredId) { current ->
                if (disposed || generation != acquisitionGeneration) return@isPendingConsentAsync
                loadingSession = false
                if (current == null) {
                    finish()
                    return@isPendingConsentAsync
                }
                pendingRestoredSessionId = null
                record = current
                waitingForConsent = savedInstanceState.getBoolean(STATE_WAITING_FOR_CONSENT)
                if (waitingForConsent) openedPromptForSessionId = current.sessionId
                appLabel = clientLabel(current.clientPackage)
            }
        } else if (takeSessionAsync(intent) { taken -> onAsyncSessionTaken(generation, taken) }) {
            loadingSession = true
        } else {
            loadingSession = false
            finish()
        }
        refreshNotificationState()
        onBackPressedDispatcher.addCallback(this, leaveScreenCallback)
        setContent {
            DevinScreen {
                SessionConsentScreen(
                    appLabel = appLabel,
                    notificationsEnabled = notificationsEnabled,
                    waitingForConsent = waitingForConsent,
                    startEnabled = !loadingSession && record != null,
                    onEnableNotifications = ::requestNotifications,
                    onStartClick = ::askForConsent,
                    onCancelClick = ::cancel,
                )
            }
        }
    }

    private fun onAsyncSessionTaken(generation: Long, taken: SessionRecord?) {
        // A callback from an older or superseded acquisition must never touch the newer request.
        // Note: the activity's own async take is what claimed `taken` (consentShownAtUtcMs was
        // stamped by this take), so releasing an obsolete callback cannot cancel a request that
        // belongs to another live screen unless that other screen already advanced it.
        if (disposed || generation != acquisitionGeneration || isFinishing || isDestroyed) {
            if (taken != null) releaseOrphanedTake(taken)
            return
        }
        loadingSession = false
        if (taken == null) {
            finish()
            return
        }
        pendingRestoredSessionId = null
        record = taken
        appLabel = clientLabel(taken.clientPackage)
        if (taken.source == SessionSource.SHAKE) {
            askForConsent()
        }
    }

    /**
     * A take that was claimed by this screen but arrived after the screen moved on or died:
     * give it back only if it is still in the consent-waiting state (never stop a recording
     * that another screen has already started or ended).
     */
    private fun releaseOrphanedTake(taken: SessionRecord) {
        // Release via the consent-denied transition (which only touches PENDING_CONSENT records),
        // never requestStop, so a newer owner that already started recording is never stopped.
        controller.cancelPendingConsentAsync(taken.sessionId)
    }

    override fun onDestroy() {
        disposed = true
        acquisitionGeneration++
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_SESSION_ID, record?.sessionId ?: pendingRestoredSessionId)
        outState.putBoolean(STATE_WAITING_FOR_CONSENT, waitingForConsent)
        super.onSaveInstanceState(outState)
    }

    /**
     * Android brings back a screen of its task that is still open instead of opening another one,
     * and hands it what it was opened with a second time. Such a screen is left over when Android's
     * prompt of its session closed while the app under test was in front of it: the answer of the
     * prompt reaches the screen only when it comes to the front again, or never, and its session
     * ended meanwhile. A new request is then accepted, and it must not be lost with the old screen.
     *
     * A screen whose session ended steps aside: it ends, and opens a new screen for what arrived,
     * so that the answer of the old prompt, which may still be on its way, cannot end the session of
     * the new request. A screen whose session still waits for consent keeps it: no request is new
     * while that session is active, and it opens no second prompt.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val currentSessionId = record?.sessionId ?: pendingRestoredSessionId
        val generation = ++acquisitionGeneration
        controller.evaluateNewIntentAsync(currentSessionId, intent) { decision ->
            if (disposed || isFinishing || isDestroyed || generation != acquisitionGeneration) return@evaluateNewIntentAsync
            when (decision) {
                is SessionController.ConsentIntentDecision.KeepCurrent -> {
                    // Current session is still waiting for consent: keep it, ignore duplicate/stale intents.
                }
                is SessionController.ConsentIntentDecision.Replace -> {
                    // If an acquisition was still in flight for a session that never landed, release it safely.
                    val pendingRecord = record
                    record = null
                    pendingRestoredSessionId = null
                    if (pendingRecord != null && pendingRecord.consentShownAtUtcMs != null) {
                        releaseOrphanedTake(pendingRecord)
                    }
                    finish()
                    startActivity(decision.intent)
                }
            }
        }
    }

    private fun askForConsent() {
        val current = record ?: return finish()
        try {
            // A new permission is requested every time: Android's answer counts for one session only.
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
            waitingForConsent = true
            openedPromptForSessionId = current.sessionId
            consentLauncher.launch(manager.createScreenCaptureIntent())
        } catch (exception: Exception) {
            controller.onConsentDeniedAsync(current.sessionId, declined = false)
            Toast.makeText(this, R.string.session_recording_not_started, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private fun onConsentResult(resultCode: Int, data: Intent?) {
        // Ignore answers when this screen no longer tracks a prompt (e.g. after stepping aside for a
        // new intent, or after cancel). A recreated screen restores openedPromptForSessionId once its
        // async lookup lands; an answer arriving before that is ignored and the session is left for its
        // own consent timeout or explicit close, never cancelling a different/newer request.
        if (openedPromptForSessionId == null || openedPromptForSessionId != record?.sessionId) {
            if (record == null) finish()
            return
        }
        val current = record ?: return finish()
        record = null
        openedPromptForSessionId = null
        if (resultCode == Activity.RESULT_OK && data != null) {
            controller.onConsentGrantedAsync(current.sessionId) { granted ->
                if (disposed || isDestroyed) {
                    if (granted != null) controller.requestStopAsync(granted.sessionId, StopReason.USER)
                    return@onConsentGrantedAsync
                }
                if (granted != null) {
                    try {
                        RecordingService.start(this, granted, resultCode, data)
                        // Started from Devin: the app under test comes to the front for the tester.
                        if (granted.source == SessionSource.NOTIFICATION) openClient(granted.clientPackage)
                    } catch (exception: Exception) {
                        controller.runStoreWorkAsync {
                            controller.onRecordingFailedToStart(granted.sessionId, "The recording service could not start: ${exception.message}")
                        }
                        Toast.makeText(this, R.string.session_recording_not_started, Toast.LENGTH_LONG).show()
                    }
                }
                finish()
            }
        } else {
            controller.onConsentDeniedAsync(current.sessionId, declined = true)
            // Close our window at once while persistence completes on storeReader.
            finish()
        }
    }

    /** The tester leaves before Android's prompt: the request is given back unused. */
    private fun cancel() {
        loadingSession = false
        acquisitionGeneration++
        val toRelease = record
        record = null
        pendingRestoredSessionId = null
        if (toRelease != null) {
            controller.requestStopAsync(toRelease.sessionId, StopReason.USER)
        }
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

    protected fun clientLabel(packageName: String): String = try {
        val info = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(info).toString()
    } catch (exception: PackageManager.NameNotFoundException) {
        packageName
    }

    private companion object {
        private const val STATE_SESSION_ID = "session_id"
        private const val STATE_WAITING_FOR_CONSENT = "waiting_for_consent"
    }
}

/**
 * The consent screen a client app opens, the one the `devin-shake` module names in the session
 * contract. It is exported for that purpose and takes one thing: the id of a request that Devin
 * has already accepted. It starts no session by itself. An id that is unknown, used, expired or
 * empty shows nothing and starts nothing. Android's capture prompt opens at once.
 */
class SessionRequestActivity : SessionConsentActivity() {

    override fun takeSessionAsync(intent: Intent?, onResolved: (SessionRecord?) -> Unit): Boolean {
        val requestId = intent?.getStringExtra(SessionContract.KEY_REQUEST_ID)?.takeIf { it.isNotBlank() }
        if (requestId == null) {
            Toast.makeText(this, R.string.session_request_unavailable, Toast.LENGTH_LONG).show()
            onResolved(null)
            return true
        }
        controller.takeForConsentAsync(requestId = requestId, sessionId = null) { taken ->
            if (taken == null) {
                // Nothing is left to ask consent for: the request is unknown, was already used, or expired.
                Toast.makeText(this, R.string.session_request_unavailable, Toast.LENGTH_LONG).show()
            }
            onResolved(taken)
        }
        return true
    }

    override fun takeSession(intent: Intent?): SessionRecord? {
        val requestId = intent?.getStringExtra(SessionContract.KEY_REQUEST_ID)?.takeIf { it.isNotBlank() }
        val taken = if (requestId == null) null else controller.takeForConsent(requestId = requestId, sessionId = null)
        if (taken == null) {
            controller.postToMain {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this, R.string.session_request_unavailable, Toast.LENGTH_LONG).show()
                }
            }
        }
        return taken
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionConsentScreen(
    appLabel: String,
    notificationsEnabled: Boolean,
    waitingForConsent: Boolean,
    startEnabled: Boolean,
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
                Button(onClick = onStartClick, enabled = startEnabled, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.session_action_start))
                }
                TextButton(onClick = onCancelClick, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.session_action_cancel))
                }
            }
        }
    }
}
