package com.khosravi.devin.present.testing

import com.khosravi.devin.present.session.ReportRow
import com.khosravi.devin.present.session.RowRead
import com.khosravi.devin.present.session.SessionLogSource
import com.khosravi.devin.read.DevinLogFlagsApi
import com.khosravi.devin.write.okhttp.read.DevinHttpFlagsApi
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The rows of one client app, as a test arranges them, in the place of Devin's log store. The
 * rules of the report are checked against it; `SessionReportStoreTest` checks the same rules
 * against the real store.
 */
internal class FakeLogSource : SessionLogSource {

    var events: List<ReportRow> = emptyList()
    var requests: List<ReportRow> = emptyList()

    /** When the app's current process began, or `null` when it wrote no line that tells. */
    var appRunStartedAtUtcMs: Long? = null

    var rowsOfOtherClients: Int? = 0

    /** When set, every read of the app's rows fails with this text, as a store that cannot be read. */
    var readError: String? = null

    /** While counted down to open, a read waits here, as a store that answers slowly. */
    @Volatile
    var heldBy: CountDownLatch? = null

    /** What was asked of the store, in order. */
    val asks = Collections.synchronizedList(ArrayList<String>())

    /** How many times the open requests were asked for, which is what notes them at the first frame. */
    val pendingAsks: Int get() = synchronized(asks) { asks.count { it.endsWith("pending true") } }

    override fun readEvents(clientPackage: String, fromUtcMs: Long, toUtcMs: Long): RowRead {
        asks += "events [$fromUtcMs, $toUtcMs)"
        holdUntilReleased()
        // A store that cannot be read is not a store with nothing in it.
        readError?.let { return RowRead.failed(it) }
        return RowRead(events.filter { it.date >= fromUtcMs && it.date < toUtcMs }, null)
    }

    override fun readAttempts(clientPackage: String, writtenSinceUtcMs: Long, alsoRowIds: List<Long>, pendingOnly: Boolean): RowRead {
        asks += "requests since $writtenSinceUtcMs also $alsoRowIds pending $pendingOnly"
        holdUntilReleased()
        readError?.let { return RowRead.failed(it) }
        val rows = requests.filter { it.date >= writtenSinceUtcMs || it.id in alsoRowIds }
        // The writer keeps the state of a request in its row; a request with no answer is still open.
        return RowRead(if (pendingOnly) rows.filter { it.isPending } else rows, null)
    }

    override fun readAppRunStartedAtUtcMs(clientPackage: String): Long? {
        // A store that cannot be read throws, as a locked database does, also for a note.
        readError?.let { throw IllegalStateException(it) }
        return appRunStartedAtUtcMs
    }

    override fun countRowsOfOtherClients(clientPackage: String, fromUtcMs: Long, toUtcMs: Long): Int? {
        readError?.let { throw IllegalStateException(it) }
        return rowsOfOtherClients
    }

    /**
     * Waits while a test holds the store. A test lets go in time; going on is the same as
     * answering. The bound only keeps a test that forgets to let go from hanging the build: it
     * is far longer than any test, so that a machine under load cannot let go by waiting.
     */
    private fun holdUntilReleased() {
        heldBy?.await(60, TimeUnit.SECONDS)
    }
}

private val ReportRow.isPending: Boolean
    get() = meta?.optInt(DevinHttpFlagsApi.KEY_STATUS_TYPE) == DevinLogFlagsApi.IN_PROGRESS

/** Rows of a client app in the shape its own writer stores them. */
internal object SessionRows {

    /** A line the app logged at [utcMs]. */
    fun event(id: Long, utcMs: Long, tag: String = "tag", value: String = "line $id"): ReportRow =
        ReportRow(id, tag, value, utcMs, meta = null, typeId = null)

    /**
     * A network request of the app, as its network writer stores it. [endedAtUtcMs] is `null`
     * while there is no response. A failed request ended, but has no response in its entry.
     * [writtenAtUtcMs] is when the app last wrote the row, which is when the response came unless
     * its body kept arriving after the response headers.
     */
    fun request(
        id: Long,
        startedAtUtcMs: Long,
        endedAtUtcMs: Long?,
        failed: Boolean = false,
        writtenAtUtcMs: Long? = null,
        url: String = "https://cab.snapp.passenger/api/request/$id",
        errorText: String? = null,
        status: Int = 200,
        /** The entry as a real network writer stored it, in place of the simple one built here. */
        storedEntry: JSONObject? = null,
    ): ReportRow {
        val durationMs = endedAtUtcMs?.let { it - startedAtUtcMs } ?: -1L
        val entry = storedEntry ?: JSONObject()
            .put("startedDateTime", iso(startedAtUtcMs))
            .put("time", durationMs)
            .put("request", JSONObject().put("method", "GET").put("url", JSONObject.quote(url)).put("headers", JSONArray()))
            .put("timings", JSONObject().put("send", 0).put("wait", durationMs).put("receive", 0))
        if (storedEntry == null && endedAtUtcMs != null && !failed) {
            entry.put("response", JSONObject().put("status", status).put("statusText", "OK").put("headers", JSONArray()))
        }
        val state = when {
            endedAtUtcMs == null -> DevinLogFlagsApi.IN_PROGRESS
            failed -> DevinLogFlagsApi.ERROR
            else -> DevinLogFlagsApi.FINISHED
        }
        val meta = JSONObject()
            .put(DevinHttpFlagsApi.KEY_URL, url)
            .put(DevinHttpFlagsApi.KEY_STATUS_TYPE, state)
            .put(DevinHttpFlagsApi.KEY_HAR, JSONObject().put("log", JSONObject().put("entries", JSONArray().put(entry))))
            .put(DevinHttpFlagsApi.KEY_SUMMERY_OF_ERROR, errorText)
        return ReportRow(id, "okhttp", "", writtenAtUtcMs ?: endedAtUtcMs ?: startedAtUtcMs, meta, DevinHttpFlagsApi.TYPE_ID)
    }

    private val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    private fun iso(utcMs: Long): String = isoFormat.format(Date(utcMs))
}
