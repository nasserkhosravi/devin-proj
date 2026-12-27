package com.khosravi.devin.present.session

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.khosravi.devin.present.testing.FakeLogSource
import com.khosravi.devin.present.testing.SessionFixture.CAPTURE_STOPPED_AT_UTC_MS
import com.khosravi.devin.present.testing.SessionFixture.FIRST_FRAME_UTC_MS
import com.khosravi.devin.present.testing.SessionFixture.at
import com.khosravi.devin.present.testing.SessionFixture.await
import com.khosravi.devin.present.testing.SessionFixture.recorded
import com.khosravi.devin.present.testing.SessionRows
import com.khosravi.devin.present.testing.SessionRows.event
import com.khosravi.devin.present.testing.SessionRows.request
import com.khosravi.devin.write.okhttp.read.DevinHttpFlagsApi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipFile

/**
 * What the report of a finished session holds, for the rows a test arranges.
 *
 * The window runs from S, the first frame, to E, the moment the screen capture stopped. In the
 * main example S is ten seconds after the recording started and E is twenty seconds after S.
 */
@RunWith(RobolectricTestRunner::class)
class SessionReportTest {

    private lateinit var app: Application
    private lateinit var store: SessionStore
    private lateinit var source: FakeLogSource
    private lateinit var builder: SessionReportBuilder
    private val built = ArrayList<String>()
    private val failures = ArrayList<String>()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        store = SessionStore(app.filesDir.resolve("sessions"))
        source = FakeLogSource()
        builder = SessionReportBuilder(
            app,
            store,
            { built += it },
            { _, error -> failures += error },
            source,
            videoValidator = { file, _, _ -> file.isFile && file.length() > 0L },
        )
    }

    @Test
    fun `the window runs from the first frame to the moment the screen capture stopped`() {
        // The app began a new run at 7 s. An earlier run of it left a request open at 5 s.
        source.appRunStartedAtUtcMs = at(7)
        source.rowsOfOtherClients = 1
        source.events = listOf(
            event(1, at(9)), // before the first frame
            event(2, at(10)), // the first frame
            event(3, at(25)), // after the last frame, which is at 20 s, and before the stop
            event(4, at(29)), // the app logged it a second before the stop; Devin received it at 31 s
            event(5, at(30)), // at the stop
        )
        source.requests = listOf(
            request(101, at(8), at(12)), // open when the first frame came
            request(102, at(29), at(35)), // answered after the stop
            request(103, at(20), null), // still open
            request(103, at(20), null), // the same row, returned twice
            request(104, at(5), null), // left open by the earlier run
            request(105, at(2), at(10)), // ended at the first frame
            request(106, at(30), at(32)), // started at the stop
            request( // failed before the window
                107,
                at(3),
                at(5),
                failed = true,
                url = "https://example.invalid/unrelated",
                errorText = "secret-token-of-a-request-outside-the-window",
            ),
        )

        val report = builder.build(recorded())

        // A line is placed at the moment the app logged it. One logged at E or later is out,
        // and one logged long after the last frame but before E is in.
        assertEquals(listOf(2L, 3L, 4L), report.rowIds("events"))
        assertEquals(listOf(0L, 15_000L, 19_000L), report.objects("events").map { it.getLong("offset_ms") })
        assertEquals(3, report.getInt("counts", "events_in_window"))
        assertEquals(1, report.getInt("not_included", "events_before_first_frame"))
        assertEquals(1, report.getInt("not_included", "events_at_or_after_stop"))

        // One row is one request, however many times the store returns it, in the order they began.
        assertEquals(listOf(101L, 103L, 102L), report.rowIds("requests"))
        val requests = report.objects("requests").associateBy { it.getLong("row_id") }
        assertTrue(requests.getValue(101L).flags().contains("started_before_first_frame"))
        assertEquals(-2_000L, requests.getValue(101L).getLong("offset_start_ms"))
        assertTrue(requests.getValue(102L).flags().contains("answered_after_stop"))
        assertEquals(19_000L, requests.getValue(102L).getLong("offset_start_ms"))
        assertEquals(25_000L, requests.getValue(102L).getLong("offset_end_ms"))
        assertTrue(requests.getValue(103L).flags().contains("no_response_yet"))
        assertEquals("none", requests.getValue(103L).getString("response_in_har"))
        assertEquals(1, report.getInt("counts", "requests_started_before_first_frame"))
        assertEquals(1, report.getInt("counts", "requests_answered_after_stop"))
        assertEquals(1, report.getInt("counts", "requests_without_response"))
        // One began before the first frame and one was answered after the stop.
        assertEquals(2, builder.summary(ID)!!.requestsCrossingAnEdge)

        // A request that ended at S, or started at E, is left out everywhere but the count: here
        // the one that failed at 5 s and the one that ended at exactly the first frame.
        assertEquals(2, report.getInt("not_included", "requests_ended_at_or_before_first_frame"))
        assertEquals(1, report.getInt("not_included", "requests_started_at_or_after_stop"))
        assertEquals(1, report.getInt("not_included", "requests_still_open_from_an_earlier_app_run"))
        assertEquals(0, report.getInt("not_included", "requests_still_open_not_attributed"))

        // Only counts leave the store of what is not in the report.
        val text = report.toString() + store.harFile(ID).readText()
        assertFalse(text.contains("unrelated"))
        assertFalse(text.contains("secret-token"))
        assertFalse(text.contains("request/104"))

        assertEquals(1, report.getJSONObject("rows_of_other_apps").getInt("in_the_same_time"))
        assertEquals(0, report.getJSONObject("rows_of_other_apps").getInt("included_in_this_report"))

        val time = report.getJSONObject("time")
        assertEquals(FIRST_FRAME_UTC_MS, time.getLong("first_frame_utc_ms"))
        assertEquals(CAPTURE_STOPPED_AT_UTC_MS, time.getLong("capture_stopped_at_utc_ms"))
        assertFalse(time.getBoolean("capture_stopped_is_estimated"))
        assertEquals(SessionReportBuilder.BUILD_DELAY_AFTER_STOP_MS, time.getLong("late_delivery_wait_ms"))
        assertEquals("run-42", report.getJSONObject("client").getString("host_run_id"))
        assertEquals("DevCloudQA", report.getJSONObject("client").getString("build_label"))
        assertEquals("the request the app sent", report.getJSONObject("client").getString("metadata_source"))
    }

    @Test
    fun `a request answered after the stop keeps only its status and duration in the HAR`() {
        source.requests = listOf(request(102, at(29), at(35), status = 202))

        val report = builder.build(recorded())
        val entry = JSONObject(store.harFile(ID).readText()).getJSONObject("log").getJSONArray("entries").single()

        assertEquals(202, entry.getJSONObject("response").getInt("status"))
        assertEquals(6_000L, entry.getLong("time"))
        // Nothing of the body, which the tester did not see on screen.
        assertFalse(entry.getJSONObject("response").getJSONObject("content").has("text"))
        assertEquals(0, entry.getJSONObject("response").getJSONArray("headers").length())
        assertEquals("status_and_duration_only", report.objects("requests").single().getString("response_in_har"))
    }

    @Test
    fun `a response that came after the stop leaves nothing but its status in the report or the HAR`() {
        val stored = JSONObject()
            .put("startedDateTime", isoAt(at(29)))
            .put("time", 6_000L)
            .put("request", JSONObject().put("method", "GET").put("url", JSONObject.quote("https://cab.snapp.passenger/api/request/102")).put("headers", JSONArray()))
            .put("response", JSONObject()
                .put("status", 503)
                .put("statusText", "SENTINEL-status-text")
                .put("httpVersion", "SENTINEL-http-version")
                .put("headers", JSONArray().put(JSONObject().put("name", "Set-Cookie").put("value", "SENTINEL-header")))
                .put("content", JSONObject().put("mimeType", "SENTINEL-mime").put("text", "SENTINEL-body")))
            .put("timings", JSONObject().put("send", 0).put("wait", 6_000L).put("receive", 0))
        source.requests = listOf(request(102, at(29), at(35), storedEntry = stored, errorText = "SENTINEL-error-summary"))

        val report = builder.build(recorded())
        val harText = store.harFile(ID).readText()
        val entry = JSONObject(harText).getJSONObject("log").getJSONArray("entries").single()
        val request = report.objects("requests").single()

        // Status and duration are kept: the tester saw the request, and when it was answered.
        assertEquals(503, entry.getJSONObject("response").getInt("status"))
        assertEquals(6_000L, entry.getLong("time"))
        assertEquals("status_and_duration_only", request.getString("response_in_har"))
        // The request itself is kept, since the app made it while the screen was captured.
        assertEquals("GET", entry.getJSONObject("request").getString("method"))
        assertEquals(1, report.getJSONArray("requests").length())
        assertEquals(1, report.getInt("counts", "requests_answered_after_stop"))
        assertFalse(report.has("error_summary"))
        assertFalse(entry.has("_error"))
        // Nothing else of a response that came after the stop leaves Devin, under any member.
        assertFalse("A value of the late response is in the report", report.toString().contains("SENTINEL-"))
        assertFalse("A value of the late response is in the HAR", harText.contains("SENTINEL-"))
    }

    @Test
    fun `a request that failed after the stop keeps its failure out, and one that failed before keeps it in`() {
        source.requests = listOf(
            request(102, at(29), at(35), failed = true, errorText = "SENTINEL-failure-after-the-stop"),
            request(103, at(12), at(15), failed = true, errorText = "failure before the stop"),
        )

        val report = builder.build(recorded())
        val harText = store.harFile(ID).readText()
        val requests = report.objects("requests").associateBy { it.getLong("row_id") }

        assertEquals("failure before the stop", requests.getValue(103L).getString("error_summary"))
        val entries = JSONObject(harText).getJSONObject("log").getJSONArray("entries")
        fun entryOf(rowId: Long): JSONObject = (0 until entries.length()).map { entries.getJSONObject(it) }.single { it.getString("comment").contains("row $rowId:") }
        assertEquals("failure before the stop", entryOf(103L).getString("_error"))
        assertFalse(requests.getValue(102L).has("error_summary"))
        assertFalse(harText.contains("SENTINEL-"))
        // Both are classified once, alike in the counts, the flags and the HAR.
        assertEquals(listOf("answered_after_stop"), requests.getValue(102L).flags())
        assertEquals(1, report.getInt("counts", "requests_answered_after_stop"))
        assertTrue(entryOf(102L).getString("comment").contains("answered_after_stop"))
        assertFalse(entryOf(102L).has("_error"))
    }

    private fun isoAt(utcMs: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(utcMs))

    @Test
    fun `a request without a response is in the HAR with no response of its own`() {
        source.requests = listOf(request(103, at(20), null))

        builder.build(recorded())

        val response = JSONObject(store.harFile(ID).readText()).getJSONObject("log").getJSONArray("entries").single().getJSONObject("response")
        assertEquals(0, response.getInt("status"))
        assertFalse(response.has("text"))
    }

    @Test
    fun `a request whose body arrived after its response headers ends when the app last wrote its row`() {
        source.requests = listOf(request(201, at(20), at(22), writtenAtUtcMs = at(22) + 1_500L))

        val report = builder.build(recorded())
        val request = report.objects("requests").single()

        assertEquals(at(22) + 1_500L, request.getLong("ended_at_utc_ms"))
        assertTrue(request.flags().contains("end_from_row_date"))
        val entry = JSONObject(store.harFile(ID).readText()).getJSONObject("log").getJSONArray("entries").single()
        assertEquals(3_500L, entry.getLong("time"))
        assertEquals(2_000L, entry.getJSONObject("timings").getLong("wait"))
        assertEquals(1_500L, entry.getJSONObject("timings").getLong("receive"))
    }

    @Test
    fun `a request answered soon after its headers keeps the duration it stored`() {
        source.requests = listOf(request(201, at(20), at(22), writtenAtUtcMs = at(22) + 100L))

        val request = builder.build(recorded()).objects("requests").single()

        assertEquals(at(22), request.getLong("ended_at_utc_ms"))
        assertFalse(request.flags().contains("end_from_row_date"))
    }

    @Test
    fun `a request still open when the first frame came cannot be attributed without a run marker`() {
        // The app wrote no line that tells when its current run began.
        source.appRunStartedAtUtcMs = null
        source.requests = listOf(request(103, at(20), null), request(104, at(5), null))
        builder.snapshotLater(recorded())
        await { store.startSnapshotFile(ID).takeIf { it.exists() } }

        val report = builder.build(recorded())

        assertEquals(listOf(103L), report.rowIds("requests"))
        assertEquals(1, report.getInt("not_included", "requests_still_open_not_attributed"))
        assertTrue(codesOf(report).contains("REQUESTS_NOT_ATTRIBUTED"))
        assertEquals(1, builder.summary(ID)!!.unattributedRequests)
    }

    @Test
    fun `a request left open by an earlier run of the app is counted and never confirmed`() {
        // The app restarted at 7 s, after an earlier run left a request open at 5 s.
        source.appRunStartedAtUtcMs = at(7)
        source.requests = listOf(request(103, at(20), null), request(104, at(5), null))

        val report = builder.build(recorded())

        assertEquals(listOf(103L), report.rowIds("requests"))
        assertEquals(1, report.getInt("not_included", "requests_still_open_from_an_earlier_app_run"))
        assertTrue(codesOf(report).contains("REQUESTS_FROM_AN_EARLIER_APP_RUN"))
        assertFalse(store.harFile(ID).readText().contains("request/104"))
    }

    @Test
    fun `the requests open at the first frame are noted once, with the first frame`() {
        // One request was open when the first frame came; another was answered before it.
        source.requests = listOf(request(104, at(5), null), request(108, at(5), at(9)))

        builder.snapshotLater(recorded())
        await { store.startSnapshotFile(ID).takeIf { it.exists() } }

        val noted = JSONObject(store.startSnapshotFile(ID).readText())
        assertEquals(FIRST_FRAME_UTC_MS, noted.getLong("taken_at_utc_ms"))
        assertEquals(listOf(104L), noted.objects("attempts").map { it.getLong("row_id") })

        // The first frame is written once: the notes do not move away from it, and a request that
        // began later is not added.
        val asksBefore = source.pendingAsks
        source.requests = listOf(request(104, at(5), null), request(109, at(21), null))
        builder.snapshotLater(recorded().copy(lastFrameUtcMs = at(25)))
        Thread.sleep(100L)

        assertEquals(asksBefore, source.pendingAsks)
        assertEquals(listOf(104L), JSONObject(store.startSnapshotFile(ID).readText()).objects("attempts").map { it.getLong("row_id") })
    }

    @Test
    fun `a noted request is read even when its row is older than the report looks back`() {
        // A request that never got an answer was last written when it started, long before the window.
        source.appRunStartedAtUtcMs = at(7)
        source.requests = listOf(request(104, at(5), null, writtenAtUtcMs = at(-7_200)))
        builder.snapshotLater(recorded())
        await { store.startSnapshotFile(ID).takeIf { it.exists() } }

        val report = builder.build(recorded())

        assertEquals(1, report.getInt("not_included", "requests_still_open_from_an_earlier_app_run"))
        assertTrue(source.asks.any { it.contains("also [104]") })
    }

    @Test
    fun `the end of the window is an estimate when Devin was stopped before the capture did`() {
        // The last frame is at 20 s and the stop was asked at 21 s, but no recorder reported the stop.
        val report = builder.build(recorded(captureStoppedAtUtcMs = null, stopRequestedAtUtcMs = at(21)))

        val time = report.getJSONObject("time")
        assertEquals(at(21), time.getLong("capture_stopped_at_utc_ms"))
        assertTrue(time.getBoolean("capture_stopped_is_estimated"))
        assertTrue(codesOf(report).contains("CAPTURE_STOP_ESTIMATED"))
        assertTrue(builder.summary(ID)!!.stopIsEstimated)
    }

    @Test
    fun `a report is not written when the log store cannot be read`() {
        // A store that cannot be read is not a session in which nothing happened.
        source.readError = "database is locked"
        source.events = listOf(event(2, at(10)))
        store.save(recorded())

        builder.buildNow(ID)
        await { failures.singleOrNull { it.contains("database is locked") } }

        assertFalse(store.reportFile(ID).exists())
        assertFalse(store.harFile(ID).exists())
        assertNull(builder.summary(ID))
        assertTrue(built.isEmpty())
    }

    @Test
    fun `building a report directly fails when the log store cannot be read`() {
        source.readError = "database is locked"

        try {
            builder.build(recorded())
            fail("The report was built")
        } catch (exception: SessionReportBuilder.LogReadException) {
            assertTrue(exception.message!!.contains("database is locked"))
        }
        assertFalse(store.reportFile(ID).exists())
    }

    @Test
    fun `the ZIP holds the report, the HAR and the video, and nothing else of the session`() {
        // A session that ended as ready, with a playable video.
        val session = recorded(state = SessionState.READY)
        builder.build(session)
        store.save(session)
        store.videoFile(ID).writeBytes(ByteArray(4096))
        store.startSnapshotFile(ID).writeText("{}")
        assertEquals(
            setOf("session.json", "screen.mp4", "report.json", "network.har", "pending_at_start.json"),
            store.sessionDir(ID).listFiles()!!.map { it.name }.toSet(),
        )

        ZipFile(builder.export(ID)).use { zip ->
            assertEquals(listOf("network.har", "report.json", "screen.mp4"), zip.entryNames())
            val summary = SessionReportSummary.parse(JSONObject(zip.readText("report.json")))
            assertEquals(builder.summary(ID), summary)
        }

        // A session without a playable video shares only the report and the HAR. Its report,
        // which lists the files of the session, is the one of that session.
        val withoutVideo = session.copy(videoSizeBytes = 0L)
        store.save(withoutVideo)
        builder.build(withoutVideo)
        ZipFile(builder.export(ID)).use { zip ->
            assertEquals(listOf("network.har", "report.json"), zip.entryNames())
        }
    }

    @Test
    fun `the summary tells when each request started, without its query string`() {
        source.requests = listOf(request(101, at(8), at(12), url = "https://cab.snapp.passenger/api/request/101?token=secret"))
        source.events = listOf(event(2, at(10), value = "token=secret"))
        builder.build(recorded())

        val summary = builder.summary(ID)!!

        assertEquals(FIRST_FRAME_UTC_MS, summary.windowStartUtcMs)
        assertEquals(CAPTURE_STOPPED_AT_UTC_MS, summary.windowEndUtcMs)
        assertEquals(1, summary.eventsInWindow)
        assertEquals(0L, summary.events.single().offsetMs)
        assertEquals(1, summary.requestsIncluded)
        assertEquals(1, summary.requestsCrossingAnEdge)
        assertEquals("https://cab.snapp.passenger/api/request/101", summary.requests.single().url)
        assertEquals("200", summary.requests.single().outcome)
        assertEquals(-2_000L, summary.requests.single().offsetStartMs)
        assertEquals("token=secret", summary.events.single().value)
    }

    @Test
    fun `the report says where what it knows of the app comes from, for each way a session starts`() {
        // A session the client app asked for knows what the app said of itself in its request.
        val fromRequest = builder.build(recorded()).getJSONObject("client")
        assertEquals("the request the app sent", fromRequest.getString("metadata_source"))
        assertEquals("run-42", fromRequest.getString("host_run_id"))
        assertEquals("DevCloudQA", fromRequest.getString("build_label"))

        // A session Devin started from its notification knows the installed package, and no run.
        val fromDevin = builder.build(
            recorded().copy(source = SessionSource.NOTIFICATION, requestId = null, hostRunId = null, hostBuildLabel = null, sdkVersion = null),
        )
        val client = fromDevin.getJSONObject("client")
        assertEquals("the installed package, read by Devin", client.getString("metadata_source"))
        assertTrue(client.isNull("host_run_id"))
        assertTrue(client.isNull("build_label"))
        assertEquals(listOf("HOST_BUILD_LABEL_UNKNOWN", "HOST_RUN_ID_UNKNOWN"), codesOf(fromDevin).filter { it.startsWith("HOST_") })
    }

    @Test
    fun `an entry comes out in the shape the HAR specification asks for`() {
        // What the network writer leaves unfilled is null, and it stores a JSON body parsed. A body
        // may hold a null of its own, which is part of it.
        val body = JSONObject().put("ok", true).put("marker", "devin-qa-synthetic").put("note", JSONObject.NULL)
        val requestBody = JSONObject().put("q", JSONObject.NULL).put("n", 1)
        val responseBody = JSONArray().put(1).put(JSONObject.NULL)
        val startedAt = at(12)
        val started = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date(startedAt))
        val stored = JSONObject()
            .put("startedDateTime", started)
            .put("time", 204)
            .put("serverIPAddress", JSONObject.NULL)
            .put("connection", JSONObject.NULL)
            .put("comment", JSONObject.NULL)
            .put(
                "request",
                JSONObject()
                    .put("method", "GET")
                    .put("url", "https://cab.snapp.passenger/api/request/301")
                    .put("httpVersion", "HTTP/1.1")
                    .put("cookies", JSONArray())
                    .put("headers", JSONArray().put(JSONObject().put("name", "Accept").put("value", "*/*").put("comment", JSONObject.NULL)))
                    .put("queryString", JSONArray())
                    .put("headersSize", 120)
                    .put("bodySize", 0)
                    .put("postData", JSONObject().put("mimeType", "application/json").put("text", JSONObject.NULL).put("comment", JSONObject.NULL)),
            )
            .put(
                "response",
                JSONObject()
                    .put("status", 200)
                    .put("statusText", "OK")
                    .put("httpVersion", "HTTP/1.1")
                    .put("cookies", JSONArray())
                    .put("headers", JSONArray().put(JSONObject().put("name", "Content-Type").put("value", "application/json")))
                    .put(
                        "content",
                        JSONObject()
                            .put("size", 0)
                            .put("mimeType", "application/json")
                            .put("text", body)
                            .put("comment", JSONObject.NULL)
                            .put("encoding", JSONObject.NULL)
                            .put("compression", JSONObject.NULL),
                    )
                    .put("redirectURL", "")
                    .put("headersSize", 125)
                    .put("bodySize", 93)
                    .put("comment", JSONObject.NULL),
            )
            .put("cache", JSONObject().put("comment", JSONObject.NULL))
            .put(
                "timings",
                JSONObject()
                    .put("blocked", JSONObject.NULL)
                    .put("dns", JSONObject.NULL)
                    .put("connect", JSONObject.NULL)
                    .put("ssl", JSONObject.NULL)
                    .put("send", 1)
                    .put("wait", 200)
                    .put("receive", 3)
                    .put("comment", JSONObject.NULL),
            )
        // A second request with a JSON body of its own, answered with a JSON array, and with the name
        // of the server where HAR asks for its address. A third names the address itself.
        val storedWithBodies = JSONObject(stored.toString())
        storedWithBodies.getJSONObject("request").put("url", "https://cab.snapp.passenger/api/request/302")
            .put("postData", JSONObject().put("mimeType", "application/json").put("text", requestBody))
        storedWithBodies.getJSONObject("response").getJSONObject("content").put("text", responseBody)
        storedWithBodies.put("serverIPAddress", "api.snapp.site")
        val storedWithAddress = JSONObject(stored.toString()).put("serverIPAddress", "10.0.2.2")
        storedWithAddress.getJSONObject("request").put("url", "https://cab.snapp.passenger/api/request/303")
        source.requests = listOf(
            request(301, at(12), at(12) + 204, storedEntry = stored),
            request(302, at(13), at(13) + 204, storedEntry = storedWithBodies),
            request(303, at(14), at(14) + 204, storedEntry = storedWithAddress),
        )

        builder.build(recorded())

        val har = JSONObject(store.harFile(ID).readText())
        val entries = har.getJSONObject("log").getJSONArray("entries").let { array -> List(array.length()) { array.getJSONObject(it) } }
        val entry = entries.single { it.getJSONObject("request").getString("url").endsWith("/301") }

        // HAR has no null: a member with no value is left out, at every depth.
        assertFalse(holdsNull(har))
        assertFalse(entry.has("serverIPAddress"))
        assertFalse(entry.has("connection"))
        assertFalse(entry.getJSONObject("request").getJSONObject("postData").has("text"))
        assertFalse(entry.getJSONObject("request").getJSONArray("headers").getJSONObject(0).has("comment"))
        // A timing that does not apply is -1, as HAR says it is. The others stay as they were stored.
        val timings = entry.getJSONObject("timings")
        for (name in listOf("blocked", "dns", "connect", "ssl")) assertEquals(-1, timings.getInt(name))
        assertEquals(1, timings.getInt("send"))
        assertEquals(200, timings.getInt("wait"))
        assertEquals(3, timings.getInt("receive"))
        // A JSON body is text, with its own null in it, and as long as the text that is written.
        val content = entry.getJSONObject("response").getJSONObject("content")
        assertEquals(body.toString(), content.getString("text"))
        assertTrue(content.getString("text").contains("\"note\":null"))
        assertEquals(content.getString("text").toByteArray(Charsets.UTF_8).size.toLong(), content.getLong("size"))
        assertEquals(200, entry.getJSONObject("response").getInt("status"))
        assertEquals(204, entry.getInt("time"))

        // A request body that the writer stored parsed is text as well, and so is an array.
        val withBodies = entries.single { it.getJSONObject("request").getString("url").endsWith("/302") }
        assertEquals(requestBody.toString(), withBodies.getJSONObject("request").getJSONObject("postData").getString("text"))
        assertEquals(responseBody.toString(), withBodies.getJSONObject("response").getJSONObject("content").getString("text"))
        assertEquals(responseBody.toString().toByteArray(Charsets.UTF_8).size.toLong(),
            withBodies.getJSONObject("response").getJSONObject("content").getLong("size"))
        // The name of a server is no address, so it is left out. An address stays.
        assertFalse(withBodies.has("serverIPAddress"))
        assertEquals("10.0.2.2", entries.single { it.getJSONObject("request").getString("url").endsWith("/303") }.getString("serverIPAddress"))

        // The stored rows are as the writer left it.
        val storedAgain = source.requests.first().meta!!.getJSONObject(DevinHttpFlagsApi.KEY_HAR).getJSONObject("log").getJSONArray("entries").getJSONObject(0)
        assertTrue(storedAgain.isNull("serverIPAddress"))
        assertTrue(storedAgain.getJSONObject("response").getJSONObject("content").get("text") is JSONObject)
        assertTrue(storedAgain.getJSONObject("request").getJSONObject("postData").isNull("text"))
    }

    // --- The clocks of the window ---

    @Test
    fun `the window opens at the presentation of the first frame, which is mapped from the monotonic clock`() {
        // The encoder gave the first frame out 120 ms after the frame was presented.
        val record = recorded().copy(firstFrameUtcMs = FIRST_FRAME_UTC_MS + 120L)
        source.events = listOf(event(201, at(10) + 100L), event(202, at(10) - 100L))

        val report = builder.build(record)
        val time = report.getJSONObject("time")

        assertEquals(FIRST_FRAME_UTC_MS, time.getLong("first_frame_utc_ms"))
        assertTrue(time.getBoolean("first_frame_is_estimated"))
        assertEquals(FIRST_FRAME_UTC_MS + 120L, time.getLong("first_frame_encoder_output_utc_ms"))
        // A line logged while the first frame was on screen, before the encoder gave it out, is
        // in the report at the place where the video shows it.
        assertEquals(listOf(201L), report.rowIds("events"))
        assertEquals(100L, report.objects("events").single().getLong("offset_ms"))
        assertFalse(codesOf(report).contains("FIRST_FRAME_TIME_FROM_ENCODER_OUTPUT"))
        assertTrue(time.getString("estimated_endpoints").contains("presentation time"))
    }

    @Test
    fun `when the two clocks of a recording disagree, the window opens at the encoder's time and the report says so`() {
        // A minute between the presentation of a frame and the encoder giving it out is no lag
        // of an encoder: the wall clock was corrected between the two readings.
        val record = recorded().copy(firstFrameUtcMs = FIRST_FRAME_UTC_MS + 60_000L)

        val report = builder.build(record)
        val time = report.getJSONObject("time")

        assertEquals(FIRST_FRAME_UTC_MS + 60_000L, time.getLong("first_frame_utc_ms"))
        assertFalse(time.getBoolean("first_frame_is_estimated"))
        assertTrue(codesOf(report).contains("FIRST_FRAME_TIME_FROM_ENCODER_OUTPUT"))
        assertTrue(report.objects("coverage_gaps").single { it.getString("code") == "FIRST_FRAME_TIME_FROM_ENCODER_OUTPUT" }
            .getString("explanation").contains("encoder gave the first frame out"))
    }

    @Test
    fun `a session recorded before the clock pair was kept opens at the encoder's time`() {
        val report = builder.build(recorded().copy(recordingStartedNanos = null))

        assertFalse(report.getJSONObject("time").getBoolean("first_frame_is_estimated"))
        assertEquals(FIRST_FRAME_UTC_MS, report.getJSONObject("time").getLong("first_frame_utc_ms"))
        assertTrue(codesOf(report).contains("FIRST_FRAME_TIME_FROM_ENCODER_OUTPUT"))
    }

    @Test
    fun `the report says how long the encoder took with the frames, and a record keeps it`() {
        val lag = EncoderLag(frames = 300, minMs = 12, p50Ms = 40, p95Ms = 95, maxMs = 800)
        assertEquals(lag, SessionRecord.fromJson(recorded().copy(encoderLag = lag).toJson())!!.encoderLag)

        val measured = builder.build(recorded().copy(encoderLag = lag)).getJSONObject("time").getJSONObject("accuracy").getJSONObject("encoder_lag")

        assertEquals(300, measured.getInt("frames"))
        assertEquals(12L, measured.getLong("min_ms"))
        assertEquals(40L, measured.getLong("p50_ms"))
        assertEquals(95L, measured.getLong("p95_ms"))
        assertEquals(800L, measured.getLong("max_ms"))
        // A record without the measure, as one of an earlier Devin, says so rather than nothing.
        assertTrue(builder.build(recorded()).getJSONObject("time").getJSONObject("accuracy").isNull("encoder_lag"))
    }

    /** Whether any member of [value], at any depth, is JSON null. */
    private fun holdsNull(value: Any?): Boolean = when (value) {
        is JSONObject -> value.keys().asSequence().any { value.isNull(it) || holdsNull(value.opt(it)) }
        is JSONArray -> (0 until value.length()).any { holdsNull(value.opt(it)) }
        else -> false
    }

    private fun JSONObject.objects(key: String): List<JSONObject> =
        getJSONArray(key).let { array -> List(array.length()) { array.getJSONObject(it) } }

    private fun JSONObject.rowIds(key: String): List<Long> = objects(key).map { it.getLong("row_id") }

    private fun JSONObject.strings(key: String): List<String> =
        getJSONArray(key).let { array -> List(array.length()) { array.getString(it) } }

    private fun JSONObject.flags(): List<String> = strings("flags")

    private fun JSONObject.getInt(section: String, key: String): Int = getJSONObject(section).getInt(key)

    private fun codesOf(report: JSONObject): List<String> = report.objects("coverage_gaps").map { it.getString("code") }

    private fun JSONArray.single(): JSONObject = getJSONObject(0)

    private fun ZipFile.entryNames(): List<String> = entries().asSequence().map { it.name }.sorted().toList()

    private fun ZipFile.readText(name: String): String = getInputStream(getEntry(name)).use { it.readBytes().toString(Charsets.UTF_8) }

    private companion object {
        const val ID = "session-1"
    }
}
