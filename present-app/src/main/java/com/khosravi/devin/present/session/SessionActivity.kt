package com.khosravi.devin.present.session

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationManagerCompat
import com.khosravi.devin.present.R
import com.khosravi.devin.present.arch.BaseActivity
import com.khosravi.devin.present.data.ClientContentProvider
import com.khosravi.devin.present.session.SessionContract.EXTRA_SESSION_ID
import com.khosravi.devin.present.tmpFileForCache
import com.khosravi.devin.present.toUriByFileProvider
import com.khosravi.devin.present.uikit.layout.DevinScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * Devin's session screen: where a tester starts a recording without shaking, follows the active
 * session, stops it, reviews or shares the report of a finished session, plays or deletes past
 * recordings, and decides which apps may start sessions.
 */
class SessionActivity : BaseActivity(), SessionController.Listener {

    private val controller by lazy { SessionController.get(application as android.app.Application) }

    private var sessions by mutableStateOf<List<SessionRecord>>(emptyList())
    private var summaries by mutableStateOf<Map<String, SessionReportSummary>>(emptyMap())
    private var clients by mutableStateOf<List<String>>(emptyList())
    private var labels by mutableStateOf<Map<String, String>>(emptyMap())
    private var digests by mutableStateOf<Map<String, String>>(emptyMap())
    private var approvedPackages by mutableStateOf<Set<String>>(emptySet())
    private var testClientId by mutableStateOf<String?>(null)
    private var startNotificationEnabled by mutableStateOf(false)
    private var notificationsEnabled by mutableStateOf(true)
    private var pickerOpen by mutableStateOf(false)
    private var detail by mutableStateOf<SessionRecord?>(null)

    /** The session to open once the list is loaded, when the screen was opened for one session. */
    private var pendingDetailId: String? = null

    /** The session whose ZIP is written to the place the tester picked. */
    private var saveTarget: SessionRecord? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { refresh() }

    private val saveCopyLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { target -> saveTarget?.let { record -> if (target != null) writePackageTo(record, target) } }

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        pendingDetailId = intent.getStringExtra(EXTRA_SESSION_ID)
        testClientId = appPref.sessionTestClientId
        startNotificationEnabled = appPref.sessionStartNotificationEnabled
        controller.addListener(this)
        setContent {
            DevinScreen {
                SessionScreen(
                    sessions = sessions,
                    summaries = summaries,
                    labels = labels,
                    testClientId = testClientId,
                    startNotificationEnabled = startNotificationEnabled,
                    notificationsEnabled = notificationsEnabled,
                    pickerOpen = pickerOpen,
                    detail = detail,
                    clients = clients,
                    digests = digests,
                    approvedPackages = approvedPackages,
                    timeText = ::timeText,
                    durationText = ::durationText,
                    sizeText = ::sizeText,
                    onBack = ::finish,
                    onTestClientClick = { pickerOpen = true },
                    onTestClientPicked = ::pickTestClient,
                    onPickerDismiss = { pickerOpen = false },
                    onStartNotificationChange = ::setStartNotification,
                    onEnableNotifications = ::requestNotifications,
                    onStartRecording = ::startRecording,
                    onStopClick = { controller.requestStop(it.sessionId, StopReason.USER) },
                    onRowClick = { detail = it },
                    onDetailDismiss = { detail = null },
                    onPlayClick = ::play,
                    onDeleteClick = ::delete,
                    onShareClick = ::share,
                    onSaveClick = ::saveCopy,
                    onApprovedChange = ::setApproved,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Opened for one session, for example from the "View report" notification.
        pendingDetailId = intent.getStringExtra(EXTRA_SESSION_ID)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        controller.removeListener(this)
        super.onDestroy()
    }

    override fun onSessionsChanged() {
        refresh()
    }

    private fun refresh() {
        notificationsEnabled = areNotificationsEnabled()
        launch(Dispatchers.IO) {
            val clientPackages = ClientContentProvider.getClientList(this@SessionActivity).map { it.packageId }
            val newLabels = clientPackages.associateWith(::clientLabel)
            val newDigests = clientPackages.associateWith { controller.certificateDigestOf(it).orEmpty() }
            val newApproved = clientPackages.filterTo(HashSet()) { controller.isCallerApproved(it) }
            val newSessions = controller.sessions()
            val newSummaries = HashMap<String, SessionReportSummary>()
            newSessions.filter { it.state == SessionState.READY || it.state == SessionState.INCOMPLETE }.forEach { record ->
                // A session that ended without a report, for example while an older Devin was installed, gets it now.
                if (controller.reportSummary(record.sessionId) == null) runCatching { controller.buildReport(record.sessionId) }
                controller.reportSummary(record.sessionId)?.let { newSummaries[record.sessionId] = it }
            }
            withContext(Dispatchers.Main) {
                clients = clientPackages
                labels = newLabels
                digests = newDigests
                approvedPackages = newApproved
                sessions = newSessions
                summaries = newSummaries
                pendingDetailId?.let { id -> newSessions.firstOrNull { it.sessionId == id } }?.let { record ->
                    pendingDetailId = null
                    detail = record
                }
            }
        }
    }

    private fun pickTestClient(packageName: String) {
        pickerOpen = false
        appPref.sessionTestClientId = packageName
        testClientId = packageName
        controller.updateStartNotification()
    }

    private fun setStartNotification(enabled: Boolean) {
        appPref.sessionStartNotificationEnabled = enabled
        startNotificationEnabled = enabled
        controller.updateStartNotification()
    }

    private fun startRecording() {
        val clientId = testClientId
        if (clientId == null) {
            Toast.makeText(this, R.string.session_pick_test_app_first, Toast.LENGTH_LONG).show()
            return
        }
        val record = controller.startFromDevin(clientId)
        if (record == null) {
            Toast.makeText(this, R.string.session_already_active, Toast.LENGTH_LONG).show()
            return
        }
        startActivity(Intent(this, SessionRequestActivity::class.java).putExtra(EXTRA_SESSION_ID, record.sessionId))
    }

    private fun play(record: SessionRecord) {
        val source = controller.videoFile(record.sessionId)
        if (!source.exists()) {
            Toast.makeText(this, R.string.session_video_missing, Toast.LENGTH_LONG).show()
            return
        }
        launch(Dispatchers.IO) {
            // The private file is shared read-only through Devin's FileProvider, from a temporary copy.
            val shared = tmpFileForCache("session_${record.sessionId}.mp4")
            source.copyTo(shared, overwrite = true)
            val uri = toUriByFileProvider(shared)
            withContext(Dispatchers.Main) {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                } catch (exception: ActivityNotFoundException) {
                    Toast.makeText(this@SessionActivity, R.string.session_no_video_player, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun delete(record: SessionRecord) {
        // The controller also removes the copies that were handed to other apps.
        detail = null
        if (!controller.delete(record.sessionId)) {
            Toast.makeText(this, R.string.session_delete_active, Toast.LENGTH_LONG).show()
        }
    }

    /** Hands one ZIP, with temporary read access, to the app the tester picks. */
    private fun share(record: SessionRecord) {
        launch(Dispatchers.IO) {
            val zip = controller.sharePackage(record)
            withContext(Dispatchers.Main) {
                val send = Intent(Intent.ACTION_SEND)
                    .setType("application/zip")
                    .putExtra(Intent.EXTRA_STREAM, toUriByFileProvider(zip))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try {
                    startActivity(Intent.createChooser(send, getString(R.string.session_report_share_title)))
                } catch (exception: ActivityNotFoundException) {
                    Toast.makeText(this@SessionActivity, R.string.session_report_no_share_target, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Lets the tester copy the ZIP to a place of their choice, for example to inspect it on a computer. */
    private fun saveCopy(record: SessionRecord) {
        saveTarget = record
        saveCopyLauncher.launch("devin-session-${record.sessionId.take(8)}.zip")
    }

    private fun writePackageTo(record: SessionRecord, target: Uri) {
        saveTarget = null
        launch(Dispatchers.IO) {
            val written = try {
                contentResolver.openOutputStream(target, "wt")?.use { output ->
                    controller.sharePackage(record).inputStream().use { it.copyTo(output) }
                } != null
            } catch (exception: Exception) {
                false
            }
            if (!written) withContext(Dispatchers.Main) {
                Toast.makeText(this@SessionActivity, R.string.session_report_save_failed, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun setApproved(packageName: String, approved: Boolean) {
        if (digests[packageName].isNullOrEmpty()) {
            Toast.makeText(this, R.string.session_app_not_installed, Toast.LENGTH_LONG).show()
            return
        }
        controller.setCallerApproved(packageName, approved)
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", packageName, null))
        }
        try {
            startActivity(intent)
        } catch (exception: ActivityNotFoundException) {
            Toast.makeText(this, R.string.session_notification_unavailable_body, Toast.LENGTH_LONG).show()
        }
    }

    private fun areNotificationsEnabled(): Boolean {
        val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        return granted && NotificationManagerCompat.from(this).areNotificationsEnabled()
    }

    private fun clientLabel(packageName: String): String = try {
        val info = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(info).toString()
    } catch (exception: android.content.pm.PackageManager.NameNotFoundException) {
        packageName
    }

    private fun timeText(utcMs: Long): String =
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(utcMs))

    private fun durationText(record: SessionRecord): String {
        val millis = record.videoDurationMs ?: return getString(R.string.session_duration_none)
        val totalSeconds = millis / 1_000
        return getString(R.string.session_duration_format, totalSeconds / 60, totalSeconds % 60)
    }

    private fun sizeText(record: SessionRecord): String = android.text.format.Formatter.formatShortFileSize(this, record.videoSizeBytes)
}
