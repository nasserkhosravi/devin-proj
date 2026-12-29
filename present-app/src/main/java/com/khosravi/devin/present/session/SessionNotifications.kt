package com.khosravi.devin.present.session

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.khosravi.devin.present.R
import com.khosravi.devin.present.session.SessionContract.ACTION_STOP
import com.khosravi.devin.present.session.SessionContract.EXTRA_SESSION_ID

/**
 * Devin's session notifications:
 *
 * - the **Record session** notification, the entry point for a tester who starts from Devin
 *   instead of shaking the client app. A quiet reminder;
 * - the **recording** notification, which the foreground service shows while it records. It
 *   carries a timer that Android updates by itself, and the Stop action, so the tester can
 *   stop without opening Devin. It is the most important one, so Android shows it on its own,
 *   at the top of the notification shade, and never folded into a group. On Android 16, a
 *   notification of low importance is folded into the app's silent group, where its actions
 *   cannot be reached without opening the group first;
 * - the **View report** notification, once the report of a session is ready.
 */
open class SessionNotifications(private val context: Context) {

    private val notificationManager = NotificationManagerCompat.from(context)

    /** The notification the recording service shows first, before it asks Android for the screen. */
    fun buildRecording(record: SessionRecord): android.app.Notification {
        ensureChannel(RECORDING_CHANNEL_ID, R.string.session_recording_channel, NotificationManager.IMPORTANCE_HIGH)
        val label = appLabel(record.clientPackage)
        val stop = PendingIntent.getBroadcast(
            context,
            REQUEST_STOP,
            Intent(context, SessionActionReceiver::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_SESSION_ID, record.sessionId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val open = PendingIntent.getActivity(
            context,
            REQUEST_OPEN_SESSIONS,
            Intent(context, SessionActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        // The chronometer counts from the moment the screen capture starts.
        val startedAt = record.recordingStartedAtUtcMs ?: System.currentTimeMillis()
        return NotificationCompat.Builder(context, RECORDING_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(context.getString(R.string.session_recording_title, label))
            .setContentText(context.getString(R.string.session_recording_text))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setWhen(startedAt)
            .setUsesChronometer(true)
            .setShowWhen(true)
            .addAction(0, context.getString(R.string.session_action_stop), stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    /** "Record session" for the app picked in Devin: tapping it opens Devin's own start screen. */
    fun showStart(clientPackage: String) {
        ensureChannel(START_CHANNEL_ID, R.string.session_start_channel, NotificationManager.IMPORTANCE_LOW)
        // The intent carries nothing: the start screen records the app the tester picked in Devin.
        val intent = Intent(context, SessionStartActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val open = PendingIntent.getActivity(
            context,
            REQUEST_OPEN_CONSENT,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, START_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(context.getString(R.string.session_start_title))
            .setContentText(context.getString(R.string.session_start_text, appLabel(clientPackage)))
            .setContentIntent(open)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .build()
        // Shown only when Android lets Devin notify: the screen in Devin says so when it can't.
        if (areNotificationsEnabled()) {
            try {
                notificationManager.notify(START_NOTIFICATION_ID, notification)
            } catch (exception: SecurityException) {
                // The permission was revoked in between; the notification is simply not shown.
            }
        }
    }

    fun cancelStart() = notificationManager.cancel(START_NOTIFICATION_ID)

    fun cancelRecording() = notificationManager.cancel(RECORDING_NOTIFICATION_ID)

    fun cancelReport() = notificationManager.cancel(REPORT_NOTIFICATION_ID)

    /** "View report": the report of [record] is ready. Tapping it opens the session in Devin. */
    open fun showReport(record: SessionRecord, summary: SessionReportSummary) {
        ensureChannel(REPORT_CHANNEL_ID, R.string.session_report_channel, NotificationManager.IMPORTANCE_DEFAULT)
        val open = PendingIntent.getActivity(
            context,
            REQUEST_OPEN_REPORT,
            Intent(context, SessionActivity::class.java)
                .putExtra(EXTRA_SESSION_ID, record.sessionId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, REPORT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification_logo)
            .setContentTitle(context.getString(R.string.session_report_title, appLabel(record.clientPackage)))
            .setContentText(context.getString(R.string.session_report_text, summary.eventsInWindow, summary.requestsIncluded))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        try {
            notificationManager.notify(REPORT_NOTIFICATION_ID, notification)
        } catch (exception: SecurityException) {
            // The permission was revoked in between; Devin's session screen holds the report too.
        }
    }

    /** Whether the recording notification can be shown at all, on this device and for Devin. */
    open fun areNotificationsEnabled(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return notificationManager.areNotificationsEnabled()
    }

    private fun ensureChannel(channelId: String, nameRes: Int, importance: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channelId, context.getString(nameRes), importance)
        )
    }

    private fun appLabel(packageName: String): String = try {
        val info = context.packageManager.getApplicationInfo(packageName, 0)
        context.packageManager.getApplicationLabel(info).toString()
    } catch (exception: PackageManager.NameNotFoundException) {
        packageName
    }

    companion object {
        private const val START_CHANNEL_ID = "qa_session_start"
        private const val RECORDING_CHANNEL_ID = "qa_session_recording"
        private const val REPORT_CHANNEL_ID = "qa_session_report"
        private const val START_NOTIFICATION_ID = 7301
        private const val RECORDING_NOTIFICATION_ID = 7302
        private const val REPORT_NOTIFICATION_ID = 7303
        private const val REQUEST_STOP = 7401
        private const val REQUEST_OPEN_SESSIONS = 7402
        private const val REQUEST_OPEN_CONSENT = 7403
        private const val REQUEST_OPEN_REPORT = 7404
    }
}
