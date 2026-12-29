package com.khosravi.devin.present.session

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.khosravi.devin.present.R
import com.khosravi.devin.present.uikit.theme.spacing

private val MIN_ROW_HEIGHT = 48.dp

/**
 * Stateless session screen. [sessions] is newest first. The active session, when there is one,
 * takes the place of the Start button, since only one session can be active.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionScreen(
    sessions: List<SessionRecord>,
    summaries: Map<String, SessionReportSummary>,
    /** The sessions whose report, HAR and video are all on disk, so that they can be shared. */
    shareable: Set<String>,
    labels: Map<String, String>,
    testClientId: String?,
    startNotificationEnabled: Boolean,
    notificationsEnabled: Boolean,
    pickerOpen: Boolean,
    detail: SessionRecord?,
    clients: List<String>,
    timeText: (Long) -> String,
    durationText: (SessionRecord) -> String,
    sizeText: (SessionRecord) -> String,
    onBack: () -> Unit,
    onTestClientClick: () -> Unit,
    onTestClientPicked: (String) -> Unit,
    onPickerDismiss: () -> Unit,
    onStartNotificationChange: (Boolean) -> Unit,
    onEnableNotifications: () -> Unit,
    onStartRecording: () -> Unit,
    onStopClick: (SessionRecord) -> Unit,
    onRowClick: (SessionRecord) -> Unit,
    onDetailDismiss: () -> Unit,
    onPlayClick: (SessionRecord) -> Unit,
    onDeleteClick: (SessionRecord) -> Unit,
    onShareClick: (SessionRecord) -> Unit,
    onSaveClick: (SessionRecord) -> Unit,
    onBuildReportClick: (SessionRecord) -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.session_screen_title)) },
                navigationIcon = {
                    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.Default.ArrowBack,
                            contentDescription = stringResource(R.string.navigate_up),
                            // Icons.AutoMirrored isn't available in this Compose version, so mirror manually.
                            modifier = Modifier.graphicsLayer { if (isRtl) scaleX = -1f }
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            val active = sessions.firstOrNull { it.state.isActive }

            SectionHeader(stringResource(R.string.session_section_start))
            ValueRow(
                title = stringResource(R.string.session_test_app),
                value = testClientId?.let { labels[it] ?: it } ?: stringResource(R.string.session_test_app_none),
                onClick = onTestClientClick,
            )
            SwitchRow(
                title = stringResource(R.string.session_start_notification),
                checked = startNotificationEnabled,
                onCheckedChange = onStartNotificationChange,
            )
            Summary(stringResource(R.string.session_start_notification_summary))

            if (startNotificationEnabled && !notificationsEnabled) {
                // Devin's notifications are off, so neither entry point would be visible to the tester.
                WarningBanner(onEnableClick = onEnableNotifications)
            }

            Spacer(Modifier.height(MaterialTheme.spacing.medium))
            if (active != null) {
                ActiveSessionCard(
                    record = active,
                    appLabel = labels[active.clientPackage] ?: active.clientPackage,
                    timeText = timeText,
                    onStopClick = onStopClick,
                )
            } else {
                Button(onClick = onStartRecording, modifier = Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.spacing.medium)) {
                    Text(stringResource(R.string.session_action_start))
                }
            }

            Divider()
            SectionHeader(stringResource(R.string.session_section_recordings))
            if (sessions.isEmpty()) {
                Summary(stringResource(R.string.session_no_recordings))
            }
            sessions.forEach { record ->
                SessionRow(
                    record = record,
                    appLabel = labels[record.clientPackage] ?: record.clientPackage,
                    timeText = timeText,
                    durationText = durationText,
                    sizeText = sizeText,
                    onClick = { onRowClick(record) },
                    modifier = Modifier.padding(horizontal = MaterialTheme.spacing.medium, vertical = MaterialTheme.spacing.small),
                )
            }
        }
    }

    if (pickerOpen) {
        ClientPickerDialog(
            clients = clients,
            labels = labels,
            selected = testClientId,
            onPicked = onTestClientPicked,
            onDismiss = onPickerDismiss,
        )
    }
    if (detail != null) {
        SessionDetailDialog(
            record = detail,
            report = summaries[detail.sessionId],
            canShare = detail.sessionId in shareable,
            appLabel = labels[detail.clientPackage] ?: detail.clientPackage,
            timeText = timeText,
            durationText = durationText,
            sizeText = sizeText,
            onPlayClick = { onPlayClick(detail) },
            onDeleteClick = { onDeleteClick(detail) },
            onShareClick = { onShareClick(detail) },
            onSaveClick = { onSaveClick(detail) },
            onBuildReportClick = { onBuildReportClick(detail) },
            onDismiss = onDetailDismiss,
        )
    }
}

/** The alternative stop control: in Devin, for a device that shows no notification. */
@Composable
private fun ActiveSessionCard(
    record: SessionRecord,
    appLabel: String,
    timeText: (Long) -> String,
    onStopClick: (SessionRecord) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MaterialTheme.spacing.medium)
    ) {
        Column(modifier = Modifier.padding(MaterialTheme.spacing.medium)) {
            Text(
                text = stringResource(R.string.session_active_title, appLabel),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.session_state_format, record.state.text(), record.recordingStartedAtUtcMs?.let(timeText) ?: timeText(record.requestedAtUtcMs)),
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(MaterialTheme.spacing.small))
            when (record.state) {
                SessionState.RECORDING -> {
                    // The screen is the alternative to the notification's Stop action.
                    Button(onClick = { onStopClick(record) }) { Text(stringResource(R.string.session_action_stop)) }
                }
                SessionState.PENDING_CONSENT -> {
                    TextButton(onClick = { onStopClick(record) }) { Text(stringResource(R.string.session_action_cancel)) }
                }
                SessionState.FINALIZING -> Text(stringResource(R.string.session_state_finalizing), style = MaterialTheme.typography.bodySmall)
                else -> Unit
            }
        }
    }
}

@Composable
private fun WarningBanner(onEnableClick: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MaterialTheme.spacing.medium, vertical = MaterialTheme.spacing.small)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = MaterialTheme.spacing.medium, end = MaterialTheme.spacing.small, top = MaterialTheme.spacing.small, bottom = MaterialTheme.spacing.small)
        ) {
            Icon(Icons.Default.Warning, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(MaterialTheme.spacing.medium))
            Column(modifier = Modifier.weight(1f)) {
                Text(text = stringResource(R.string.session_notification_unavailable_title), style = MaterialTheme.typography.titleSmall)
                Text(text = stringResource(R.string.session_notification_unavailable_body), style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = onEnableClick) {
                Text(stringResource(R.string.session_notification_enable), color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
}

@Composable
private fun Divider() {
    androidx.compose.material3.Divider(modifier = Modifier.padding(vertical = MaterialTheme.spacing.small))
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = MaterialTheme.spacing.medium, top = MaterialTheme.spacing.medium, end = MaterialTheme.spacing.medium, bottom = MaterialTheme.spacing.small)
    )
}

@Composable
private fun Summary(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = MaterialTheme.spacing.medium, end = MaterialTheme.spacing.medium, bottom = MaterialTheme.spacing.small)
    )
}

@Composable
private fun ValueRow(title: String, value: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(MaterialTheme.spacing.medium)
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyLarge)
        Text(text = value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SwitchRow(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit, summary: String? = null) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .padding(horizontal = MaterialTheme.spacing.medium, vertical = MaterialTheme.spacing.small)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            summary?.let { Text(text = it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        // The row handles toggling, so the switch itself isn't separately clickable.
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun SessionRow(
    record: SessionRecord,
    appLabel: String,
    timeText: (Long) -> String,
    durationText: (SessionRecord) -> String,
    sizeText: (SessionRecord) -> String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ElevatedCard(onClick = onClick, modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(MaterialTheme.spacing.medium)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = stringResource(R.string.session_row_title, appLabel, record.state.text()),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                if (record.state == SessionState.INCOMPLETE) {
                    Icon(Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
                }
            }
            Text(text = timeText(record.requestedAtUtcMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (record.hasVideo) {
                Text(
                    text = stringResource(R.string.session_row_video, durationText(record), sizeText(record)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            record.stopReason?.let { reason ->
                Text(text = reason.text(), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun ClientPickerDialog(
    clients: List<String>,
    labels: Map<String, String>,
    selected: String?,
    onPicked: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.session_test_app)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                if (clients.isEmpty()) Text(stringResource(R.string.no_client_found))
                clients.forEach { packageName ->
                    val isSelected = packageName == selected
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = MIN_ROW_HEIGHT)
                            .selectable(selected = isSelected, role = Role.RadioButton) { onPicked(packageName) }
                    ) {
                        RadioButton(selected = isSelected, onClick = null)
                        Column(modifier = Modifier.padding(start = MaterialTheme.spacing.medium)) {
                            Text(text = labels[packageName] ?: packageName, style = MaterialTheme.typography.bodyLarge)
                            Text(text = packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        // Picking a row applies and closes, like the retention pickers.
        confirmButton = {},
    )
}

@Composable
private fun SessionDetailDialog(
    record: SessionRecord,
    report: SessionReportSummary?,
    canShare: Boolean,
    appLabel: String,
    timeText: (Long) -> String,
    durationText: (SessionRecord) -> String,
    sizeText: (SessionRecord) -> String,
    onPlayClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onShareClick: () -> Unit,
    onSaveClick: () -> Unit,
    onBuildReportClick: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.session_detail_title, appLabel)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                DetailLine(stringResource(R.string.session_detail_requested), timeText(record.requestedAtUtcMs))
                record.recordingStartedAtUtcMs?.let { DetailLine(stringResource(R.string.session_detail_recording_started), timeText(it)) }
                record.firstFrameUtcMs?.let { DetailLine(stringResource(R.string.session_detail_first_frame), timeText(it)) }
                record.captureStoppedAtUtcMs?.let { DetailLine(stringResource(R.string.session_detail_capture_stopped), timeText(it)) }
                record.lastFrameUtcMs?.let { DetailLine(stringResource(R.string.session_detail_last_frame), timeText(it)) }
                record.stopRequestedAtUtcMs?.let { DetailLine(stringResource(R.string.session_detail_stop_requested), timeText(it)) }
                DetailLine(stringResource(R.string.session_detail_frames), record.frameCount.toString())
                DetailLine(stringResource(R.string.session_detail_video_length), durationText(record))
                DetailLine(stringResource(R.string.session_detail_size), sizeText(record))
                DetailLine(stringResource(R.string.session_detail_state), record.state.text())
                record.stopReason?.let { DetailLine(stringResource(R.string.session_detail_reason), it.text()) }
                record.detail?.let { DetailLine(stringResource(R.string.session_detail_detail), it) }

                // A cancelled session has no report: nothing of it was recorded.
                if (report != null) {
                    ReportSection(record, report, timeText)
                    // A report without its HAR or its video on disk cannot be shared.
                    if (!canShare) Summary(stringResource(R.string.session_report_missing_files))
                } else if (record.state == SessionState.FINALIZING || record.state == SessionState.RECORDING) {
                    // The report is built once the capture stopped and the last lines arrived. Opening this
                    // screen does not make it build sooner.
                    Summary(stringResource(R.string.session_report_building))
                } else if (record.state == SessionState.READY || record.state == SessionState.INCOMPLETE) {
                    // An ended session without a report: its build failed, or Devin was stopped before it.
                    Summary(stringResource(R.string.session_report_failed))
                    record.reportFailure?.let { Text(text = it, style = MaterialTheme.typography.bodySmall) }
                    TextButton(onClick = onBuildReportClick) { Text(stringResource(R.string.session_action_build_report)) }
                }
            }
        },
        confirmButton = {
            Row {
                // Only an ended session whose report, HAR and video are all on disk can be shared:
                // an active one is still being written, and one without its files has nothing to share.
                if (report != null && canShare) {
                    TextButton(onClick = onShareClick) { Text(stringResource(R.string.session_action_share)) }
                    TextButton(onClick = onSaveClick) { Text(stringResource(R.string.session_action_save)) }
                }
                if (record.hasVideo) {
                    TextButton(onClick = onPlayClick) { Text(stringResource(R.string.session_action_play)) }
                }
            }
        },
        dismissButton = {
            Row {
                // An active session keeps its files until it is over.
                if (!record.state.isActive) {
                    TextButton(onClick = onDeleteClick) { Text(stringResource(R.string.session_action_delete)) }
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.session_action_close)) }
            }
        }
    )
}

/** What the report holds, so the tester can check it before it leaves Devin. */
@Composable
private fun ReportSection(record: SessionRecord, report: SessionReportSummary, timeText: (Long) -> String) {
    Column(modifier = Modifier.padding(top = MaterialTheme.spacing.small)) {
        Text(
            text = stringResource(R.string.session_report_section),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
        )
        if (record.state == SessionState.INCOMPLETE) {
            Text(
                text = stringResource(R.string.session_report_incomplete_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (report.windowStartUtcMs > 0 && report.windowEndUtcMs > 0) {
            DetailLine(stringResource(R.string.session_report_window), stringResource(R.string.session_report_window_format, timeText(report.windowStartUtcMs), timeText(report.windowEndUtcMs)))
        }
        if (report.stopIsEstimated) Summary(stringResource(R.string.session_report_stop_estimated))
        DetailLine(stringResource(R.string.session_report_event_lines), report.eventsInWindow.toString())
        report.events.take(REVIEW_LINE_LIMIT).forEach { event ->
            Text(
                text = "${offsetText(event.offsetMs)}  ${event.tag}  ${event.value.take(REVIEW_VALUE_LENGTH)}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (report.events.size > REVIEW_LINE_LIMIT) Summary(stringResource(R.string.session_report_more_lines, report.events.size - REVIEW_LINE_LIMIT))

        DetailLine(stringResource(R.string.session_report_request_lines), report.requestsIncluded.toString())
        if (report.requestsWithoutResponse > 0) Summary(stringResource(R.string.session_report_pending_requests, report.requestsWithoutResponse))
        if (report.requestsCrossingAnEdge > 0) Summary(stringResource(R.string.session_report_crossing_requests, report.requestsCrossingAnEdge))
        if (report.unattributedRequests > 0) Summary(stringResource(R.string.session_report_prior_run_requests, report.unattributedRequests))
        report.requests.take(REVIEW_LINE_LIMIT).forEach { request ->
            Text(
                text = "${offsetText(request.offsetStartMs)}  ${request.method}  ${request.url}  ${requestOutcomeText(request.outcome)}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (report.requests.size > REVIEW_LINE_LIMIT) Summary(stringResource(R.string.session_report_more_lines, report.requests.size - REVIEW_LINE_LIMIT))

        if (report.rowsOfOtherApps > 0) Summary(stringResource(R.string.session_report_other_apps, report.rowsOfOtherApps))
        if (report.gapExplanations.isNotEmpty()) {
            Spacer(Modifier.height(MaterialTheme.spacing.small))
            Text(text = stringResource(R.string.session_report_gaps), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            report.gapExplanations.forEach { Summary(it) }
        }
        Spacer(Modifier.height(MaterialTheme.spacing.small))
        Summary(stringResource(R.string.session_report_raw_warning))
    }
}

/** An offset from the first frame, in seconds, with its sign: for example `+12.3 s`. */
private fun offsetText(offsetMs: Long): String {
    val sign = if (offsetMs < 0) "-" else "+"
    return "$sign${"%.1f".format(kotlin.math.abs(offsetMs) / 1_000.0)} s"
}

/** The outcome of a request in words: a finished one shows its status code, the others their state. */
@Composable
private fun requestOutcomeText(outcome: String): String = when (outcome) {
    "pending" -> stringResource(R.string.session_report_pending)
    "network_error" -> stringResource(R.string.session_report_network_error)
    else -> outcome
}

private const val REVIEW_LINE_LIMIT = 40
private const val REVIEW_VALUE_LENGTH = 120

@Composable
private fun DetailLine(name: String, value: String) {
    Row(modifier = Modifier.padding(vertical = 2.dp)) {
        Text(text = name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(140.dp))
        Text(text = value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SessionState.text(): String = stringResource(
    when (this) {
        SessionState.PENDING_CONSENT -> R.string.session_state_pending_consent
        SessionState.RECORDING -> R.string.session_state_recording
        SessionState.FINALIZING -> R.string.session_state_finalizing
        SessionState.READY -> R.string.session_state_ready
        SessionState.INCOMPLETE -> R.string.session_state_incomplete
        SessionState.CANCELLED -> R.string.session_state_cancelled
    }
)

@Composable
private fun StopReason.text(): String = stringResource(
    when (this) {
        StopReason.USER -> R.string.session_reason_user
        StopReason.HOST_CANCELLED -> R.string.session_reason_host_cancelled
        StopReason.CONSENT_DENIED -> R.string.session_reason_consent_denied
        StopReason.EXPIRED -> R.string.session_reason_expired
        StopReason.SYSTEM_REVOKED -> R.string.session_reason_system_revoked
        StopReason.SCREEN_OFF -> R.string.session_reason_screen_off
        StopReason.MAX_DURATION -> R.string.session_reason_max_duration
        StopReason.PROCESS_DEATH -> R.string.session_reason_process_death
        StopReason.ERROR -> R.string.session_reason_error
    }
)
