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
    private var newIntentGeneration = 0L
    private var pendingNewIntentGeneration: Long? = null
    private var pendingRestoredSessionId: String? = null
    private var restoredPromptSessionId: String? = null
    private var earlyConsentResult: EarlyConsentResult? = null
    private var activeAcquisition: PendingAcquisition? = null
    private var disposed = false

    private data class EarlyConsentResult(
        val sessionId: String,
        val resultCode: Int,
        val data: Intent?,
    )

    /**
     * Owns one in-flight consent acquisition so a configuration change hands it to the recreated
     * screen without re-taking the request, while real dismissal/replacement cancels the orphan.
     */
    private class PendingAcquisition(
        val requestId: String?,
        private val onOrphaned: (SessionRecord) -> Unit,
    ) {
        var resolved = false
            private set
        var delivered = false
            private set
        var cancelled = false
            private set
        private var released = false
        private var result: SessionRecord? = null
        private var onResolved: ((SessionRecord?) -> Unit)? = null

        fun attach(cb: (SessionRecord?) -> Unit, post: (() -> Unit) -> Unit) {
            if (cancelled || delivered) return
            onResolved = cb
            if (resolved) {
                val value = result
                post {
                    if (!cancelled && !delivered && onResolved === cb) {
                        delivered = true
                        onResolved = null
                        cb(value)
                    }
                }
            }
        }

        fun detach() {
            onResolved = null
        }

        fun complete(taken: SessionRecord?) {
            if (delivered) return
            if (cancelled) {
                if (taken != null && !released) {
                    released = true
                    onOrphaned(taken)
                }
                return
            }
            resolved = true
            result = taken
            val cb = onResolved ?: return
            delivered = true
            onResolved = null
            cb(taken)
        }

        fun cancel() {
            if (cancelled || delivered) return
            cancelled = true
            onResolved = null
            val taken = result
            result = null
            if (resolved && taken != null && !released) {
                released = true
                onOrphaned(taken)
            }
        }
    }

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

    /** Whether [newIntent] repeats the request this screen is currently acquiring or displaying. */
    protected open fun isDuplicateOfCurrentIntent(newIntent: Intent): Boolean = false

    /** Called on the live screen when acquisition yields no usable session before finishing. */
    protected open fun onSessionUnavailable() {}

    protected fun currentRequestId(): String? =
        record?.requestId ?: activeAcquisition?.requestId ?: intent?.getStringExtra(SessionContract.KEY_REQUEST_ID)?.takeIf { it.isNotBlank() }

    private fun clearEarlyConsentResult() {
        earlyConsentResult = null
        restoredPromptSessionId = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val generation = ++acquisitionGeneration
        val restoredId = savedInstanceState?.getString(STATE_SESSION_ID)
        @Suppress("DEPRECATION")
        val retained = (lastCustomNonConfigurationInstance as? PendingAcquisition)
            ?.takeIf { !it.delivered && !it.cancelled }
        pendingRestoredSessionId = restoredId
        if (restoredId != null) {
            retained?.cancel()
            val restoredWaiting = savedInstanceState.getBoolean(STATE_WAITING_FOR_CONSENT)
            restoredPromptSessionId = if (restoredWaiting) restoredId else null
            // Transfer a buffered early Android answer across consecutive configuration changes only
            // when it matches the restored session and outstanding prompt.
            earlyConsentResult = (lastCustomNonConfigurationInstance as? EarlyConsentResult)
                ?.takeIf { restoredWaiting && it.sessionId == restoredId }
            waitingForConsent = restoredWaiting
            loadingSession = true
            controller.isPendingConsentAsync(restoredId) { current ->
                if (disposed || generation != acquisitionGeneration) {
                    clearEarlyConsentResult()
                    return@isPendingConsentAsync
                }
                loadingSession = false
                if (current == null || current.sessionId != restoredId) {
                    clearEarlyConsentResult()
                    pendingRestoredSessionId = null
                    // Let an in-flight onNewIntent evaluation decide whether to replace or finish.
                    if (pendingNewIntentGeneration == null) {
                        finish()
                    }
                    return@isPendingConsentAsync
                }
                pendingRestoredSessionId = null
                record = current
                waitingForConsent = restoredWaiting
                if (waitingForConsent) openedPromptForSessionId = current.sessionId
                appLabel = clientLabel(current.clientPackage)
                val early = earlyConsentResult
                clearEarlyConsentResult()
                if (early != null && early.sessionId == current.sessionId && openedPromptForSessionId == current.sessionId) {
                    onConsentResult(early.resultCode, early.data)
                }
            }
        } else if (retained != null) {
            activeAcquisition = retained
            loadingSession = true
            retained.attach(
                cb = { taken -> onAsyncSessionTaken(generation, taken) },
                post = controller::postToMain,
            )
        } else {
            val acq = PendingAcquisition(
                requestId = intent?.getStringExtra(SessionContract.KEY_REQUEST_ID)?.takeIf { it.isNotBlank() },
                onOrphaned = { orphan -> controller.cancelPendingConsentAsync(orphan.sessionId) },
            )
            activeAcquisition = acq
            acq.attach(
                cb = { taken -> onAsyncSessionTaken(generation, taken) },
                post = controller::postToMain,
            )
            if (takeSessionAsync(intent) { taken -> acq.complete(taken) }) {
                loadingSession = !acq.delivered
            } else {
                acq.cancel()
                activeAcquisition = null
                loadingSession = false
                finish()
            }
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

    @Deprecated("Retains an in-flight consent acquisition across configuration changes without re-taking the request.")
    override fun onRetainCustomNonConfigurationInstance(): Any? {
        val acq = activeAcquisition
        if (acq != null && !acq.delivered && !acq.cancelled) {
            acq.detach()
            return acq
        }
        val early = earlyConsentResult
        if (early != null &&
            !disposed &&
            !isFinishing &&
            !isDestroyed &&
            early.sessionId == pendingRestoredSessionId &&
            early.sessionId == restoredPromptSessionId
        ) {
            return early
        }
        return super.onRetainCustomNonConfigurationInstance()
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
        activeAcquisition = null
        loadingSession = false
        if (taken == null) {
            onSessionUnavailable()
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
        newIntentGeneration++
        pendingNewIntentGeneration = null
        clearEarlyConsentResult()
        val acq = activeAcquisition
        activeAcquisition = null
        if (acq != null) {
            if (isChangingConfigurations) {
                acq.detach()
            } else {
                acq.cancel()
            }
        }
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
        val acquisitionInFlight = activeAcquisition?.let { !it.delivered && !it.cancelled } == true
        if (currentSessionId == null && acquisitionInFlight) {
            if (isDuplicateOfCurrentIntent(intent)) return
            acquisitionGeneration++
            newIntentGeneration++
            pendingNewIntentGeneration = null
            clearEarlyConsentResult()
            val abandoned = activeAcquisition
            activeAcquisition = null
            abandoned?.cancel()
            loadingSession = false
            finish()
            startActivity(intent)
            return
        }
        val intentGeneration = ++newIntentGeneration
        pendingNewIntentGeneration = intentGeneration
        controller.evaluateNewIntentAsync(currentSessionId, intent) { decision ->
            if (disposed || isFinishing || isDestroyed || intentGeneration != newIntentGeneration) return@evaluateNewIntentAsync
            if (pendingNewIntentGeneration == intentGeneration) pendingNewIntentGeneration = null
            when (decision) {
                is SessionController.ConsentIntentDecision.KeepCurrent -> {
                    // Current session is still waiting for consent: keep it and do not invalidate in-flight restoration.
                    if (record == null && pendingRestoredSessionId == null && activeAcquisition == null) {
                        finish()
                    }
                }
                is SessionController.ConsentIntentDecision.Replace -> {
                    acquisitionGeneration++
                    clearEarlyConsentResult()
                    val abandoned = activeAcquisition
                    activeAcquisition = null
                    abandoned?.cancel()
                    val pendingRecord = record
                    record = null
                    val pendingRestoredId = pendingRestoredSessionId
                    pendingRestoredSessionId = null
                    if (pendingRecord != null && pendingRecord.consentShownAtUtcMs != null) {
                        releaseOrphanedTake(pendingRecord)
                    } else if (pendingRestoredId != null) {
                        controller.cancelPendingConsentAsync(pendingRestoredId)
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
        // An answer can arrive after recreation before isPendingConsentAsync finishes restoring
        // `record` and `openedPromptForSessionId`. Retain it in memory only for the matching
        // outstanding prompt so it is consumed exactly once after pending state is verified.
        if (openedPromptForSessionId == null &&
            pendingRestoredSessionId != null &&
            restoredPromptSessionId == pendingRestoredSessionId
        ) {
            if (earlyConsentResult == null) {
                earlyConsentResult = EarlyConsentResult(
                    sessionId = restoredPromptSessionId!!,
                    resultCode = resultCode,
                    data = data,
                )
            }
            return
        }
        // Ignore answers when this screen no longer tracks a prompt (e.g. after stepping aside for a
        // new intent, or after cancel), never cancelling a different/newer request.
        if (openedPromptForSessionId == null || openedPromptForSessionId != record?.sessionId) {
            if (record == null && pendingNewIntentGeneration == null) finish()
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
        newIntentGeneration++
        pendingNewIntentGeneration = null
        clearEarlyConsentResult()
        val abandoned = activeAcquisition
        activeAcquisition = null
        abandoned?.cancel()
        val toRelease = record
        record = null
        val toReleasePendingId = pendingRestoredSessionId
        pendingRestoredSessionId = null
        if (toRelease != null) {
            controller.requestStopAsync(toRelease.sessionId, StopReason.USER)
        } else if (toReleasePendingId != null) {
            controller.cancelPendingConsentAsync(toReleasePendingId)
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

    override fun isDuplicateOfCurrentIntent(newIntent: Intent): Boolean {
        val currentId = currentRequestId()
        val incomingId = newIntent.getStringExtra(SessionContract.KEY_REQUEST_ID)?.takeIf { it.isNotBlank() }
        return currentId != null && currentId == incomingId
    }

    override fun onSessionUnavailable() {
        // Nothing is left to ask consent for: the request is unknown, was already used, or expired.
        Toast.makeText(this, R.string.session_request_unavailable, Toast.LENGTH_LONG).show()
    }

    override fun takeSessionAsync(intent: Intent?, onResolved: (SessionRecord?) -> Unit): Boolean {
        val requestId = intent?.getStringExtra(SessionContract.KEY_REQUEST_ID)?.takeIf { it.isNotBlank() }
        if (requestId == null) {
            onResolved(null)
            return true
        }
        controller.takeForConsentAsync(requestId = requestId, sessionId = null) { taken ->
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
