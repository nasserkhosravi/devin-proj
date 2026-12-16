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
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds the report of one finished session from the rows that the client app wrote to Devin's
 * log store:
 *
 * - `report.json`: the times of the session, the selected events and requests with their offsets
 *   from the first video frame, and what the report cannot tell;
 * - `network.har`: one HAR entry per selected request, as the network writer stored it;
 * - a ZIP with these two files and the video, which the tester can share.
 *
 * Events are selected by the time Devin received the row (`_date`), because a line carries no
 * other time. A line that arrives within [LATE_GRACE_MS] after the last frame is kept and marked
 * as late: it may have happened before the recording stopped. Requests are selected by their own
 * start and end times, which the network writer stores with each request. The stored duration of a
 * response ends when its headers arrived, so a response whose body arrived later ends, for the
 * report, when Devin received its row.
 *
 * Only rows of the session's client are read. The report counts how many rows other clients wrote
 * in the same time, and holds none of them.
 */
internal class SessionReportBuilder(
    private val context: Context,
    private val store: SessionStore,
    private val onBuilt: (SessionRecord) -> Unit,
) {

    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "DevinSessionReport").apply { isDaemon = true }
    }

    /** Builds the report of [sessionId] after [delayMs], to let late lines arrive, then calls [onBuilt]. */
    fun buildLater(sessionId: String, delayMs: Long) {
        executor.schedule({ buildInBackground(sessionId) }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun buildInBackground(sessionId: String) {
        try {
            val record = store.load(sessionId) ?: return
            if (!record.state.isOver || record.state == SessionState.CANCELLED) return
            build(record)
            onBuilt(record)
        } catch (exception: Exception) {
            // The session keeps its video; Devin's screen says that the report is missing.
            Log.e(TAG, "The report of session $sessionId could not be built", exception)
        }
    }

    /** Writes `report.json` and `network.har` into the session's folder. Call off the main thread. */
    @Synchronized
    fun build(record: SessionRecord): JSONObject {
        val startMs = recordingStartMs(record)
        val endMs = recordingEndMs(record)
        val events = selectEvents(record.clientPackage, startMs, endMs)
        val requests = selectRequests(record.clientPackage, startMs, endMs)
        val otherClientRows = countRowsOfOtherClients(record.clientPackage, startMs, endMs)

        val report = buildReport(record, startMs, endMs, events, requests, otherClientRows)
        writeAtomically(store.reportFile(record.sessionId), report.toString(2))
        writeAtomically(store.harFile(record.sessionId), buildHar(record, startMs, requests).toString(2))
        return report
    }

    /** Puts the report and the video of [record] in one ZIP in Devin's cache folder. Call off the main thread. */
    @Synchronized
    fun zip(record: SessionRecord): File {
        val zipFile = context.tmpFileForCache(zipFileName(record.sessionId))
        val wanted = if (record.hasVideo) ZIP_CONTENT + VIDEO_FILE else ZIP_CONTENT
        ZipOutputStream(BufferedOutputStream(zipFile.outputStream())).use { zip ->
            store.sessionDir(record.sessionId).listFiles().orEmpty()
                .filter { it.isFile && it.name in wanted }
                .sortedBy { it.name }
                .forEach { file ->
                    zip.putNextEntry(ZipEntry(file.name))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
        }
        return zipFile
    }

    /** Removes the shared copy of a session's report from the cache folder. */
    fun deleteSharedCopy(sessionId: String) {
        context.tmpFileForCache(zipFileName(sessionId)).delete()
    }

    fun summary(sessionId: String): SessionReportSummary? = SessionReportSummary.read(store.reportFile(sessionId))

    // --- Selection ---

    private class Row(val id: Long, val tag: String?, val value: String?, val date: Long, val meta: JSONObject?, val typeId: String?)

    private class SelectedRequest(
        val row: Row,
        val entry: JSONObject?,
        val state: String,
        val startedAtUtcMs: Long,
        val endedAtUtcMs: Long?,
        val classification: String,
        val flags: List<String>,
    )

    /** Every line of the client received around the recording, each with where it falls relative to the window. */
    private fun selectEvents(clientId: String, startMs: Long, endMs: Long): List<Pair<Row, String>> =
        query(
            clientId,
            "(${LogTable.COLUMN_TYPE_ID} IS NULL OR ${LogTable.COLUMN_TYPE_ID} <> ?) AND ${LogTable.COLUMN_DATE} >= ? AND ${LogTable.COLUMN_DATE} < ?",
            arrayOf(
                DevinHttpFlagsApi.TYPE_ID,
                (startMs - EXCLUDED_MARGIN_MS).toString(),
                (endMs + LATE_GRACE_MS + EXCLUDED_MARGIN_MS).toString(),
            ),
        ).map { row ->
            // Devin stores one time per line: when it received the row.
            val classification = when {
                row.date < startMs -> BEFORE_START
                row.date < endMs -> IN_WINDOW
                row.date < endMs + LATE_GRACE_MS -> LATE_UNVERIFIED
                else -> AFTER_STOP
            }
            row to classification
        }

    /** Every request of the client whose row was received from one hour before the recording on. */
    private fun selectRequests(clientId: String, startMs: Long, endMs: Long): List<SelectedRequest> =
        query(
            clientId,
            "${LogTable.COLUMN_TYPE_ID} = ? AND ${LogTable.COLUMN_DATE} >= ?",
            arrayOf(DevinHttpFlagsApi.TYPE_ID, (startMs - REQUEST_LOOKBACK_MS).toString()),
        ).map { classifyRequest(it, startMs, endMs) }

    /**
     * A request belongs to the recording when it started before the last frame and ended after
     * the first frame, or has not ended (`start < E && (end == null || end > S)`). The request's
     * own times come from its HAR entry; `_date` is only a fallback, since the writer moves it
     * each time the row is updated.
     */
    private fun classifyRequest(row: Row, startMs: Long, endMs: Long): SelectedRequest {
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

        val classification: String
        when {
            start >= endMs -> classification = AFTER_STOP
            end != null && end <= startMs -> classification = BEFORE_START
            else -> {
                classification = IN_WINDOW
                if (start < startMs) flags += FLAG_CROSSED_START
                when {
                    end == null -> flags += FLAG_PENDING
                    end > endMs -> flags += FLAG_CROSSED_STOP
                }
            }
        }
        return SelectedRequest(row, entry, state, start, end, classification, flags)
    }

    private fun countRowsOfOtherClients(clientId: String, startMs: Long, endMs: Long): Map<String, Int> {
        // A raw query of the provider is not limited to the client in its URI, so the client is a condition here.
        val selection = "${LogTable.COLUMN_CLIENT_ID} = ? AND ${LogTable.COLUMN_DATE} >= ? AND ${LogTable.COLUMN_DATE} < ?"
        val endOfWindow = (endMs + LATE_GRACE_MS).toString()
        return ClientContentProvider.getClientList(context)
            .map { it.packageId }
            .filter { it != clientId }
            .mapNotNull { other ->
                try {
                    context.contentResolver.query(
                        DevinUriHelper.getLogListUri(other, isRawQuery = true),
                        arrayOf("COUNT(*)"),
                        selection,
                        arrayOf(other, startMs.toString(), endOfWindow),
                        null,
                    )?.use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
                } catch (exception: Exception) {
                    // A client whose rows cannot be read is not counted.
                    null
                }?.let { other to it }
            }
            .toMap()
    }

    /**
     * Rows of [clientId] only. The provider takes the selection of a raw query as it is and does not
     * limit it to the client named in the URI, so the client is the first condition.
     */
    private fun query(clientId: String, selection: String, args: Array<String>): List<Row> {
        val cursor = try {
            context.contentResolver.query(
                DevinUriHelper.getLogListUri(clientId, isRawQuery = true),
                PROJECTION,
                "${LogTable.COLUMN_CLIENT_ID} = ? AND ($selection)",
                arrayOf(clientId) + args,
                "${LogTable.COLUMN_DATE} ASC",
            )
        } catch (exception: Exception) {
            Log.e(TAG, "Rows of $clientId could not be read", exception)
            null
        } ?: return emptyList()
        return cursor.use {
            val idColumn = it.getColumnIndexOrThrow(LogTable.COLUMN_ID)
            val tagColumn = it.getColumnIndexOrThrow(LogTable.COLUMN_TAG)
            val valueColumn = it.getColumnIndexOrThrow(LogTable.COLUMN_VALUE)
            val dateColumn = it.getColumnIndexOrThrow(LogTable.COLUMN_DATE)
            val metaColumn = it.getColumnIndexOrThrow(LogTable.COLUMN_META)
            val typeColumn = it.getColumnIndexOrThrow(LogTable.COLUMN_TYPE_ID)
            ArrayList<Row>(it.count).apply {
                while (it.moveToNext()) {
                    val meta = it.getStringOrNull(metaColumn)?.let { text ->
                        try {
                            JSONObject(text)
                        } catch (exception: Exception) {
                            null
                        }
                    }
                    add(
                        Row(
                            id = it.getLong(idColumn),
                            tag = it.getStringOrNull(tagColumn),
                            value = it.getStringOrNull(valueColumn),
                            date = it.getLong(dateColumn),
                            meta = meta,
                            typeId = it.getStringOrNull(typeColumn),
                        )
                    )
                }
            }
        }
    }

    // --- report.json ---

    private fun buildReport(
        record: SessionRecord,
        startMs: Long,
        endMs: Long,
        events: List<Pair<Row, String>>,
        requests: List<SelectedRequest>,
        otherClientRows: Map<String, Int>,
    ): JSONObject {
        val includedRequests = requests.filter { it.classification == IN_WINDOW }
        val lateEvents = events.count { it.second == LATE_UNVERIFIED }
        val pendingRequests = includedRequests.count { FLAG_PENDING in it.flags }
        val crossedStart = includedRequests.count { FLAG_CROSSED_START in it.flags }
        val crossedStop = includedRequests.count { FLAG_CROSSED_STOP in it.flags }
        val otherRows = otherClientRows.values.sum()

        val eventsJson = JSONArray()
        val excludedEventsJson = JSONArray()
        events.forEach { (row, classification) ->
            val item = JSONObject()
                .put("row_id", row.id)
                .put("tag", row.tag)
                .put("received_at_utc_ms", row.date)
                .put("offset_ms", row.date - startMs)
            if (classification == IN_WINDOW || classification == LATE_UNVERIFIED) {
                item.put("value", row.value)
                row.meta?.let { item.put("meta", it) }
                item.put("classification", classification)
                eventsJson.put(item)
            } else {
                // Left out of the report, so only what is needed to check the window is kept.
                item.put("reason", classification)
                excludedEventsJson.put(item)
            }
        }

        val requestsJson = JSONArray()
        val excludedRequestsJson = JSONArray()
        requests.forEach { request ->
            val item = requestJson(request, startMs)
            if (request.classification == IN_WINDOW) requestsJson.put(item) else excludedRequestsJson.put(item)
        }

        val gaps = JSONArray()
        fun gap(code: String, count: Int? = null) {
            gaps.put(JSONObject().put("code", code).putOpt("count", count).put("explanation", GAP_EXPLANATIONS.getValue(code)))
        }
        gap(GAP_EVENT_TIME_IS_ARRIVAL)
        if (lateEvents > 0) gap(GAP_LATE_EVENTS_UNVERIFIED, lateEvents)
        if (pendingRequests > 0) gap(GAP_REQUESTS_PENDING, pendingRequests)
        if (crossedStop > 0) gap(GAP_RESPONSE_AFTER_STOP_REDUCED, crossedStop)
        if (requests.any { FLAG_TIME_FROM_ROW_DATE in it.flags }) gap(GAP_REQUEST_TIME_FROM_ROW_DATE)
        if (requests.any { FLAG_END_FROM_ROW_DATE in it.flags }) gap(GAP_REQUEST_END_FROM_ROW_DATE)
        if (otherRows > 0) gap(GAP_ROWS_OF_OTHER_APPS_NOT_INCLUDED, otherRows)
        if (record.state == SessionState.INCOMPLETE) gap(GAP_SESSION_INCOMPLETE)
        if (!record.hasVideo) gap(GAP_NO_VIDEO)

        return JSONObject().apply {
            put("format", REPORT_FORMAT)
            put("format_version", 1)
            put("generated_at_utc_ms", System.currentTimeMillis())
            put("session", record.toJson())
            put("client", JSONObject().apply {
                put("package", record.clientPackage)
                put("version_name", record.hostVersionName)
                put("version_code", record.hostVersionCode)
                put("build_label", record.hostBuildLabel)
                put("sdk_version", record.sdkVersion)
            })
            put("devin", JSONObject().apply {
                put("app_version", BuildConfig.VERSION_NAME)
                put("protocol_version", SessionContract.PROTOCOL_VERSION)
            })
            put("files", JSONObject().apply {
                put("video", if (record.hasVideo) VIDEO_FILE else JSONObject.NULL)
                put("har", HAR_FILE)
                put("report", REPORT_FILE)
            })
            put("time", JSONObject().apply {
                put("requested_at_utc_ms", record.requestedAtUtcMs)
                put("recording_started_at_utc_ms", record.recordingStartedAtUtcMs)
                put("first_frame_utc_ms", startMs)
                put("last_frame_utc_ms", endMs)
                put("stop_requested_at_utc_ms", record.stopRequestedAtUtcMs)
                put("video_duration_ms", record.videoDurationMs)
                put("late_grace_ms", LATE_GRACE_MS)
                put("event_window_rule", "A line is in the report when Devin received it from first_frame_utc_ms up to last_frame_utc_ms + late_grace_ms. Devin stores no other time for a line, so a line's offset is an estimate.")
                put("request_window_rule", "A request is in the report when it started before last_frame_utc_ms and ended after first_frame_utc_ms, or has not ended. Its times are its own, as the network writer stored them.")
                put("accuracy", JSONObject().apply {
                    put("first_and_last_frame", "Estimated from the wall clock and the time at which the encoder delivered each frame.")
                    put("events", "Estimated: the time Devin received the line, which is later than the moment the app logged it.")
                    put("requests", "The start and the wait for the response headers are measured by the app that made the request. A response whose body arrived after its headers ends, for this report, when Devin received its row.")
                })
            })
            put("events", eventsJson)
            put("events_not_included", excludedEventsJson)
            put("requests", requestsJson)
            put("requests_not_included", excludedRequestsJson)
            put("rows_of_other_apps", JSONObject().apply {
                put("in_the_same_time", JSONObject(otherClientRows.mapValues { it.value as Any? }))
                put("included_in_this_report", 0)
            })
            put("coverage_gaps", gaps)
            put("counts", JSONObject().apply {
                put("events_in_window", events.count { it.second == IN_WINDOW })
                put("events_arrived_after_last_frame", lateEvents)
                put("events_before_first_frame", events.count { it.second == BEFORE_START })
                put("events_after_the_grace", events.count { it.second == AFTER_STOP })
                put("requests_included", includedRequests.size)
                put("requests_without_response", pendingRequests)
                put("requests_started_before_first_frame", crossedStart)
                put("requests_answered_after_last_frame", crossedStop)
                put("requests_before_first_frame", requests.count { it.classification == BEFORE_START })
                put("requests_started_after_last_frame", requests.count { it.classification == AFTER_STOP })
                put("rows_of_other_apps_in_the_same_time", otherRows)
            })
            put("contains_raw_data", true)
            put("contains_raw_data_note", "The report holds the app's own log lines and request details, including any credentials the app sent or logged. Use test accounts only.")
        }
    }

    private fun requestJson(request: SelectedRequest, startMs: Long): JSONObject {
        val response = request.entry?.optJSONObject("response")
        val requestPart = request.entry?.optJSONObject("request")
        val meta = request.row.meta
        return JSONObject().apply {
            put("row_id", request.row.id)
            put("method", requestPart?.optString("method"))
            put("url", meta?.optString(DevinHttpFlagsApi.KEY_URL) ?: requestPart?.optString("url"))
            put("state", request.state)
            response?.let { put("status", it.optInt("status")) }
            put("started_at_utc_ms", request.startedAtUtcMs)
            putOpt("ended_at_utc_ms", request.endedAtUtcMs)
            put("offset_start_ms", request.startedAtUtcMs - startMs)
            putOpt("offset_end_ms", request.endedAtUtcMs?.minus(startMs))
            put("classification", request.classification)
            put("flags", JSONArray(request.flags))
            put("response_in_har", when {
                FLAG_CROSSED_STOP in request.flags -> "status_and_duration_only"
                request.state == STATE_PENDING -> "none"
                else -> "full"
            })
            meta?.optString(DevinHttpFlagsApi.KEY_SUMMERY_OF_ERROR)?.takeIf { it.isNotEmpty() }?.let { put("error_summary", it) }
        }
    }

    // --- network.har ---

    private fun buildHar(record: SessionRecord, startMs: Long, requests: List<SelectedRequest>): JSONObject {
        val pageId = "session_${record.sessionId}"
        val entries = JSONArray()
        requests.filter { it.classification == IN_WINDOW }.forEach { request ->
            val entry = request.entry?.let { JSONObject(it.toString()) } ?: return@forEach
            entry.put("pageref", pageId)
            if (FLAG_CROSSED_STOP in request.flags) {
                // The response arrived after the recording stopped, so it is not what the tester saw.
                entry.put("response", statusOnlyResponse(entry.optJSONObject("response")))
            } else if (entry.isNull("response")) {
                // HAR 1.2 requires a response object. Status 0 stands for none.
                entry.put("response", noResponse(pending = request.state == STATE_PENDING))
            }
            request.row.meta?.optString(DevinHttpFlagsApi.KEY_SUMMERY_OF_ERROR)?.takeIf { it.isNotEmpty() }?.let { entry.put("_error", it) }
            request.endedAtUtcMs?.takeIf { FLAG_END_FROM_ROW_DATE in request.flags }?.let { end ->
                // HAR has no field for an estimated end, so this is a Devin field on the entry.
                val totalMs = end - request.startedAtUtcMs
                entry.put("_time_total_estimated_ms", totalMs)
                coverWholeRequest(entry, totalMs)
            }
            entry.put(
                "comment",
                "Devin session ${record.sessionId}, row ${request.row.id}: ${request.state}" +
                    request.flags.joinToString("") { ", $it" },
            )
            entries.put(entry)
        }
        val page = JSONObject().apply {
            put("startedDateTime", formatIso(startMs))
            put("id", pageId)
            put("title", "QA session of ${record.clientPackage}")
            put("pageTimings", JSONObject().put("onContentLoad", -1).put("onLoad", -1))
            put("comment", "The recording, from the first to the last video frame")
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

    private fun statusOnlyResponse(response: JSONObject?): JSONObject = JSONObject().apply {
        put("status", response?.optInt("status") ?: 0)
        put("statusText", response?.optString("statusText") ?: "")
        put("httpVersion", response?.optString("httpVersion") ?: "")
        put("cookies", JSONArray())
        put("headers", JSONArray())
        put("content", JSONObject().apply {
            put("size", 0)
            put("mimeType", response?.optJSONObject("content")?.optString("mimeType") ?: "")
            put("comment", "Left out: the response arrived after the recording stopped")
        })
        put("redirectURL", "")
        put("headersSize", -1)
        put("bodySize", -1)
        put("comment", "The response arrived after the recording stopped. Only the status and the duration are kept.")
    }

    // --- Times ---

    /** S: the first usable frame, on the wall clock. */
    private fun recordingStartMs(record: SessionRecord): Long =
        record.firstFramePtsUs?.let { record.frameUtcMs(it) }
            ?: record.firstFrameUtcMs
            ?: record.recordingStartedAtUtcMs
            ?: record.stopRequestedAtUtcMs
            ?: record.requestedAtUtcMs

    /** E: the last frame, the moment the recording stopped having anything to show. */
    private fun recordingEndMs(record: SessionRecord): Long =
        record.lastFramePtsUs?.let { record.frameUtcMs(it) }
            ?: record.lastFrameUtcMs
            ?: record.stopRequestedAtUtcMs
            ?: record.recordingStartedAtUtcMs
            ?: record.requestedAtUtcMs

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

    /** Written next to the target first and moved into place, so a reader never sees half a file. */
    private fun writeAtomically(target: File, text: String) {
        val temporary = File(target.parentFile, target.name + ".tmp")
        temporary.writeText(text)
        if (!temporary.renameTo(target)) {
            temporary.delete()
            throw IllegalStateException("Cannot write ${target.path}")
        }
    }

    companion object {
        private const val TAG = "DevinSessionReport"

        private const val REPORT_FORMAT = "devin_session_report"

        /** How long after the last frame a line may still arrive and be part of the report. */
        const val LATE_GRACE_MS = 5_000L

        /** How far outside the window lines and requests are listed as not included. */
        private const val EXCLUDED_MARGIN_MS = 10_000L

        /** How far before the first frame a request may have started and still be looked at. */
        private const val REQUEST_LOOKBACK_MS = 60L * 60L * 1_000L

        /**
         * A finished request normally reaches Devin a few milliseconds after its stored duration
         * ends. When the row arrives later than this, its body kept arriving after the response
         * headers and the stored duration does not cover the whole request.
         */
        private const val END_TOLERANCE_MS = 500L

        private const val VIDEO_FILE = "screen.mp4"
        private const val HAR_FILE = "network.har"
        private const val REPORT_FILE = "report.json"
        private val ZIP_CONTENT = setOf(HAR_FILE, REPORT_FILE)

        private const val IN_WINDOW = "in_window"
        private const val LATE_UNVERIFIED = "arrived_after_last_frame"
        private const val BEFORE_START = "before_first_frame"
        private const val AFTER_STOP = "after_last_frame"

        private const val STATE_FINISHED = "finished"
        private const val STATE_ERROR = "network_error"
        private const val STATE_PENDING = "pending"

        private const val FLAG_PENDING = "no_response_yet"
        private const val FLAG_CROSSED_START = "started_before_first_frame"
        private const val FLAG_CROSSED_STOP = "answered_after_last_frame"
        private const val FLAG_TIME_FROM_ROW_DATE = "time_from_row_date"
        private const val FLAG_END_FROM_ROW_DATE = "end_from_row_date"

        private const val GAP_EVENT_TIME_IS_ARRIVAL = "EVENT_TIME_IS_ARRIVAL"
        private const val GAP_LATE_EVENTS_UNVERIFIED = "LATE_EVENTS_UNVERIFIED"
        private const val GAP_REQUESTS_PENDING = "REQUESTS_PENDING"
        private const val GAP_RESPONSE_AFTER_STOP_REDUCED = "RESPONSE_AFTER_STOP_REDUCED"
        private const val GAP_REQUEST_TIME_FROM_ROW_DATE = "REQUEST_TIME_FROM_ROW_DATE"
        private const val GAP_REQUEST_END_FROM_ROW_DATE = "REQUEST_END_FROM_ROW_DATE"
        private const val GAP_ROWS_OF_OTHER_APPS_NOT_INCLUDED = "ROWS_OF_OTHER_APPS_NOT_INCLUDED"
        private const val GAP_SESSION_INCOMPLETE = "SESSION_INCOMPLETE"
        private const val GAP_NO_VIDEO = "NO_VIDEO"

        private val GAP_EXPLANATIONS = mapOf(
            GAP_EVENT_TIME_IS_ARRIVAL to "A line's time is when Devin received it, not when the app logged it. The offset of every event is an estimate by that delay.",
            GAP_LATE_EVENTS_UNVERIFIED to "These lines arrived after the last frame, within the grace period. They may have been logged before the recording stopped, or after it; the report cannot tell.",
            GAP_REQUESTS_PENDING to "These requests had no response when the report was built. Their end is unknown.",
            GAP_RESPONSE_AFTER_STOP_REDUCED to "These requests were answered after the last frame. The HAR keeps only their status and duration.",
            GAP_REQUEST_TIME_FROM_ROW_DATE to "At least one request has no start time of its own in its row, so the time Devin received the row is used instead.",
            GAP_REQUEST_END_FROM_ROW_DATE to "At least one request has no usable stored duration: it failed, or its body arrived more than half a second after its response headers. The end of such a request is estimated as the time Devin received its last update, which is later than its true end.",
            GAP_ROWS_OF_OTHER_APPS_NOT_INCLUDED to "Other apps wrote this many lines in the same time. None of them is in this report.",
            GAP_SESSION_INCOMPLETE to "The recording did not end the way the tester asked. The video may be shorter than expected.",
            GAP_NO_VIDEO to "This session has no playable video.",
        )

        private val PROJECTION = arrayOf(
            LogTable.COLUMN_ID,
            LogTable.COLUMN_TAG,
            LogTable.COLUMN_VALUE,
            LogTable.COLUMN_DATE,
            LogTable.COLUMN_META,
            LogTable.COLUMN_TYPE_ID,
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

/** What Devin's screen shows of a report before the tester shares it. */
data class SessionReportSummary(
    val windowStartUtcMs: Long,
    val windowEndUtcMs: Long,
    val eventsInWindow: Int,
    val eventsArrivedAfterLastFrame: Int,
    val requestsIncluded: Int,
    val requestsWithoutResponse: Int,
    val requestsCrossingAnEdge: Int,
    val rowsOfOtherApps: Int,
    val incomplete: Boolean,
    val gapExplanations: List<String>,
    val events: List<EventLine>,
    val requests: List<RequestLine>,
) {
    /** One event of the report, as a line for the review. [offsetMs] is from the first frame; negative means before it. */
    class EventLine(val offsetMs: Long, val tag: String, val value: String, val late: Boolean)

    /** One request of the report. [url] has no query string, so nothing in it shows on Devin's screen. */
    class RequestLine(val offsetStartMs: Long, val method: String, val url: String, val outcome: String)

    companion object {
        fun read(reportFile: File): SessionReportSummary? {
            if (!reportFile.exists()) return null
            return try {
                val json = JSONObject(reportFile.readText())
                val counts = json.optJSONObject("counts") ?: return null
                val time = json.optJSONObject("time")
                val eventArray = json.optJSONArray("events")
                val requestArray = json.optJSONArray("requests")
                SessionReportSummary(
                    windowStartUtcMs = time?.optLong("first_frame_utc_ms") ?: 0L,
                    windowEndUtcMs = time?.optLong("last_frame_utc_ms") ?: 0L,
                    eventsInWindow = counts.optInt("events_in_window"),
                    eventsArrivedAfterLastFrame = counts.optInt("events_arrived_after_last_frame"),
                    requestsIncluded = counts.optInt("requests_included"),
                    requestsWithoutResponse = counts.optInt("requests_without_response"),
                    requestsCrossingAnEdge = counts.optInt("requests_started_before_first_frame") + counts.optInt("requests_answered_after_last_frame"),
                    rowsOfOtherApps = counts.optInt("rows_of_other_apps_in_the_same_time"),
                    incomplete = json.optJSONObject("session")?.optString("state") == SessionState.INCOMPLETE.name,
                    gapExplanations = json.optJSONArray("coverage_gaps")?.let { array ->
                        List(array.length()) { index -> array.optJSONObject(index)?.optString("explanation").orEmpty() }
                    }.orEmpty(),
                    events = eventArray?.let { array ->
                        List(array.length()) { index ->
                            val item = array.optJSONObject(index)
                            EventLine(
                                offsetMs = item?.optLong("offset_ms") ?: 0L,
                                tag = item?.optString("tag").orEmpty(),
                                value = item?.optString("value").orEmpty(),
                                late = item?.optString("classification") == "arrived_after_last_frame",
                            )
                        }
                    }.orEmpty(),
                    requests = requestArray?.let { array ->
                        List(array.length()) { index ->
                            val item = array.optJSONObject(index)
                            val state = item?.optString("state").orEmpty()
                            RequestLine(
                                offsetStartMs = item?.optLong("offset_start_ms") ?: 0L,
                                method = item?.optString("method").orEmpty(),
                                url = item?.optString("url").orEmpty().substringBefore('?'),
                                outcome = if (state == "finished") item?.optInt("status")?.toString().orEmpty() else state,
                            )
                        }
                    }.orEmpty(),
                )
            } catch (exception: Exception) {
                null
            }
        }
    }
}
