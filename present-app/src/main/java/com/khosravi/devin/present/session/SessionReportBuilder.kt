package com.khosravi.devin.present.session

import android.content.Context
import android.database.Cursor
import android.util.Log
import androidx.core.database.getStringOrNull
import com.khosravi.devin.present.BuildConfig
import com.khosravi.devin.present.data.ClientContentProvider
import com.khosravi.devin.present.tmpFileForCache
import com.khosravi.devin.read.DevinLogFlagsApi
import com.khosravi.devin.read.DevinUriHelper
import com.khosravi.devin.write.okhttp.read.DevinHttpFlagsApi
import com.khosravi.devin.write.room.LogTable
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** One row of a client, as Devin's log store holds it. [date] is the time the app itself wrote the row. */
internal class ReportRow(
    val id: Long,
    val tag: String?,
    val value: String?,
    val date: Long,
    val meta: JSONObject?,
    val typeId: String?,
)

/** Rows read from the log store, or the reason they could not be read. An error is never the same as no rows. */
internal class RowRead(val rows: List<ReportRow>, val error: String?) {
    companion object {
        val EMPTY = RowRead(emptyList(), null)

        fun failed(error: String) = RowRead(emptyList(), error)
    }
}

/**
 * Where the report reads the rows of one client. Devin reads its log store; a test supplies rows
 * directly, so that the rules of the report can be checked without a device.
 */
internal interface SessionLogSource {
    /** Lines of the client, other than network rows, that it wrote in `[fromUtcMs, toUtcMs)`. */
    fun readEvents(clientPackage: String, fromUtcMs: Long, toUtcMs: Long): RowRead

    /**
     * Network rows of the client that it last wrote at or after [writtenSinceUtcMs], and the rows
     * named in [alsoRowIds] whatever their time. With [pendingOnly], only rows without an answer.
     */
    fun readAttempts(clientPackage: String, writtenSinceUtcMs: Long, alsoRowIds: List<Long>, pendingOnly: Boolean): RowRead

    /**
     * The time the app wrote its latest "SessionStart" line, which is when its current process
     * started, or `null` when it wrote none or the store cannot be read.
     */
    fun readAppRunStartedAtUtcMs(clientPackage: String): Long?

    /** How many rows other clients wrote in `[fromUtcMs, toUtcMs)`, or `null` when they could not be counted. */
    fun countRowsOfOtherClients(clientPackage: String, fromUtcMs: Long, toUtcMs: Long): Int?
}

/** The log store of Devin, read through its provider. */
internal class StoreLogSource(private val context: Context) : SessionLogSource {

    override fun readEvents(clientPackage: String, fromUtcMs: Long, toUtcMs: Long): RowRead = query(
        clientPackage,
        "(${LogTable.COLUMN_TYPE_ID} IS NULL OR ${LogTable.COLUMN_TYPE_ID} <> ?)" +
            " AND ${LogTable.COLUMN_DATE} >= ? AND ${LogTable.COLUMN_DATE} < ?",
        arrayOf(DevinHttpFlagsApi.TYPE_ID, fromUtcMs.toString(), toUtcMs.toString()),
        sortOrder = ORDER_BY_DATE,
    )

    override fun readAttempts(clientPackage: String, writtenSinceUtcMs: Long, alsoRowIds: List<Long>, pendingOnly: Boolean): RowRead {
        val selection = StringBuilder("${LogTable.COLUMN_TYPE_ID} = ? AND (${LogTable.COLUMN_DATE} >= ?")
        val args = arrayListOf(DevinHttpFlagsApi.TYPE_ID, writtenSinceUtcMs.toString())
        if (alsoRowIds.isNotEmpty()) {
            // Row ids are Devin's own numbers, never text from a client.
            selection.append(" OR ${LogTable.COLUMN_ID} IN (${alsoRowIds.joinToString(",")})")
        }
        selection.append(")")
        if (pendingOnly) {
            // The writer keeps the state of a request in its row as "status_type"; 3 is a request without an answer.
            selection.append(" AND ${LogTable.COLUMN_META} LIKE ?")
            args += "%\"${DevinHttpFlagsApi.KEY_STATUS_TYPE}\":${DevinLogFlagsApi.IN_PROGRESS}%"
        }
        return query(clientPackage, selection.toString(), args.toTypedArray(), sortOrder = ORDER_BY_DATE)
    }

    override fun readAppRunStartedAtUtcMs(clientPackage: String): Long? {
        // The newest of the app's "SessionStart" lines tells when its current process began.
        val read = query(
            clientPackage,
            "${LogTable.COLUMN_TAG} = ?",
            arrayOf(DevinLogFlagsApi.TAG_SESSION_START),
            sortOrder = "${LogTable.COLUMN_DATE} DESC, ${LogTable.COLUMN_ID} DESC",
        )
        // A marker that cannot be read leaves the run unknown; the report says so.
        return read.rows.firstOrNull()?.date
    }

    override fun countRowsOfOtherClients(clientPackage: String, fromUtcMs: Long, toUtcMs: Long): Int? {
        // A raw query of the provider is not limited to the client in its URI, so the client is a condition here.
        val selection = "${LogTable.COLUMN_CLIENT_ID} = ? AND ${LogTable.COLUMN_DATE} >= ? AND ${LogTable.COLUMN_DATE} < ?"
        val others = ClientContentProvider.getClientList(context).map { it.packageId }.filter { it != clientPackage }
        var total = 0
        for (other in others) {
            val count = try {
                context.contentResolver.query(
                    DevinUriHelper.getLogListUri(other, isRawQuery = true),
                    arrayOf("COUNT(*)"),
                    selection,
                    arrayOf(other, fromUtcMs.toString(), toUtcMs.toString()),
                    null,
                )?.use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
            } catch (exception: Exception) {
                Log.w(TAG, "Rows of another app could not be counted", exception)
                null
            }
            // One app that cannot be read makes the total unknown: a smaller number would be wrong.
            if (count == null) return null
            total += count
        }
        return total
    }

    /**
     * Rows of [clientPackage] only. The provider takes the selection of a raw query as it is and does
     * not limit it to the client named in the URI, so the client is the first condition.
     */
    private fun query(clientPackage: String, selection: String, args: Array<String>, sortOrder: String?): RowRead {
        val cursor = try {
            context.contentResolver.query(
                DevinUriHelper.getLogListUri(clientPackage, isRawQuery = true),
                PROJECTION,
                "${LogTable.COLUMN_CLIENT_ID} = ? AND ($selection)",
                arrayOf(clientPackage) + args,
                sortOrder,
            )
        } catch (exception: Exception) {
            Log.e(TAG, "Rows of $clientPackage could not be read", exception)
            null
        } ?: return RowRead.failed("Devin's log store did not answer")
        return try {
            cursor.use { readRows(it) }
        } catch (exception: Exception) {
            Log.e(TAG, "Rows of $clientPackage could not be read", exception)
            RowRead.failed("A row of the log store could not be read: ${exception.message}")
        }
    }

    private fun readRows(cursor: Cursor): RowRead {
        val idColumn = cursor.getColumnIndexOrThrow(LogTable.COLUMN_ID)
        val tagColumn = cursor.getColumnIndexOrThrow(LogTable.COLUMN_TAG)
        val valueColumn = cursor.getColumnIndexOrThrow(LogTable.COLUMN_VALUE)
        val dateColumn = cursor.getColumnIndexOrThrow(LogTable.COLUMN_DATE)
        val metaColumn = cursor.getColumnIndexOrThrow(LogTable.COLUMN_META)
        val typeColumn = cursor.getColumnIndexOrThrow(LogTable.COLUMN_TYPE_ID)
        val rows = ArrayList<ReportRow>(cursor.count)
        while (cursor.moveToNext()) {
            val meta = cursor.getStringOrNull(metaColumn)?.let { text ->
                try {
                    JSONObject(text)
                } catch (exception: Exception) {
                    null
                }
            }
            rows += ReportRow(
                id = cursor.getLong(idColumn),
                tag = cursor.getStringOrNull(tagColumn),
                value = cursor.getStringOrNull(valueColumn),
                date = cursor.getLong(dateColumn),
                meta = meta,
                typeId = cursor.getStringOrNull(typeColumn),
            )
        }
        return RowRead(rows, null)
    }

    private companion object {
        private const val TAG = "DevinSessionSource"

        /** Lines in the order the app wrote them; the row id breaks a tie. */
        private const val ORDER_BY_DATE = "${LogTable.COLUMN_DATE} ASC, ${LogTable.COLUMN_ID} ASC"

        private val PROJECTION = arrayOf(
            LogTable.COLUMN_ID,
            LogTable.COLUMN_TAG,
            LogTable.COLUMN_VALUE,
            LogTable.COLUMN_DATE,
            LogTable.COLUMN_META,
            LogTable.COLUMN_TYPE_ID,
        )
    }
}

/**
 * The report window of one session, on the wall clock. It opens at S, the first frame the encoder
 * wrote, and closes at E, the moment the screen capture stopped. A line the app logged at E or
 * later is not in the report, and one it logged before E is, however long its delivery took.
 *
 * S is the moment the first frame was presented, which is where the video starts, so that a line
 * of the report and the video agree on what was on screen. A frame's presentation time is on the
 * device's monotonic clock; it is mapped to the wall clock through the pair of clocks read when
 * the recording started, and is then an estimate, which [startIsEstimated] says. When that mapping
 * cannot be trusted, S is the wall clock at which the encoder gave the frame out instead, which
 * is a little later, and the report names it among its gaps.
 */
internal class ReportWindow(
    /** S, the first usable frame. */
    val startUtcMs: Long,
    /** Whether [startUtcMs] is the first frame's presentation time mapped to the wall clock. */
    val startIsEstimated: Boolean,
    /** E, the moment the capture stopped, or an estimate of it. */
    val stopUtcMs: Long,
    /** Whether [stopUtcMs] is an estimate, because Devin's process ended before the capture stopped. */
    val stopIsEstimated: Boolean,
    val lastFrameUtcMs: Long?,
) {
    fun contains(utcMs: Long): Boolean = utcMs >= startUtcMs && utcMs < stopUtcMs

    companion object {
        fun of(record: SessionRecord): ReportWindow {
            // The presentation of the first frame, when the clocks agree on it; else the moment
            // the encoder gave the frame out, which was kept before the clocks were.
            val presented = record.firstFramePresentedUtcMs()
            val start = presented
                ?: record.firstFrameUtcMs
                ?: record.recordingStartedAtUtcMs
                ?: record.stopRequestedAtUtcMs
                ?: record.requestedAtUtcMs
            val stop = record.captureStoppedAtUtcMs
            if (stop != null) {
                return ReportWindow(start, presented != null, maxOf(stop, start), stopIsEstimated = false, lastFrameUtcMs = record.lastFrameUtcMs)
            }
            // Devin's process ended before the capture stopped. The last frame is the latest moment
            // the screen is known to have been captured, so the window ends there.
            val estimate = listOfNotNull(record.lastFrameUtcMs, record.stopRequestedAtUtcMs, record.recordingStartedAtUtcMs)
                .maxOrNull() ?: start
            return ReportWindow(start, presented != null, maxOf(estimate, start), stopIsEstimated = true, lastFrameUtcMs = record.lastFrameUtcMs)
        }
    }
}

/** A network request of the client, as its row and the HAR entry in it describe it. */
internal data class ReportAttempt(
    val row: ReportRow,
    val entry: JSONObject?,
    val state: String,
    val startedAtUtcMs: Long,
    val endedAtUtcMs: Long?,
    /** How the request's own times were read, and how it stands in the window once classified. */
    val flags: List<String> = emptyList(),
) {
    val isPending: Boolean
        get() = state == SessionReportBuilder.STATE_PENDING

    /** Whether the response came when the screen capture had stopped, so it is not what the tester saw. */
    val answeredAfterStop: Boolean
        get() = SessionReportBuilder.FLAG_CROSSED_STOP in flags
}

/** What the report of a session holds: read once, so the JSON and the HAR agree. */
internal class ReportSelection(
    val record: SessionRecord,
    val window: ReportWindow,
    val events: List<ReportRow>,
    val attempts: List<ReportAttempt>,
    val counts: Counts,
    val appRunStartedAtUtcMs: Long?,
    val snapshotTakenAtUtcMs: Long?,
    val rowsOfOtherApps: Int?,
) {
    class Counts(
        val eventsBeforeStart: Int,
        val eventsAtOrAfterStop: Int,
        val attemptsEndedAtOrBeforeStart: Int,
        val attemptsStartedAtOrAfterStop: Int,
        val pendingFromAnEarlierAppRun: Int,
        val pendingNotAttributed: Int,
        val openAtFirstFrame: Int,
    )
}

/**
 * Builds the report of one finished session from the rows that the client app wrote to Devin's
 * log store:
 *
 * - `report.json`: the times of the session, and the events and requests of the window with their
 *   offsets from the first video frame;
 * - `network.har`: one HAR entry per request of the window, as the network writer stored it;
 * - a ZIP with these two files and the video, which the tester can share.
 *
 * The window runs from the first frame (S) to the moment the capture stopped (E). Events are
 * placed by the time the app itself logged them, which is what the store holds for a line, and
 * requests by their own start and end times. Both clocks are the one clock of the device. The
 * report is built some seconds after E, so that lines the app logged before E but had not yet
 * sent still arrive; E itself never moves.
 *
 * Only rows of the session's client are read, and only rows inside the window are written to the
 * report. Rows outside it are counted, and nothing else is kept of them: not their text, their
 * URLs, their errors, nor the names of other apps.
 */
internal class SessionReportBuilder(
    private val context: Context,
    private val store: SessionStore,
    private val onBuilt: (String) -> Unit,
    private val onFailed: (String, String) -> Unit,
    private val logSource: SessionLogSource = StoreLogSource(context),
    private val videoValidator: ((File, Long, Int) -> Boolean)? = null,
    /** Clears in-memory unsaved completion markers once a degraded `INCOMPLETE` record is saved to disk. */
    private val onVideoReconciled: ((String) -> Unit)? = null,
    /** Called when a background build meets an inconclusive video check instead of producing a wrong report. */
    private val onVideoInconclusive: ((String) -> Unit)? = null,
    private val videoOutcomeValidator: ((File, Long, Int) -> VideoValidationResult)? = null,
) {

    private val sessionLocks = ConcurrentHashMap<String, Any>()
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "DevinSessionReport").apply { isDaemon = true }
    }

    private fun lockFor(sessionId: String): Any = sessionLocks.getOrPut(sessionId) { Any() }

    /** Builds the report of [sessionId] after [delayMs], to let late lines arrive, then calls [onBuilt]. */
    fun buildLater(sessionId: String, delayMs: Long) {
        executor.schedule({ buildInBackground(sessionId) }, delayMs, TimeUnit.MILLISECONDS)
    }

    /** Builds the report now, for a session whose late lines arrived long ago or never will. */
    fun buildNow(sessionId: String) = buildLater(sessionId, 0)

    private fun buildInBackground(sessionId: String) {
        val built = try {
            val record = store.load(sessionId) ?: return
            // A report is made only once the video is closed: it says how the session ended.
            if (record.state == SessionState.CANCELLED || !record.isVideoClosed) return
            build(record)
            true
        } catch (exception: Exception) {
            // Nothing of a failed build is published. The session keeps its video, and its record says why it has no report.
            Log.e(TAG, "The report of session $sessionId could not be built", exception)
            onFailed(sessionId, exception.message ?: exception.javaClass.simpleName)
            false
        }
        if (built) {
            onBuilt(sessionId)
        }
    }

    /**
     * Notes the requests of the client that had no answer when the first frame was written. A
     * request that was already open at S, and is still open when the report is built, may have
     * been left behind by an earlier run of the app. It runs on the report thread and returns at once.
     */
    fun snapshotLater(record: SessionRecord) {
        val sessionId = record.sessionId
        val clientPackage = record.clientPackage
        val firstFrameUtcMs = record.firstFrameUtcMs ?: return
        executor.execute {
            try {
                takeStartSnapshot(sessionId, clientPackage, firstFrameUtcMs)
            } catch (exception: Exception) {
                // The report is built without the snapshot and says so.
                Log.w(TAG, "The requests open at the first frame could not be noted", exception)
            }
        }
    }

    private fun takeStartSnapshot(sessionId: String, clientPackage: String, firstFrameUtcMs: Long) {
        val file = store.startSnapshotFile(sessionId)
        // The snapshot is taken once: a second call must not move it away from the first frame.
        if (file.exists()) return
        val read = logSource.readAttempts(clientPackage, Long.MIN_VALUE, emptyList(), pendingOnly = true)
        if (read.error != null) throw IllegalStateException(read.error)
        val attempts = read.rows.map(::readAttempt).distinctBy { it.row.id }
        val json = JSONObject()
            .put("taken_at_utc_ms", firstFrameUtcMs)
            .put("attempts", JSONArray(attempts.map { attempt ->
                JSONObject().put("row_id", attempt.row.id).putOpt("started_at_utc_ms", attempt.startedAtUtcMs.takeIf { it > 0L })
            }))
        writeAtomically(file, json.toString(2))
    }

    /**
     * Reads `report.json` and `network.har` into the session's folder. The report describes the
     * session as it ends, not as it is while its report is being made: [SessionRecord.asEnded]
     * is written into it, and Devin's own record becomes the same when the report is in. Call
     * off the main thread.
     */
    fun build(record: SessionRecord): JSONObject = synchronized(lockFor(record.sessionId)) {
        val cleared = if (record.reportFailure == SessionController.VIDEO_CHECK_INCONCLUSIVE_DETAIL) {
            record.copy(reportFailure = null)
        } else {
            record
        }
        val ended = if (cleared.state == SessionState.INCOMPLETE && cleared.reportFailure == null) cleared else cleared.asEnded()
        val selection = select(ended)
        val har = buildHar(selection).toString(2)
        val harSha256 = sha256Hex(har.toByteArray(Charsets.UTF_8))
        val report = buildReport(selection, harSha256).toString(2)
        publish(record.sessionId, report, har, selection.attempts.size)
        JSONObject(report)
    }

    /**
     * One ZIP with the report, the HAR and, when the session has one, the video of the session, in
     * Devin's cache folder. Only these files leave Devin.
     *
     * The files are checked before they are packed, so that a tester never shares a session whose
     * report, HAR or video is missing or cannot be read. A report that is missing, or that is
     * not a report of this session, is written again first; one that only says of the session a
     * legacy finalizing state while companion files are valid is brought in line with Devin's
     * record by [alignReportWith]. Durable session state and report state must agree before a
     * package leaves Devin.
     *
     * Call off the main thread.
     *
     * @throws SessionExportException when the session cannot be shared; the message says which file is missing or invalid
     */
    fun export(sessionId: String): File = export(sessionId, reconcileVideo = false)

    /**
     * Exports [sessionId], optionally reconciling a broken stored video into a persisted `INCOMPLETE`
     * session with a rebuilt `INCOMPLETE` report (and never a `screen.mp4` entry) before packaging.
     */
    fun export(sessionId: String, reconcileVideo: Boolean): File = synchronized(lockFor(sessionId)) {
        var stored = store.load(sessionId) ?: throw SessionExportException("The session is no longer stored.")
        if (stored.reportFailure == SessionController.VIDEO_CHECK_INCONCLUSIVE_DETAIL) {
            val probeOutcome = if (expectsVideo(stored)) videoCheckOutcome(stored) else VideoValidationResult.Valid
            if (probeOutcome is VideoValidationResult.Inconclusive) {
                throw SessionExportException(INCONCLUSIVE_VIDEO_EXPORT_MESSAGE)
            }
            if (probeOutcome is VideoValidationResult.Valid) {
                val cleared = stored.copy(reportFailure = null)
                try {
                    store.save(cleared)
                    stored = cleared
                } catch (exception: Exception) {
                    throw SessionExportException("The session state could not be saved after checking its video: ${exception.message}")
                }
            }
        }
        if (stored.state == SessionState.CANCELLED) throw SessionExportException("The session has not ended.")
        if (!stored.isVideoClosed) throw SessionExportException("The video of the session was not closed.")
        var knownVideoOutcome: VideoValidationResult? = null
        if (expectsVideo(stored)) {
            val outcome = videoCheckOutcome(stored)
            if (outcome is VideoValidationResult.Inconclusive) {
                onVideoInconclusive?.invoke(sessionId)
                throw SessionExportException(INCONCLUSIVE_VIDEO_EXPORT_MESSAGE)
            }
            if (outcome is VideoValidationResult.Valid) knownVideoOutcome = outcome
        }
        if (reconcileVideo && expectsVideo(stored) && knownVideoOutcome !is VideoValidationResult.Valid) {
            try {
                store.deleteVideo(sessionId)
            } catch (exception: Exception) {
                Log.w(TAG, "Could not remove the unreadable video of session $sessionId", exception)
            }
            val degraded = degradedVideoRecord(stored)
            try {
                store.save(degraded)
            } catch (exception: Exception) {
                throw SessionExportException("The session state could not be saved without its unreadable $VIDEO_FILE: ${exception.message}")
            }
            onVideoReconciled?.invoke(sessionId)
            try {
                build(degraded)
            } catch (exception: Exception) {
                Log.e(TAG, "The INCOMPLETE report of session $sessionId could not be rebuilt without its video", exception)
                throw SessionExportException("$REPORT_FILE could not be updated to INCOMPLETE after $VIDEO_FILE failed: ${exception.message}")
            }
            onBuilt(sessionId)
            stored = store.load(sessionId) ?: throw SessionExportException("The session is no longer stored.")
        }
        if (stored.waitsOnlyForReport) {
            if (hasValidArtifacts(stored, expectedState = expectedExportStateOf(stored), knownVideoOutcome = knownVideoOutcome) || alignReportWith(stored)) {
                onBuilt(sessionId)
            } else if (stored.state.isOver) {
                try {
                    build(stored)
                } catch (exception: Exception) {
                    Log.e(TAG, "The report of session $sessionId could not be written again for sharing", exception)
                    throw SessionExportException("$REPORT_FILE is missing or does not describe this session, and could not be written again: ${exception.message}")
                }
                onBuilt(sessionId)
            } else {
                throw SessionExportException("The session has not ended.")
            }
            stored = store.load(sessionId) ?: throw SessionExportException("The session is no longer stored.")
        }
        if (stored.state.isActive) throw SessionExportException("The session has not ended.")
        if (stored.reportFailure != null) {
            throw SessionExportException("The session state could not be saved with its report: ${stored.reportFailure}")
        }
        val expectedState = expectedExportStateOf(stored)
        val initialCheck = validateArtifacts(stored, expectedState = expectedState, knownVideoOutcome = knownVideoOutcome)
        if (initialCheck is ArtifactValidation.Invalid) {
            if (!alignReportWith(stored) && initialCheck.rebuildableReportOnly) {
                try {
                    build(stored)
                } catch (exception: Exception) {
                    Log.e(TAG, "The report of session $sessionId could not be written again for sharing", exception)
                    throw SessionExportException("$REPORT_FILE is missing or does not describe this session, and could not be written again: ${exception.message}")
                }
                onBuilt(sessionId)
                stored = store.load(sessionId) ?: stored
            }
        }
        checkFilesOf(stored, knownVideoOutcome)
        return zip(stored)
    }

    private fun expectedExportStateOf(record: SessionRecord): SessionState =
        if (record.state == SessionState.INCOMPLETE) SessionState.INCOMPLETE else record.asEnded().state

    /** Expected terminal state after report publication/reconciliation for a session whose video is closed. */
    fun targetEndedStateOf(record: SessionRecord): SessionState = expectedExportStateOf(record)

    private fun expectsVideo(record: SessionRecord): Boolean =
        record.frameCount > 0 && (record.videoSizeBytes > 0L || record.hasVideo)

    private fun isVideoUsable(record: SessionRecord): Boolean = videoCheckOutcome(record) is VideoValidationResult.Valid

    private fun videoCheckOutcome(record: SessionRecord): VideoValidationResult {
        val videoFile = store.videoFile(record.sessionId)
        if (!videoFile.isFile) return VideoValidationResult.Invalid("$VIDEO_FILE is missing.")
        val length = videoFile.length()
        if (length == 0L) return VideoValidationResult.Invalid("$VIDEO_FILE is empty.")
        if (record.videoSizeBytes > 0L && length != record.videoSizeBytes) {
            return VideoValidationResult.Invalid("$VIDEO_FILE size does not match its closed size.")
        }
        return evaluateVideo(videoFile, record.videoSizeBytes, record.frameCount, videoValidator, videoOutcomeValidator)
    }

    private fun degradedVideoRecord(record: SessionRecord): SessionRecord = record.copy(
        state = SessionState.INCOMPLETE,
        videoSizeBytes = 0L,
        detail = record.detail ?: VIDEO_UNREADABLE_DETAIL,
        reportFailure = null,
    )

    /**
     * Brings a legacy `FINALIZING` report that is on disk in line with [record], without reading
     * the client's log again, provided its companion HAR and video files already match [record].
     *
     * Returns whether the report was rewritten. A report that already describes the session, that
     * is missing or cannot be read, whose companions are invalid, or that belongs to another
     * session, is left as it is.
     */
    fun alignReportWith(record: SessionRecord): Boolean = synchronized(lockFor(record.sessionId)) {
        val file = store.reportFile(record.sessionId)
        val report = file.takeIf { it.isFile }?.let(::readReport) ?: return false
        val session = report.optJSONObject("session") ?: return false
        if (session.optString("session_id") != record.sessionId) return false
        val target = if (record.state == SessionState.INCOMPLETE && record.reportFailure == null) record else record.asEnded()
        val currentReportState = session.optString("state")
        if (currentReportState == target.state.name) return false
        if (currentReportState != SessionState.FINALIZING.name) return false
        val aligned = JSONObject(report.toString()).apply {
            put("session", target.toJson())
        }
        if (validateParsedArtifacts(aligned, record, expectedState = target.state, knownVideoOutcome = null) !is ArtifactValidation.Valid) {
            return false
        }
        writeAtomically(file, aligned.toString(2))
        true
    }

    /**
     * Whether the files a tester would share are on disk: the report, the HAR and, when the
     * session has a video, the video. Only an ended session whose video is closed has them.
     * Whether they can be read is checked when the session is shared. Looks at the file system
     * only, so it is quick enough for Devin's screens.
     */
    fun hasFilesOf(record: SessionRecord): Boolean {
        if (record.state.isActive || record.state == SessionState.CANCELLED || !record.isVideoClosed || record.reportFailure != null) {
            return false
        }
        val sessionId = record.sessionId
        if (expectsVideo(record) && videoCheckOutcome(record) !is VideoValidationResult.Valid) return false
        val video = store.videoFile(sessionId)
        return store.reportFile(sessionId).isFile && store.harFile(sessionId).isFile &&
            (!record.hasVideo || video.isFile && video.length() > 0L)
    }

    private fun zip(record: SessionRecord): File = synchronized(lockFor(record.sessionId)) {
        val zipFile = context.tmpFileForCache(zipFileName(record.sessionId))
        val parent = folderOf(zipFile)
        val tempZip = File(parent, "${zipFile.name}.${UUID.randomUUID()}.tmp")
        try {
            if (zipFile.isDirectory) throw IllegalStateException("Target path ${zipFile.path} is a directory")
            // Only these three files leave Devin: nothing else of the session's folder is shared.
            val wanted = if (record.hasVideo) ZIP_CONTENT + VIDEO_FILE else ZIP_CONTENT
            ZipOutputStream(BufferedOutputStream(tempZip.outputStream())).use { zip ->
                store.sessionDir(record.sessionId).listFiles().orEmpty()
                    .filter { it.isFile && it.name in wanted }
                    .sortedBy { it.name }
                    .forEach { file ->
                        zip.putNextEntry(ZipEntry(file.name))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
            }
            if (!tempZip.renameTo(zipFile)) {
                tempZip.copyTo(zipFile, overwrite = true)
                tempZip.delete()
            }
        } catch (exception: Exception) {
            // A ZIP that could not be written whole, as on a storage that ran full, is removed: a
            // tester must not be handed one that ends in the middle of a file.
            tempZip.delete()
            zipFile.delete()
            throw SessionExportException("The ZIP of the session could not be written: ${exception.message}")
        }
        zipFile
    }

    /**
     * Validates the complete shareable artifact set (`report.json`, `network.har`, and
     * `screen.mp4` when expected) against [record]'s durable state.
     */
    private fun checkFilesOf(record: SessionRecord, knownVideoOutcome: VideoValidationResult? = null) {
        if (record.reportFailure != null) {
            throw SessionExportException("The session state could not be saved with its report: ${record.reportFailure}")
        }
        when (val validation = validateArtifacts(record, expectedState = expectedExportStateOf(record), knownVideoOutcome = knownVideoOutcome)) {
            ArtifactValidation.Valid -> Unit
            is ArtifactValidation.Invalid -> throw SessionExportException(validation.message)
            is ArtifactValidation.InconclusiveVideo -> throw SessionExportException(validation.message.ifBlank { INCONCLUSIVE_VIDEO_EXPORT_MESSAGE })
        }
    }

    private fun readReport(file: File): JSONObject? = try {
        JSONObject(file.readText())
    } catch (exception: Exception) {
        Log.w(TAG, "The report ${file.path} cannot be read", exception)
        null
    }

    /**
     * Unified artifact-set check used by both startup recovery/completion and export. Validates
     * `report.json`, companion `network.har` identity and request inventory, and `screen.mp4`
     * readability when video is expected.
     */
    fun hasValidArtifacts(
        record: SessionRecord,
        expectedState: SessionState = record.asEnded().state,
        knownVideoOutcome: VideoValidationResult? = null,
    ): Boolean = validateArtifacts(record, expectedState, knownVideoOutcome) is ArtifactValidation.Valid

    private sealed interface ArtifactValidation {
        object Valid : ArtifactValidation
        class Invalid(val message: String, val rebuildableReportOnly: Boolean = false) : ArtifactValidation
        class InconclusiveVideo(val message: String) : ArtifactValidation
    }

    private fun validateArtifacts(
        record: SessionRecord,
        expectedState: SessionState,
        knownVideoOutcome: VideoValidationResult? = null,
    ): ArtifactValidation {
        val reportFile = store.reportFile(record.sessionId)
        val report = reportFile.takeIf { it.isFile }?.let(::readReport)
            ?: return ArtifactValidation.Invalid("$REPORT_FILE is missing or cannot be read.", rebuildableReportOnly = true)
        return validateParsedArtifacts(report, record, expectedState, knownVideoOutcome)
    }

    private fun validateParsedArtifacts(
        report: JSONObject,
        record: SessionRecord,
        expectedState: SessionState,
        knownVideoOutcome: VideoValidationResult?,
    ): ArtifactValidation {
        val sessionId = record.sessionId
        if (SessionReportSummary.parse(report) == null) {
            return ArtifactValidation.Invalid("$REPORT_FILE is incomplete or cannot be read.", rebuildableReportOnly = true)
        }
        val session = report.optJSONObject("session")
            ?: return ArtifactValidation.Invalid("$REPORT_FILE does not describe this session.", rebuildableReportOnly = true)
        if (session.optString("session_id") != sessionId) {
            return ArtifactValidation.Invalid("$REPORT_FILE does not describe this session.", rebuildableReportOnly = true)
        }
        val reportClient = session.optString("client_package")
        val clientBlockPkg = report.optJSONObject("client")?.optString("package").orEmpty()
        if (record.clientPackage.isNotEmpty() &&
            ((reportClient.isNotEmpty() && reportClient != record.clientPackage) ||
                (clientBlockPkg.isNotEmpty() && clientBlockPkg != record.clientPackage))
        ) {
            return ArtifactValidation.Invalid("$REPORT_FILE names another client package.", rebuildableReportOnly = true)
        }
        if (session.optString("state") != expectedState.name) {
            return ArtifactValidation.Invalid("$REPORT_FILE does not match the saved session state.")
        }

        val expectedHasVideo = (expectedState == SessionState.READY || expectedState == SessionState.INCOMPLETE) &&
            record.frameCount > 0 && record.videoSizeBytes > 0L
        val files = report.optJSONObject("files")
            ?: return ArtifactValidation.Invalid("$REPORT_FILE lists other files than the session has.")
        val listsVideo = files.opt("video") == VIDEO_FILE
        if (listsVideo != expectedHasVideo) {
            return ArtifactValidation.Invalid("$REPORT_FILE lists other files than the session has.")
        }
        if (files.optString("har") != HAR_FILE || files.optString("report") != REPORT_FILE) {
            return ArtifactValidation.Invalid("$REPORT_FILE lists invalid companion files.")
        }

        val reportEvents = report.optJSONArray("events")
            ?: return ArtifactValidation.Invalid("$REPORT_FILE is missing events.")
        val reportRequests = report.optJSONArray("requests")
            ?: return ArtifactValidation.Invalid("$REPORT_FILE is missing requests.")
        val counts = report.optJSONObject("counts")
            ?: return ArtifactValidation.Invalid("$REPORT_FILE is missing counts.")
        if (counts.optInt("events_in_window", -1) != reportEvents.length() ||
            counts.optInt("requests_included", -1) != reportRequests.length()
        ) {
            return ArtifactValidation.Invalid("$REPORT_FILE has inconsistent counts.")
        }

        val harCheck = validateCompanionHar(record, report, files, reportRequests)
        if (harCheck !is ArtifactValidation.Valid) return harCheck

        if (expectedHasVideo) {
            when (val outcome = knownVideoOutcome ?: videoCheckOutcome(record)) {
                is VideoValidationResult.Valid -> Unit
                is VideoValidationResult.Inconclusive -> return ArtifactValidation.InconclusiveVideo(
                    outcome.reason.ifBlank { INCONCLUSIVE_VIDEO_EXPORT_MESSAGE },
                )
                is VideoValidationResult.Invalid -> {
                    val present = store.videoFile(sessionId).let { it.isFile && it.length() > 0L }
                    return ArtifactValidation.Invalid(if (present) "$VIDEO_FILE cannot be read." else "$VIDEO_FILE is missing.")
                }
            }
        }
        return ArtifactValidation.Valid
    }

    private fun validateCompanionHar(
        record: SessionRecord,
        report: JSONObject,
        files: JSONObject,
        reportRequests: JSONArray,
    ): ArtifactValidation {
        val sessionId = record.sessionId
        val harFile = store.harFile(sessionId)
        if (!harFile.isFile) return ArtifactValidation.Invalid("$HAR_FILE is missing or cannot be read.")
        val harBytes = try {
            harFile.readBytes()
        } catch (exception: Exception) {
            return ArtifactValidation.Invalid("$HAR_FILE is missing or cannot be read.")
        }
        val har = try {
            JSONObject(harBytes.toString(Charsets.UTF_8))
        } catch (exception: Exception) {
            return ArtifactValidation.Invalid("$HAR_FILE is missing or cannot be read.")
        }
        val log = har.optJSONObject("log") ?: return ArtifactValidation.Invalid("$HAR_FILE is missing or cannot be read.")
        val entries = log.optJSONArray("entries") ?: return ArtifactValidation.Invalid("$HAR_FILE is missing or cannot be read.")

        val formatVersion = report.optInt("format_version", 0)
        val expectedPageId = "session_$sessionId"
        val pages = log.optJSONArray("pages")
        if (pages != null && pages.length() > 0) {
            val page = pages.optJSONObject(0) ?: return ArtifactValidation.Invalid("$HAR_FILE has an invalid page entry.")
            if (page.optString("id") != expectedPageId) {
                return ArtifactValidation.Invalid("$HAR_FILE does not belong to this session.")
            }
            val title = page.optString("title")
            if (title.startsWith("QA session of ") && record.clientPackage.isNotEmpty() &&
                title.removePrefix("QA session of ") != record.clientPackage
            ) {
                return ArtifactValidation.Invalid("$HAR_FILE names another client package.")
            }
        } else if (formatVersion >= 3) {
            // Format v3 always writes the session page, keeping valid 0-entry empty traffic distinguishable from truncation or swaps.
            return ArtifactValidation.Invalid("$HAR_FILE is missing session page metadata.")
        }

        if (entries.length() != reportRequests.length()) {
            return ArtifactValidation.Invalid("$HAR_FILE request count (${entries.length()}) does not match $REPORT_FILE (${reportRequests.length()}).")
        }

        for (index in 0 until reportRequests.length()) {
            val req = reportRequests.optJSONObject(index)
                ?: return ArtifactValidation.Invalid("$REPORT_FILE has an invalid request at index $index.")
            val entry = entries.optJSONObject(index)
                ?: return ArtifactValidation.Invalid("$HAR_FILE has an invalid entry at index $index.")
            val harReq = entry.optJSONObject("request")
                ?: return ArtifactValidation.Invalid("$HAR_FILE entry $index is missing request details.")
            val harResp = entry.optJSONObject("response")
                ?: return ArtifactValidation.Invalid("$HAR_FILE entry $index is missing response details.")

            val pageref = entry.optString("pageref")
            if ((formatVersion >= 3 || pageref.isNotEmpty()) && pageref != expectedPageId) {
                return ArtifactValidation.Invalid("$HAR_FILE entry $index belongs to another session.")
            }
            val comment = entry.optString("comment")
            if (formatVersion >= 3 || comment.startsWith("Devin session ")) {
                val match = HAR_COMMENT_REGEX.find(comment)
                    ?: return ArtifactValidation.Invalid("$HAR_FILE entry $index is missing request identity metadata.")
                val entrySessionId = match.groupValues[1]
                val entryRowId = match.groupValues[2].toLongOrNull()
                val entryState = match.groupValues[3]
                if (entrySessionId != sessionId || entryRowId != req.optLong("row_id", Long.MIN_VALUE) || entryState != req.optString("state")) {
                    return ArtifactValidation.Invalid("$HAR_FILE entry $index does not match request row ${req.optLong("row_id")} in $REPORT_FILE.")
                }
            }
            if (req.optString("method") != harReq.optString("method")) {
                return ArtifactValidation.Invalid("$HAR_FILE entry $index method does not match $REPORT_FILE.")
            }
            if (req.has("status") && !req.isNull("status") && req.optString("response_in_har") != "none") {
                if (harResp.optInt("status", -1) != req.optInt("status", -2)) {
                    return ArtifactValidation.Invalid("$HAR_FILE entry $index status does not match $REPORT_FILE.")
                }
            }
        }

        val declaredHarSha256 = files.optString("har_sha256").trim()
        if (declaredHarSha256.isNotEmpty() && !sha256Hex(harBytes).equals(declaredHarSha256, ignoreCase = true)) {
            return ArtifactValidation.Invalid("$HAR_FILE does not match $REPORT_FILE digest.")
        }
        return ArtifactValidation.Valid
    }

    /** Removes the shared copy of a session's report from the cache folder. */
    fun deleteSharedCopy(sessionId: String) {
        context.tmpFileForCache(zipFileName(sessionId)).delete()
    }

    /** What the report of [sessionId] holds, or `null` when it has not been written or cannot be read. */
    fun summary(sessionId: String): SessionReportSummary? = SessionReportSummary.read(store.reportFile(sessionId))

    // --- Selection ---

    /** Reads the rows of the session's client once and decides what the report holds. */
    private fun select(record: SessionRecord): ReportSelection {
        val window = ReportWindow.of(record)
        val eventRead = logSource.readEvents(record.clientPackage, window.startUtcMs - EVENT_MARGIN_MS, window.stopUtcMs + EVENT_MARGIN_MS)
        val snapshot = readStartSnapshot(record.sessionId)
        val attemptRead = logSource.readAttempts(record.clientPackage, window.startUtcMs - REQUEST_LOOKBACK_MS, snapshot?.rowIds.orEmpty(), pendingOnly = false)
        val readFailure = listOfNotNull(
            eventRead.error?.let { "The log lines of the app could not be read: $it" },
            attemptRead.error?.let { "The network requests of the app could not be read: $it" },
        )
        // A store that cannot be read is not a session without events. No report is published then.
        if (readFailure.isNotEmpty()) throw LogReadException(readFailure.joinToString("; "))
        val appRunStartedAtUtcMs = note("The start of the app's current run could not be read") {
            logSource.readAppRunStartedAtUtcMs(record.clientPackage)
        }
        // The lines of other apps are only noted, to explain what the report leaves out. When they
        // cannot be counted the report is built without the number and says so.
        val rowsOfOtherClients = note("The lines of other apps could not be counted") {
            logSource.countRowsOfOtherClients(record.clientPackage, window.startUtcMs, window.stopUtcMs)
        }

        val events = eventRead.rows
            .distinctBy { it.id }
            .sortedWith(compareBy({ it.date }, { it.id }))
        val eventsBeforeStart = events.count { it.date < window.startUtcMs }
        val eventsAtOrAfterStop = events.count { it.date >= window.stopUtcMs }
        val includedEvents = events.filter { window.contains(it.date) }

        // One row is one attempt: the writer updates a request's row in place, and an update that is
        // read twice is kept once. The report and the HAR list them as they began, since a row's
        // own time is when it was last written, which is when a request ended.
        val attempts = attemptRead.rows.map(::readAttempt).distinctBy { it.row.id }
            .sortedWith(compareBy({ it.startedAtUtcMs }, { it.row.id }))
        val snapshotRowIds = snapshot?.rowIds.orEmpty()
        val excluded = ArrayList<ReportAttempt>()
        val confirmed = ArrayList<ReportAttempt>()
        var pendingFromAnEarlierAppRun = 0
        var pendingNotAttributed = 0
        for (attempt in attempts) {
            val inWindow = attempt.startedAtUtcMs < window.stopUtcMs && (attempt.endedAtUtcMs == null || attempt.endedAtUtcMs > window.startUtcMs)
            if (!inWindow) {
                excluded += attempt
                continue
            }
            if (attempt.isPending) {
                // A request that is still open was started by the process that wrote its row. When
                // the app began a new run after that, the request was left behind by the old one.
                val fromEarlierRun = appRunStartedAtUtcMs != null && attempt.startedAtUtcMs < appRunStartedAtUtcMs
                // Without a run marker, a request that was already open at the first frame cannot be
                // attributed to the app's current run, unless the snapshot proves it was not open then.
                val notAttributed = appRunStartedAtUtcMs == null && attempt.startedAtUtcMs < window.startUtcMs &&
                    (snapshot == null || attempt.row.id in snapshotRowIds)
                if (fromEarlierRun) {
                    pendingFromAnEarlierAppRun++
                    continue
                }
                if (notAttributed) {
                    pendingNotAttributed++
                    continue
                }
            }
            confirmed += attempt
        }
        // Each request is placed in the window once, here. The counts, the flags of the report
        // and the HAR are read from this, so that they cannot disagree about a request.
        val classified = confirmed.map { attempt ->
            attempt.copy(
                flags = attempt.flags + listOfNotNull(
                    FLAG_PENDING.takeIf { attempt.isPending },
                    FLAG_CROSSED_START.takeIf { attempt.startedAtUtcMs < window.startUtcMs },
                    FLAG_CROSSED_STOP.takeIf { attempt.endedAtUtcMs != null && attempt.endedAtUtcMs >= window.stopUtcMs },
                ),
            )
        }
        val counts = ReportSelection.Counts(
            eventsBeforeStart = eventsBeforeStart,
            eventsAtOrAfterStop = eventsAtOrAfterStop,
            attemptsEndedAtOrBeforeStart = excluded.count { it.endedAtUtcMs != null && it.endedAtUtcMs <= window.startUtcMs },
            attemptsStartedAtOrAfterStop = excluded.count { it.startedAtUtcMs >= window.stopUtcMs },
            pendingFromAnEarlierAppRun = pendingFromAnEarlierAppRun,
            pendingNotAttributed = pendingNotAttributed,
            openAtFirstFrame = classified.count { it.row.id in snapshotRowIds },
        )
        return ReportSelection(
            record,
            window,
            includedEvents,
            classified,
            counts,
            appRunStartedAtUtcMs,
            snapshot?.takenAtUtcMs,
            rowsOfOtherClients,
        )
    }

    /**
     * Reads a note that the report can do without. Unlike the lines and the requests of the app,
     * which the report is made of, a note that cannot be read leaves the report without it.
     */
    private inline fun <T> note(note: String, read: () -> T): T? = try {
        read()
    } catch (exception: Exception) {
        Log.w(TAG, note, exception)
        null
    }

    /**
     * A request's own times come from its HAR entry; the time of its row is only a fallback, since
     * the writer moves it each time the row is updated.
     */
    private fun readAttempt(row: ReportRow): ReportAttempt {
        val meta = row.meta
        val entry = meta?.optJSONObject(DevinHttpFlagsApi.KEY_HAR)?.optJSONObject("log")?.optJSONArray("entries")?.optJSONObject(0)
        val flags = ArrayList<String>()
        val storedStart = entry?.optString("startedDateTime")?.takeIf { it.isNotEmpty() }?.let(::parseIsoMs)
        val start = storedStart ?: run {
            flags += FLAG_TIME_FROM_ROW_DATE
            row.date
        }
        val statusType = meta?.optInt(DevinHttpFlagsApi.KEY_STATUS_TYPE) ?: DevinLogFlagsApi.IN_PROGRESS
        val durationMs = entry?.optLong("time", -1L) ?: -1L
        // The writer's own status decides. A request that failed has no response object, but it ended.
        val state = when {
            entry == null || statusType == DevinLogFlagsApi.IN_PROGRESS -> STATE_PENDING
            statusType == DevinLogFlagsApi.ERROR -> STATE_ERROR
            else -> STATE_FINISHED
        }
        // The stored duration ends when the response headers arrived. A body that keeps arriving
        // after them makes the row arrive much later, and the request really ended near that time.
        val endAtHeaders = durationMs.takeIf { it >= 0 }?.let { start + it }
        val end = if (state == STATE_PENDING) {
            null
        } else if (endAtHeaders != null && row.date - endAtHeaders <= END_TOLERANCE_MS) {
            endAtHeaders
        } else {
            // It ended without a usable duration: it failed, or its body arrived well after its
            // headers. The row was last written when it ended, so that time is the estimate.
            flags += FLAG_END_FROM_ROW_DATE
            row.date
        }
        return ReportAttempt(row, entry, state, start, end, flags)
    }

    private fun readStartSnapshot(sessionId: String): StartSnapshot? {
        val file = store.startSnapshotFile(sessionId)
        if (!file.exists()) return null
        return try {
            val json = JSONObject(file.readText())
            val attempts = json.optJSONArray("attempts")?.let { array ->
                List(array.length()) { index -> array.optJSONObject(index) }.mapNotNull { item ->
                    SnapshotAttempt(item.optLong("row_id"), item.optLongOrNull("started_at_utc_ms"))
                }
            }.orEmpty()
            StartSnapshot(json.optLong("taken_at_utc_ms"), attempts)
        } catch (exception: Exception) {
            Log.w(TAG, "The requests noted at the first frame could not be read", exception)
            null
        }
    }

    private class StartSnapshot(val takenAtUtcMs: Long, val attempts: List<SnapshotAttempt>) {
        val rowIds: List<Long> = attempts.map { it.rowId }
    }

    private class SnapshotAttempt(val rowId: Long, val startedAtUtcMs: Long?)

    // --- report.json ---

    private fun buildReport(selection: ReportSelection, harSha256: String): JSONObject {
        val record = selection.record
        val window = selection.window
        val counts = selection.counts
        val confirmed = selection.attempts
        val pending = confirmed.count { it.isPending }
        val crossedStart = confirmed.count { FLAG_CROSSED_START in it.flags }
        val crossedStop = confirmed.count { it.answeredAfterStop }

        val eventsJson = JSONArray()
        selection.events.forEach { row ->
            eventsJson.put(
                JSONObject()
                    .put("row_id", row.id)
                    .put("tag", row.tag)
                    .put("logged_at_utc_ms", row.date)
                    .put("offset_ms", row.date - window.startUtcMs)
                    .put("value", row.value)
                    .putOpt("meta", row.meta)
            )
        }
        val requestsJson = JSONArray()
        confirmed.forEach { attempt -> requestsJson.put(requestJson(attempt, window)) }

        val gaps = JSONArray()
        fun gap(code: String, count: Int? = null) {
            gaps.put(JSONObject().put("code", code).putOpt("count", count).put("explanation", GAP_EXPLANATIONS.getValue(code)))
        }
        gap(GAP_LINES_STILL_IN_TRANSIT)
        if (window.stopIsEstimated) gap(GAP_CAPTURE_STOP_ESTIMATED)
        if (!window.startIsEstimated && record.firstFrameUtcMs != null) gap(GAP_FIRST_FRAME_TIME_FROM_ENCODER_OUTPUT)
        if (pending > 0) gap(GAP_REQUESTS_PENDING, pending)
        if (crossedStop > 0) gap(GAP_RESPONSE_AFTER_STOP_REDUCED, crossedStop)
        if (confirmed.any { FLAG_TIME_FROM_ROW_DATE in it.flags }) gap(GAP_REQUEST_TIME_FROM_ROW_DATE)
        if (confirmed.any { FLAG_END_FROM_ROW_DATE in it.flags }) gap(GAP_REQUEST_END_FROM_ROW_DATE)
        if (counts.pendingFromAnEarlierAppRun > 0) gap(GAP_REQUESTS_FROM_AN_EARLIER_APP_RUN, counts.pendingFromAnEarlierAppRun)
        if (counts.pendingNotAttributed > 0) gap(GAP_REQUESTS_NOT_ATTRIBUTED, counts.pendingNotAttributed)
        if (selection.rowsOfOtherApps != null && selection.rowsOfOtherApps > 0) gap(GAP_ROWS_OF_OTHER_APPS_NOT_INCLUDED, selection.rowsOfOtherApps)
        if (selection.rowsOfOtherApps == null) gap(GAP_ROWS_OF_OTHER_APPS_NOT_COUNTED)
        if (record.hostBuildLabel == null) gap(GAP_HOST_BUILD_LABEL_UNKNOWN)
        if (record.hostRunId == null) gap(GAP_HOST_RUN_ID_UNKNOWN)

        return JSONObject().apply {
            put("format", REPORT_FORMAT)
            put("format_version", 3)
            put("generated_at_utc_ms", System.currentTimeMillis())
            put("session", record.toJson())
            put("client", JSONObject().apply {
                put("package", record.clientPackage)
                put("version_name", record.hostVersionName)
                put("version_code", record.hostVersionCode)
                put("build_label", record.hostBuildLabel)
                put("host_run_id", record.hostRunId)
                put("sdk_version", record.sdkVersion)
                put("app_run_started_at_utc_ms", selection.appRunStartedAtUtcMs)
                put(
                    "metadata_source",
                    if (record.source == SessionSource.SHAKE) "the request the app sent" else "the installed package, read by Devin",
                )
            })
            put("devin", JSONObject().apply {
                put("app_version", BuildConfig.VERSION_NAME)
                put("protocol_version", SessionContract.PROTOCOL_VERSION)
            })
            put("files", JSONObject().apply {
                put("video", if (record.videoSizeBytes > 0) VIDEO_FILE else JSONObject.NULL)
                put("har", HAR_FILE)
                put("har_sha256", harSha256)
                put("report", REPORT_FILE)
            })
            put("time", JSONObject().apply {
                put("requested_at_utc_ms", record.requestedAtUtcMs)
                put("recording_started_at_utc_ms", record.recordingStartedAtUtcMs)
                put("first_frame_utc_ms", window.startUtcMs)
                put("first_frame_is_estimated", window.startIsEstimated)
                putOpt("first_frame_encoder_output_utc_ms", record.firstFrameUtcMs)
                putOpt("last_frame_presented_utc_ms_estimated", record.lastFramePresentedUtcMs())
                put("capture_stopped_at_utc_ms", window.stopUtcMs)
                put("capture_stopped_is_estimated", window.stopIsEstimated)
                putOpt("last_frame_utc_ms", window.lastFrameUtcMs)
                putOpt("stop_requested_at_utc_ms", record.stopRequestedAtUtcMs)
                put("video_duration_ms", record.videoDurationMs)
                put("late_delivery_wait_ms", BUILD_DELAY_AFTER_STOP_MS)
                put("units", "Every time ending in _utc_ms is a wall-clock time in milliseconds since the epoch, on the device's clock. "
                    + "A frame's presentation time is on the monotonic clock of the device, which does not move when the wall clock is corrected.")
                put("clock_mapping", "The wall clock and the monotonic clock are read together when the recording starts. "
                    + "A frame's presentation time is mapped to the wall clock through that pair, which gives an estimate: "
                    + "first_frame_utc_ms is that estimate for the first frame when first_frame_is_estimated is true. "
                    + "first_frame_encoder_output_utc_ms is the wall clock as read when the encoder gave that frame out, "
                    + "and capture_stopped_at_utc_ms is the wall clock as read when the capture stopped.")
                put("estimated_endpoints", if (window.stopIsEstimated || window.startIsEstimated) {
                    listOfNotNull(
                        "Devin's process ended before the capture stopped, so the capture-stop time is estimated as the latest of the last frame and the requested stop. Lines the app logged between that moment and the end of the process may be missing."
                            .takeIf { window.stopIsEstimated },
                        "The start of the window is the first frame's presentation time, mapped to the wall clock through the two clocks read when the recording started. A correction of the wall clock between that reading and the frame moves it by as much."
                            .takeIf { window.startIsEstimated },
                    ).joinToString(" ")
                } else {
                    JSONObject.NULL
                })
                put("event_window_rule", "An event is in the report when the app logged it at or after first_frame_utc_ms and before capture_stopped_at_utc_ms. "
                    + "Its offset is from the first frame, which is where the video starts.")
                put("request_window_rule", "A request is in the report when it started before capture_stopped_at_utc_ms and ended after "
                    + "first_frame_utc_ms, or has not ended. Its times are its own, as the network writer stored them.")
                put("accuracy", JSONObject().apply {
                    put("first_frame", if (window.startIsEstimated) {
                        "The moment the first frame was presented, mapped to the wall clock. The video starts there."
                    } else {
                        "The moment the encoder gave the first frame out, which is after that frame was on screen."
                    })
                    put("encoder_lag", record.encoderLag?.toJson()?.apply {
                        put("meaning", "For each frame the encoder wrote, the time from its presentation to the moment the encoder gave it out, "
                            + "read on the monotonic clock. It is how far a frame of the video lags behind the screen, before the app's own drawing time.")
                    } ?: JSONObject.NULL)
                    put("events", "The moment the app logged the line, on the device clock. It is not the moment Devin received it, "
                        + "and the frame that shows the line comes encoder_lag later at the least.")
                    put("requests", "The start and the wait for the response headers are measured by the app that made the request. "
                        + "A response whose body arrived after its headers ends, for this report, when the app last wrote the row.")
                })
            })
            put("events", eventsJson)
            put("requests", requestsJson)
            put("not_included", JSONObject().apply {
                put("events_before_first_frame", counts.eventsBeforeStart)
                put("events_at_or_after_stop", counts.eventsAtOrAfterStop)
                put("requests_ended_at_or_before_first_frame", counts.attemptsEndedAtOrBeforeStart)
                put("requests_started_at_or_after_stop", counts.attemptsStartedAtOrAfterStop)
                put("requests_still_open_from_an_earlier_app_run", counts.pendingFromAnEarlierAppRun)
                put("requests_still_open_not_attributed", counts.pendingNotAttributed)
            })
            put("rows_of_other_apps", JSONObject().apply {
                put("in_the_same_time", selection.rowsOfOtherApps?.let { it as Any } ?: JSONObject.NULL)
                put("included_in_this_report", 0)
            })
            put("log_read", JSONObject().apply {
                put("events", "ok")
                put("requests", "ok")
                put("requests_open_at_first_frame", if (selection.snapshotTakenAtUtcMs != null) "ok" else "missing")
                put("app_run_marker", if (selection.appRunStartedAtUtcMs != null) "found" else "none_or_unreadable")
                put("other_apps", if (selection.rowsOfOtherApps != null) "ok" else "failed")
            })
            put("coverage_gaps", gaps)
            put("counts", JSONObject().apply {
                put("events_in_window", selection.events.size)
                put("requests_included", confirmed.size)
                put("requests_without_response", pending)
                put("requests_started_before_first_frame", crossedStart)
                put("requests_answered_after_stop", crossedStop)
                put("requests_open_at_first_frame", counts.openAtFirstFrame)
                put("requests_still_open_from_an_earlier_app_run", counts.pendingFromAnEarlierAppRun)
                put("requests_still_open_not_attributed", counts.pendingNotAttributed)
                put("rows_of_other_apps_in_the_same_time", selection.rowsOfOtherApps?.let { it as Any } ?: JSONObject.NULL)
            })
            put("contains_raw_data", true)
            put("contains_raw_data_note", "The report holds the app's own log lines and request details, including any credentials the app sent or logged. Use test accounts only.")
        }
    }

    /** What the report says about one request. The fields written here are the only ones that leave Devin. */
    private fun requestJson(attempt: ReportAttempt, window: ReportWindow): JSONObject {
        val response = attempt.entry?.optJSONObject("response")
        val requestPart = attempt.entry?.optJSONObject("request")
        val flags = attempt.flags
        return JSONObject().apply {
            put("row_id", attempt.row.id)
            put("method", requestPart?.optString("method"))
            put("url", attempt.row.meta?.optString(DevinHttpFlagsApi.KEY_URL) ?: requestPart?.optString("url"))
            put("state", attempt.state)
            response?.let { put("status", it.optInt("status")) }
            put("started_at_utc_ms", attempt.startedAtUtcMs)
            putOpt("ended_at_utc_ms", attempt.endedAtUtcMs)
            put("offset_start_ms", attempt.startedAtUtcMs - window.startUtcMs)
            putOpt("offset_end_ms", attempt.endedAtUtcMs?.minus(window.startUtcMs))
            put("flags", JSONArray(flags))
            put("response_in_har", if (attempt.answeredAfterStop) "status_and_duration_only" else if (attempt.isPending) "none" else "full")
            // Why a request failed is part of its outcome: it belongs to a response that came after
            // the stop as little as the response itself does.
            if (!attempt.answeredAfterStop) errorSummaryOf(attempt)?.let { put("error_summary", it) }
        }
    }

    /** What the app's network writer noted of why a request failed, when it did. */
    private fun errorSummaryOf(attempt: ReportAttempt): String? =
        attempt.row.meta?.optString(DevinHttpFlagsApi.KEY_SUMMERY_OF_ERROR)?.takeIf { it.isNotEmpty() }

    // --- network.har ---

    private fun buildHar(selection: ReportSelection): JSONObject {
        val record = selection.record
        val pageId = "session_${record.sessionId}"
        val entries = JSONArray()
        selection.attempts.forEach { attempt ->
            // A network row that holds no request details is in the HAR as it is in the report.
            val entry = attempt.entry?.let { JSONObject(it.toString()) } ?: entryWithoutDetails(attempt)
            entry.put("pageref", pageId)
            if (attempt.answeredAfterStop) {
                // The response arrived when the capture had stopped, so it is not what the tester saw.
                entry.put("response", statusOnlyResponse(entry.optJSONObject("response")))
            } else if (entry.isNull("response")) {
                // HAR 1.2 requires a response object. Status 0 stands for none.
                entry.put("response", noResponse(pending = attempt.isPending))
            }
            // A failure that came with a response after the stop is left out, as the response is.
            errorSummaryOf(attempt)?.takeUnless { attempt.answeredAfterStop }?.let { entry.put("_error", it) }
            attempt.endedAtUtcMs?.takeIf { FLAG_END_FROM_ROW_DATE in attempt.flags }?.let { end ->
                // HAR has no field for an estimated end, so this is a Devin field on the entry.
                val totalMs = end - attempt.startedAtUtcMs
                entry.put("_time_total_estimated_ms", totalMs)
                coverWholeRequest(entry, totalMs)
            }
            entry.put(
                "comment",
                "Devin session ${record.sessionId}, row ${attempt.row.id}: ${attempt.state}" +
                    attempt.flags.joinToString("") { ", $it" },
            )
            entries.put(asHarEntry(entry))
        }
        val page = JSONObject().apply {
            put("startedDateTime", formatIso(selection.window.startUtcMs))
            put("id", pageId)
            put("title", "QA session of ${record.clientPackage}")
            put("pageTimings", JSONObject().put("onContentLoad", -1).put("onLoad", -1))
            put("comment", "The recording, from the first frame to the moment the screen capture stopped")
        }
        return JSONObject().apply {
            put("log", JSONObject().apply {
                put("version", "1.2")
                put("creator", JSONObject().apply {
                    put("name", "devin_present")
                    put("version", BuildConfig.VERSION_NAME)
                    put("comment", "One entry per request of the session, as the app's network writer stored it. " +
                        "time covers the whole request when its body arrived after its response headers")
                })
                put("pages", JSONArray().put(page))
                put("entries", entries)
            })
        }
    }

    /**
     * An entry in the shape HAR 1.2 asks for, which a strict reader of HAR files holds it to. The
     * network writer leaves a member it did not fill as `null`, and HAR has no null: such a member is
     * left out, and a timing that does not apply is -1, as HAR says it is. A JSON body, which the
     * writer stores parsed, is written as text again. Only this copy is changed; the stored row stays
     * as the writer wrote it.
     */
    private fun asHarEntry(entry: JSONObject): JSONObject {
        // A JSON body is stored parsed. It becomes text before anything else, so that a null of
        // the body itself stays in it.
        textAsStored(entry.optJSONObject("request")?.optJSONObject("postData"))
        textAsStored(entry.optJSONObject("response")?.optJSONObject("content"))
        val server = entry.optString("serverIPAddress")
        if (server.isNotEmpty() && !isIpAddress(server)) entry.remove("serverIPAddress")
        val harEntry = withoutNulls(entry, member = null) as JSONObject
        val response = harEntry.optJSONObject("response")
        val content = response?.optJSONObject("content")
        if (content != null && content.optLong("size", -1L) == 0L) {
            // HAR gives the length of the body, which the writer leaves at zero: the text that is
            // written here, or what the app received when there is no text.
            val written = (content.opt("text") as? String)?.toByteArray(Charsets.UTF_8)?.size?.toLong()?.takeIf { it > 0 }
            val received = response.optLong("bodySize", -1L).takeIf { it > 0 && !hasHeader(response, "content-encoding") }
            (written ?: received)?.let { content.put("size", it) }
        }
        return harEntry
    }

    /**
     * Whether [text] is an IP address. The network writer stores the name of the server it talked
     * to, where HAR asks for the IP address; a name is left out of the HAR.
     */
    private fun isIpAddress(text: String): Boolean =
        text.matches(Regex("([0-9]{1,3}\\.){3}[0-9]{1,3}")) || (':' in text && text.matches(Regex("[0-9a-fA-F:.]+")))

    /** The body of [holder], when the writer stored it as parsed JSON, is written as its text. */
    private fun textAsStored(holder: JSONObject?) {
        if (holder == null) return
        when (val text = holder.opt("text")) {
            is JSONObject -> holder.put("text", text.toString())
            is JSONArray -> holder.put("text", text.toString())
        }
    }

    private fun withoutNulls(value: Any, member: String?): Any = when (value) {
        is JSONObject -> JSONObject().apply {
            for (key in value.keys()) {
                if (value.isNull(key)) {
                    if (member == "timings" && key in TIMINGS_WITHOUT_A_VALUE) put(key, -1)
                } else {
                    put(key, withoutNulls(value.get(key), key))
                }
            }
        }
        is JSONArray -> JSONArray().apply {
            for (index in 0 until value.length()) put(withoutNulls(value.get(index), member))
        }
        else -> value
    }

    private fun hasHeader(response: JSONObject, name: String): Boolean {
        val headers = response.optJSONArray("headers") ?: return false
        return (0 until headers.length()).any { index ->
            headers.optJSONObject(index)?.optString("name")?.equals(name, ignoreCase = true) == true
        }
    }

    /**
     * The entry of a network row that holds no request details, as a writer of an earlier version
     * could leave behind. HAR 1.2 needs a request and a response for every entry, so this one
     * says only what the row says: that a request of the app began, and that it has no answer.
     */
    private fun entryWithoutDetails(attempt: ReportAttempt): JSONObject {
        val url = attempt.row.meta?.optString(DevinHttpFlagsApi.KEY_URL).orEmpty()
        return JSONObject().apply {
            put("startedDateTime", formatIso(attempt.startedAtUtcMs))
            put("time", -1)
            put("request", JSONObject().apply {
                put("method", "")
                put("url", url)
                put("httpVersion", "")
                put("cookies", JSONArray())
                put("headers", JSONArray())
                put("queryString", JSONArray())
                put("headersSize", -1)
                put("bodySize", 0)
                put("comment", "The row of this request holds no details of it")
            })
            put("response", noResponse(pending = attempt.state == STATE_PENDING))
            put("cache", JSONObject())
            put("timings", JSONObject().put("send", -1).put("wait", -1).put("receive", -1))
        }
    }

    private fun noResponse(pending: Boolean): JSONObject = JSONObject().apply {
        put("status", 0)
        put("statusText", "")
        put("httpVersion", "")
        put("cookies", JSONArray())
        put("headers", JSONArray())
        put("content", JSONObject().apply {
            put("size", 0)
            put("mimeType", "")
        })
        put("redirectURL", "")
        put("headersSize", -1)
        put("bodySize", 0)
        put(
            "comment",
            if (pending) "No response yet when the report was built" else "No response: the request failed. The reason is in _error on the entry",
        )
    }

    /**
     * The response of a request that was answered after the screen capture stopped. The tester
     * did not see it, so only its status is kept, with the neutral values that HAR 1.2 asks for
     * in place of everything else: a reason phrase, headers, the type or the body of the content
     * are all left out, whatever they were.
     */
    private fun statusOnlyResponse(response: JSONObject?): JSONObject = JSONObject().apply {
        put("status", response?.optInt("status") ?: 0)
        put("statusText", "")
        put("httpVersion", "")
        put("cookies", JSONArray())
        put("headers", JSONArray())
        put("content", JSONObject().apply {
            put("size", 0)
            put("mimeType", "")
            put("comment", "Left out: the response arrived after the screen capture stopped")
        })
        put("redirectURL", "")
        put("headersSize", -1)
        put("bodySize", -1)
        put("comment", "The response arrived after the screen capture stopped. Only the status and the duration are kept.")
    }

    // --- Publishing ---

    /**
     * Reads both files back, then writes them next to their targets and moves them into place. A
     * reader never sees half a file, and the report, which marks the session as reported, is the
     * last file to appear.
     */
    private fun publish(sessionId: String, reportText: String, harText: String, attemptCount: Int) {
        val report = JSONObject(reportText)
        val har = JSONObject(harText)
        val requests = report.optJSONArray("requests")
        val entries = har.optJSONObject("log")?.optJSONArray("entries")
        if (requests == null || entries == null || requests.length() != attemptCount || entries.length() != attemptCount) {
            throw JSONException("The report and the HAR do not hold the same requests")
        }
        if (SessionReportSummary.parse(report) == null) throw JSONException("The report cannot be read back")
        val reportFile = store.reportFile(sessionId)
        val harFile = store.harFile(sessionId)
        val folder = folderOf(reportFile)
        val hadExistingReport = reportFile.exists()
        val temporaryReport = File(folder, reportFile.name + ".tmp")
        val temporaryHar = File(folder, harFile.name + ".tmp")
        try {
            temporaryHar.writeText(harText)
            temporaryReport.writeText(reportText)
        } catch (exception: Exception) {
            temporaryHar.delete()
            temporaryReport.delete()
            throw exception
        }
        if (!temporaryHar.renameTo(harFile)) {
            temporaryHar.delete()
            temporaryReport.delete()
            throw IllegalStateException("Cannot write ${harFile.path}")
        }
        if (!temporaryReport.renameTo(reportFile)) {
            temporaryReport.delete()
            if (!hadExistingReport) harFile.delete()
            throw IllegalStateException("Cannot write ${reportFile.path}")
        }
    }

    // --- Times ---

    private val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
        isLenient = false
    }

    private fun parseIsoMs(text: String): Long? = try {
        isoFormat.parse(text)?.time
    } catch (exception: Exception) {
        null
    }

    private fun formatIso(utcMs: Long): String = isoFormat.format(java.util.Date(utcMs))

    private fun JSONObject.optLongOrNull(key: String): Long? = if (isNull(key)) null else optLong(key)

    /** Written next to the target first and moved into place, so a reader never sees half a file. */
    private fun writeAtomically(target: File, text: String) {
        val temporary = File(folderOf(target), target.name + ".tmp")
        temporary.writeText(text)
        if (!temporary.renameTo(target)) {
            temporary.delete()
            throw IllegalStateException("Cannot write ${target.path}")
        }
    }

    /**
     * The folder of [file], made when it is missing. A session's folder exists once its record is
     * saved; it is made here as well, so that a folder that went missing costs one failed report
     * rather than every later one.
     */
    private fun folderOf(file: File): File {
        val folder = file.parentFile ?: throw IllegalStateException("File ${file.path} has no parent folder")
        if (!folder.exists() && !folder.mkdirs()) throw IllegalStateException("Cannot create session folder ${folder.path}")
        return folder
    }

    /** The log store could not be read. The report is not built, rather than built as if nothing happened. */
    internal class LogReadException(message: String) : IllegalStateException(message)

    companion object {
        private const val TAG = "DevinSessionReport"

        private const val REPORT_FORMAT = "devin_session_report"

        /**
         * How long the report waits after the capture stopped before it reads the log store. Lines
         * the app logged before the stop can still be on their way to Devin during this time.
         */
        const val BUILD_DELAY_AFTER_STOP_MS = 5_000L

        /** How far outside the window lines are read, so that they can be counted. */
        private const val EVENT_MARGIN_MS = 10_000L

        /** How far before the first frame a request may have started and still be looked at. */
        private const val REQUEST_LOOKBACK_MS = 60L * 60L * 1_000L

        /**
         * A finished request normally reaches Devin a few milliseconds after its stored duration
         * ends. When the row arrives later than this, its body kept arriving after the response
         * headers and the stored duration does not cover the whole request.
         */
        private const val END_TOLERANCE_MS = 500L

        private const val VIDEO_FILE = "screen.mp4"
        private const val VIDEO_UNREADABLE_DETAIL = "The video file could not be read, so it was removed. The report covers the log lines of the recording."
        internal const val INCONCLUSIVE_VIDEO_EXPORT_MESSAGE = "The video of this session could not be fully checked yet. Its file is kept; try again in a moment."

        /** Evaluates a video file with an injected tri-state checker, legacy boolean checker, or the real Android extractor. */
        fun evaluateVideo(
            file: File,
            expectedSizeBytes: Long,
            expectedFrameCount: Int,
            booleanValidator: ((File, Long, Int) -> Boolean)?,
            outcomeValidator: ((File, Long, Int) -> VideoValidationResult)?,
        ): VideoValidationResult {
            outcomeValidator?.let { validator ->
                return try {
                    validator(file, expectedSizeBytes, expectedFrameCount)
                } catch (oom: OutOfMemoryError) {
                    VideoValidationResult.Inconclusive("Video checker ran out of memory.")
                } catch (exception: Exception) {
                    VideoValidationResult.Inconclusive("Video checker failed temporarily: ${exception.message}")
                }
            }
            booleanValidator?.let { validator ->
                return try {
                    if (validator(file, expectedSizeBytes, expectedFrameCount)) {
                        VideoValidationResult.Valid
                    } else {
                        VideoValidationResult.Invalid("Video failed the injected readability check.")
                    }
                } catch (oom: OutOfMemoryError) {
                    VideoValidationResult.Inconclusive("Video checker ran out of memory.")
                } catch (exception: Exception) {
                    VideoValidationResult.Inconclusive("Video checker failed temporarily: ${exception.message}")
                }
            }
            return VideoValidation.validate(file, expectedSizeBytes, expectedFrameCount)
        }
        private const val HAR_FILE = "network.har"
        private const val REPORT_FILE = "report.json"
        private val ZIP_CONTENT = setOf(HAR_FILE, REPORT_FILE)
        private val HAR_COMMENT_REGEX = Regex("^Devin session ([^,]+), row (-?\\d+):\\s*([A-Za-z0-9_]+)")

        private fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        /** The timings of a HAR entry. One that does not apply to the request is -1, not absent. */
        private val TIMINGS_WITHOUT_A_VALUE = setOf("blocked", "dns", "connect", "ssl", "send", "wait", "receive")

        internal const val STATE_FINISHED = "finished"
        internal const val STATE_ERROR = "network_error"
        internal const val STATE_PENDING = "pending"

        internal const val FLAG_PENDING = "no_response_yet"
        private const val FLAG_CROSSED_START = "started_before_first_frame"
        internal const val FLAG_CROSSED_STOP = "answered_after_stop"
        private const val FLAG_TIME_FROM_ROW_DATE = "time_from_row_date"
        private const val FLAG_END_FROM_ROW_DATE = "end_from_row_date"

        private const val GAP_LINES_STILL_IN_TRANSIT = "LINES_STILL_IN_TRANSIT"
        private const val GAP_CAPTURE_STOP_ESTIMATED = "CAPTURE_STOP_ESTIMATED"
        private const val GAP_FIRST_FRAME_TIME_FROM_ENCODER_OUTPUT = "FIRST_FRAME_TIME_FROM_ENCODER_OUTPUT"
        private const val GAP_REQUESTS_PENDING = "REQUESTS_PENDING"
        private const val GAP_RESPONSE_AFTER_STOP_REDUCED = "RESPONSE_AFTER_STOP_REDUCED"
        private const val GAP_REQUEST_TIME_FROM_ROW_DATE = "REQUEST_TIME_FROM_ROW_DATE"
        private const val GAP_REQUEST_END_FROM_ROW_DATE = "REQUEST_END_FROM_ROW_DATE"
        private const val GAP_REQUESTS_FROM_AN_EARLIER_APP_RUN = "REQUESTS_FROM_AN_EARLIER_APP_RUN"
        private const val GAP_REQUESTS_NOT_ATTRIBUTED = "REQUESTS_NOT_ATTRIBUTED"
        private const val GAP_ROWS_OF_OTHER_APPS_NOT_INCLUDED = "ROWS_OF_OTHER_APPS_NOT_INCLUDED"
        private const val GAP_ROWS_OF_OTHER_APPS_NOT_COUNTED = "ROWS_OF_OTHER_APPS_NOT_COUNTED"
        private const val GAP_HOST_BUILD_LABEL_UNKNOWN = "HOST_BUILD_LABEL_UNKNOWN"
        private const val GAP_HOST_RUN_ID_UNKNOWN = "HOST_RUN_ID_UNKNOWN"

        private val GAP_EXPLANATIONS = mapOf(
            GAP_LINES_STILL_IN_TRANSIT to "Lines the app logged before the screen capture stopped can still be on their way to Devin when the report is built. " +
                "The report waits ${BUILD_DELAY_AFTER_STOP_MS / 1_000} seconds for them; one that arrives later is missing.",
            GAP_CAPTURE_STOP_ESTIMATED to "Devin was stopped before the capture ended, so the end of the window is estimated. Lines logged after the last frame may be missing.",
            GAP_FIRST_FRAME_TIME_FROM_ENCODER_OUTPUT to "The start of the window is the moment the encoder gave the first frame out, not the moment the frame was presented, because the two clocks of the recording do not agree or were not kept. It is a little later than the video starts, so the offsets of this report may be short by that much.",
            GAP_REQUESTS_PENDING to "These requests had no response when the report was built. Their end is unknown.",
            GAP_RESPONSE_AFTER_STOP_REDUCED to "These requests were answered when the screen capture had stopped or was stopping. The HAR keeps only their status and duration.",
            GAP_REQUEST_TIME_FROM_ROW_DATE to "At least one request has no start time of its own in its row, so the time the app wrote the row is used instead.",
            GAP_REQUEST_END_FROM_ROW_DATE to "At least one request has no usable stored duration: it failed, or its body arrived more than half a second after its response headers. " +
                "The end of such a request is estimated as the time the app last wrote its row, which is later than its true end.",
            GAP_REQUESTS_FROM_AN_EARLIER_APP_RUN to "These requests were started before the app's current run began and never got a response: an earlier run of the app left them open. They are counted and not listed.",
            GAP_REQUESTS_NOT_ATTRIBUTED to "These requests were already open at the first frame and still have no response, and the app wrote no line that tells when its current run began, " +
                "so the report cannot tell whether they belong to this run. They are counted and not listed.",
            GAP_ROWS_OF_OTHER_APPS_NOT_INCLUDED to "Other apps wrote this many lines in the same time. None of them is in this report.",
            GAP_ROWS_OF_OTHER_APPS_NOT_COUNTED to "The lines other apps wrote in the same time could not be counted.",
            GAP_HOST_BUILD_LABEL_UNKNOWN to "The installed app declares no build label in its manifest, as an older build does not, so the report does not know which build of the app was recorded; it holds the version of the installed package instead.",
            GAP_HOST_RUN_ID_UNKNOWN to "The session was started from Devin, so the report has no identifier of the app run that was recorded.",
        )

        private fun zipFileName(sessionId: String) = "devin-session-${sessionId.take(8)}.zip"

        /**
         * The stored `time` of a request ends when its response headers arrived. When its body kept arriving,
         * the whole request is longer, and that is the time a reader of the HAR looks at. The wait for the
         * headers stays as it was stored; the body gets the rest.
         */
        internal fun coverWholeRequest(entry: JSONObject, totalMs: Long) {
            val timings = entry.optJSONObject("timings") ?: return
            val waitMs = timings.optLong("wait", -1L)
            // A failed request has no wait time, and a request whose body came at once is already whole.
            if (waitMs < 0 || totalMs <= waitMs) return
            timings.put("receive", totalMs - waitMs)
            entry.put("time", totalMs)
        }
    }
}

/** A session cannot be shared: a file of it is missing or cannot be read. [message] names the file. */
class SessionExportException(message: String) : IllegalStateException(message)

/** What Devin's screen shows of a report before the tester shares it. */
data class SessionReportSummary(
    /** S, the first frame. */
    val windowStartUtcMs: Long,
    /** E, the moment the capture stopped. */
    val windowEndUtcMs: Long,
    val stopIsEstimated: Boolean,
    val eventsInWindow: Int,
    val requestsIncluded: Int,
    val requestsWithoutResponse: Int,
    val requestsCrossingAnEdge: Int,
    /** Requests still open that an earlier run of the app left behind, or that could not be attributed to a run. */
    val unattributedRequests: Int,
    val rowsOfOtherApps: Int,
    val gapExplanations: List<String>,
    val events: List<EventLine>,
    val requests: List<RequestLine>,
) {
    /** One event of the report, as a line for the review. [offsetMs] is from the first frame; negative means before it. */
    class EventLine(val offsetMs: Long, val tag: String, val value: String)

    /** One request of the report. [url] has no query string, so nothing in it shows on Devin's screen. */
    class RequestLine(val offsetStartMs: Long, val method: String, val url: String, val outcome: String)

    companion object {
        fun read(reportFile: File): SessionReportSummary? {
            if (!reportFile.exists()) return null
            return try {
                parse(JSONObject(reportFile.readText()))
            } catch (exception: Exception) {
                null
            }
        }

        /** Reads the summary out of a report, or returns `null` when the report is not one it can read. */
        fun parse(json: JSONObject): SessionReportSummary? {
            val counts = json.optJSONObject("counts") ?: return null
            val time = json.optJSONObject("time") ?: return null
            val start = time.optLong("first_frame_utc_ms")
            if (start == 0L) return null
            // A report of an earlier format ends at the last frame.
            val stop = if (time.isNull("capture_stopped_at_utc_ms")) time.optLong("last_frame_utc_ms") else time.optLong("capture_stopped_at_utc_ms")
            val eventArray = json.optJSONArray("events") ?: return null
            val requestArray = json.optJSONArray("requests") ?: return null
            val pendingFromEarlierRun = counts.optInt("requests_still_open_from_an_earlier_app_run")
            return SessionReportSummary(
                windowStartUtcMs = start,
                windowEndUtcMs = stop,
                stopIsEstimated = time.optBoolean("capture_stopped_is_estimated"),
                eventsInWindow = counts.optInt("events_in_window"),
                requestsIncluded = counts.optInt("requests_included"),
                requestsWithoutResponse = counts.optInt("requests_without_response"),
                requestsCrossingAnEdge = counts.optInt("requests_started_before_first_frame") + counts.optInt("requests_answered_after_stop"),
                unattributedRequests = pendingFromEarlierRun + counts.optInt("requests_still_open_not_attributed"),
                rowsOfOtherApps = counts.optInt("rows_of_other_apps_in_the_same_time"),
                gapExplanations = json.optJSONArray("coverage_gaps")?.let { array ->
                    List(array.length()) { index -> array.optJSONObject(index)?.optString("explanation").orEmpty() }
                }.orEmpty(),
                events = List(eventArray.length()) { index ->
                    val item = eventArray.optJSONObject(index)
                    EventLine(
                        offsetMs = item?.optLong("offset_ms") ?: 0L,
                        tag = item?.optString("tag").orEmpty(),
                        value = item?.optString("value").orEmpty(),
                    )
                },
                requests = List(requestArray.length()) { index ->
                    val item = requestArray.optJSONObject(index)
                    val state = item?.optString("state").orEmpty()
                    RequestLine(
                        offsetStartMs = item?.optLong("offset_start_ms") ?: 0L,
                        method = item?.optString("method").orEmpty(),
                        url = item?.optString("url").orEmpty().substringBefore('?'),
                        outcome = if (state == SessionReportBuilder.STATE_FINISHED) item?.optInt("status")?.toString().orEmpty() else state,
                    )
                },
            )
        }
    }
}
