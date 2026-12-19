package com.khosravi.devin.present.session

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonParser
import com.khosravi.devin.present.testing.DevinDbFixture
import com.khosravi.devin.present.testing.ProviderFixture
import com.khosravi.devin.present.testing.SessionFixture.CLIENT
import com.khosravi.devin.present.testing.SessionFixture.OTHER_CLIENT
import com.khosravi.devin.present.testing.SessionFixture.at
import com.khosravi.devin.present.testing.SessionFixture.await
import com.khosravi.devin.present.testing.SessionFixture.recorded
import com.khosravi.devin.present.testing.SessionRows.request
import com.khosravi.devin.read.DevinLogFlagsApi
import com.khosravi.devin.write.okhttp.read.DevinHttpFlagsApi
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The report built from Devin's real log store: the same rules as [SessionReportTest], checked
 * against rows that went through Devin's provider and database, as a client app's writer sends
 * them. The rows are written with the times the writer would have stamped, since Robolectric's
 * clock does not move by itself.
 */
@RunWith(RobolectricTestRunner::class)
class SessionReportStoreTest {

    private lateinit var app: Application
    private lateinit var store: SessionStore
    private lateinit var builder: SessionReportBuilder
    private val built = ArrayList<String>()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        ProviderFixture.register()
        ProviderFixture.putClient(app, CLIENT)
        ProviderFixture.putClient(app, OTHER_CLIENT)
        store = SessionStore(app.filesDir.resolve("sessions"))
        builder = SessionReportBuilder(app, store, { built += it }, { _, error -> throw AssertionError(error) })
    }

    @After
    fun tearDown() {
        DevinDbFixture.resetSingleton()
    }

    private fun line(client: String, tag: String, value: String, atUtcMs: Long): Long =
        ProviderFixture.putLog(app, client, tag, value, atUtcMs)

    /** Writes a network request the way the app's network writer does: one row, with its state in `meta`. */
    private fun attempt(row: ReportRow): Long = ProviderFixture.putLog(
        app,
        CLIENT,
        requireNotNull(row.tag),
        row.value.orEmpty(),
        row.date,
        typeId = row.typeId,
        meta = row.meta?.let { JsonParser.parseString(it.toString()).asJsonObject },
    )

    private fun JSONObject.ids(key: String) = rows(key).map { it.getLong("row_id") }

    /** Builds the report as Devin does, off the main thread: its store refuses that thread. */
    private fun reportOf(session: SessionRecord): JSONObject = ProviderFixture.onWorker { builder.build(session) }

    private fun JSONObject.rows(key: String): List<JSONObject> =
        getJSONArray(key).let { array -> List(array.length()) { array.getJSONObject(it) } }

    private fun JSONObject.request(rowId: Long): JSONObject = rows("requests").single { it.getLong("row_id") == rowId }

    private fun JSONObject.codes(key: String) = rows(key).map { it.getString("code") }

    @Test
    fun `the report holds what the app wrote to Devin's store inside the window`() {
        val session = recorded()
        store.save(session)

        // The app began its current run at 7 s. An earlier run left a request open at 5 s.
        line(CLIENT, DevinLogFlagsApi.TAG_SESSION_START, "app started", at(7))
        attempt(request(104, at(5), null)) // left open by the earlier run
        attempt(request(108, at(5), at(9))) // answered before the first frame
        attempt(request(107, at(3), at(5), failed = true, url = "https://example.invalid/other"))
        val openAtFirstFrame = attempt(request(109, at(9), null)) // this run, not answered yet

        // The requests open at the first frame are noted before the later ones exist.
        builder.snapshotLater(session)
        await { store.startSnapshotFile(session.sessionId).takeIf { it.exists() } }

        val answeredBefore = attempt(request(101, at(8), at(12)))
        val answeredAfter = attempt(request(102, at(29), at(35)))
        val stillOpen = attempt(request(103, at(20), null))
        attempt(request(105, at(2), at(10))) // answered at the first frame
        attempt(request(106, at(30), at(32))) // started at the stop
        line(CLIENT, "tag", "before the first frame", at(9))
        val first = line(CLIENT, "tag", "the first line", at(10))
        val late = line(CLIENT, "tag", "logged late", at(29))
        line(CLIENT, "tag", "at the stop", at(30))
        line(OTHER_CLIENT, "tag", "another app's line", at(15))

        val report = reportOf(session)
        val har = JSONObject(store.harFile(session.sessionId).readText())

        // Lines: from the first frame up to the stop. The run marker is a line of the app as well.
        assertEquals(listOf(first, late), report.ids("events"))
        assertEquals(listOf("the first line", "logged late"), report.rows("events").map { it.getString("value") })

        // Requests: in the order they began, whatever order their rows reached the store.
        assertEquals(listOf(answeredBefore, openAtFirstFrame, stillOpen, answeredAfter), report.ids("requests"))
        assertEquals(listOf("started_before_first_frame"), report.request(answeredBefore).flags())
        assertEquals(listOf("no_response_yet", "started_before_first_frame"), report.request(openAtFirstFrame).flags())
        assertEquals(listOf("no_response_yet"), report.request(stillOpen).flags())
        assertEquals(listOf("answered_after_stop"), report.request(answeredAfter).flags())

        val counts = report.getJSONObject("counts")
        assertEquals(4, counts.getInt("requests_included"))
        assertEquals(2, counts.getInt("requests_without_response"))
        assertEquals(2, counts.getInt("requests_started_before_first_frame"))
        assertEquals(1, counts.getInt("requests_answered_after_stop"))
        assertEquals(1, counts.getInt("requests_open_at_first_frame"))

        val notIncluded = report.getJSONObject("not_included")
        assertEquals(2, notIncluded.getInt("events_before_first_frame"))
        assertEquals(1, notIncluded.getInt("events_at_or_after_stop"))
        assertEquals(3, notIncluded.getInt("requests_ended_at_or_before_first_frame"))
        assertEquals(1, notIncluded.getInt("requests_started_at_or_after_stop"))
        assertEquals(1, notIncluded.getInt("requests_still_open_from_an_earlier_app_run"))
        assertEquals(0, notIncluded.getInt("requests_still_open_not_attributed"))

        assertEquals(at(7), report.getJSONObject("client").getLong("app_run_started_at_utc_ms"))
        assertEquals(1, report.getJSONObject("rows_of_other_apps").getInt("in_the_same_time"))

        // Nothing of what was left out is in either file.
        val text = report.toString() + har.toString()
        listOf(
            "another app's line", "at the stop", "before the first frame",
            "example.invalid", "/request/104", "/request/105", "/request/106", "/request/107", "/request/108",
        ).forEach { assertFalse("The files hold <$it>", text.contains(it)) }

        // The HAR holds the same requests, each saying which row it came from.
        val entries = har.getJSONObject("log").getJSONArray("entries").let { array -> List(array.length()) { array.getJSONObject(it) } }
        assertEquals(report.ids("requests"), entries.map { it.rowIdOfComment() })
        assertTrue(entries[3].getString("comment").contains("answered_after_stop"))
        assertEquals(0, entries[2].getJSONObject("response").getInt("status"))
        assertEquals(200, entries[0].getJSONObject("response").getInt("status"))
    }

    @Test
    fun `lines are in the order the app wrote them, whatever order they reached the store`() {
        val session = recorded()
        store.save(session)
        val third = line(CLIENT, "tag", "third", at(20))
        val second = line(CLIENT, "tag", "second", at(15))
        val first = line(CLIENT, "tag", "first", at(10))
        // Two lines the app logged in the same millisecond keep the order of the store's rows.
        val together1 = line(CLIENT, "tag", "together, first written", at(25))
        val together2 = line(CLIENT, "tag", "together, second written", at(25))

        val report = reportOf(session)

        assertEquals(listOf(first, second, third, together1, together2), report.ids("events"))
        assertEquals(0, report.rows("events").first().getLong("offset_ms"))
    }

    @Test
    fun `a row of another client is never in the report, even when it carries the client's request`() {
        val session = recorded()
        store.save(session)
        line(OTHER_CLIENT, "tag", "another app's line, in the same time", at(15))
        val own = attempt(request(101, at(8), at(12)))
        // A network row that names the client's request, written under another app.
        ProviderFixture.putLog(
            app,
            OTHER_CLIENT,
            "okhttp",
            "",
            at(11),
            typeId = DevinHttpFlagsApi.TYPE_ID,
            meta = JsonParser.parseString(request(999, at(9), null).meta.toString()).asJsonObject,
        )

        val report = reportOf(session)

        assertEquals(listOf(own), report.ids("requests"))
        assertTrue(report.ids("events").isEmpty())
        assertEquals(2, report.getJSONObject("rows_of_other_apps").getInt("in_the_same_time"))
        assertFalse(report.toString().contains("/request/999"))
    }

    @Test
    fun `a request whose row has no request details counts as open, without a start of its own`() {
        val session = recorded()
        store.save(session)
        // A network row a writer left without its HAR entry, as an older writer could.
        val bare = ProviderFixture.putLog(app, CLIENT, "okhttp", "", at(12), typeId = DevinHttpFlagsApi.TYPE_ID)

        val report = reportOf(session)

        val only = report.rows("requests").single()
        assertEquals(bare, only.getLong("row_id"))
        assertEquals("pending", only.getString("state"))
        assertEquals(at(12), only.getLong("started_at_utc_ms"))
        assertEquals(listOf("time_from_row_date", "no_response_yet"), only.flags())
        assertEquals(1, report.getJSONObject("counts").getInt("requests_without_response"))
        assertEquals(
            listOf("LINES_STILL_IN_TRANSIT", "REQUESTS_PENDING", "REQUEST_TIME_FROM_ROW_DATE"),
            report.codes("coverage_gaps"),
        )
        assertTrue(store.harFile(session.sessionId).readText().contains("No response yet when the report was built"))
        // The HAR holds the same request, saying that its row has no details of it.
        val entries = JSONObject(store.harFile(session.sessionId).readText()).getJSONObject("log").getJSONArray("entries")
        val entry = List(entries.length()) { entries.getJSONObject(it) }.single()
        assertEquals(bare, entry.rowIdOfComment())
        assertEquals("", entry.getJSONObject("request").getString("url"))
        assertEquals(0, entry.getJSONObject("response").getInt("status"))
    }

    @Test
    fun `a request the app left open when a new run began is counted and never confirmed`() {
        val session = recorded()
        store.save(session)
        line(CLIENT, DevinLogFlagsApi.TAG_SESSION_START, "app started", at(7))
        attempt(request(104, at(5), null))
        val ofThisRun = attempt(request(109, at(9), null))

        val report = reportOf(session)

        assertEquals(listOf(ofThisRun), report.ids("requests"))
        assertEquals(1, report.getJSONObject("not_included").getInt("requests_still_open_from_an_earlier_app_run"))
        assertTrue(report.codes("coverage_gaps").contains("REQUESTS_FROM_AN_EARLIER_APP_RUN"))
        assertFalse((report.toString() + store.harFile(session.sessionId).readText()).contains("/request/104"))
    }

    @Test
    fun `a session folder that went missing is made again for its report`() {
        // The session's record never reached the store, or its folder was removed: the report has
        // no folder of its own until it is built.
        val session = recorded()
        assertFalse(store.sessionDir(session.sessionId).exists())

        reportOf(session)

        // The folder is made again with only the files of the report: the video was never there.
        assertEquals(setOf("network.har", "report.json"), store.sessionDir(session.sessionId).listFiles()!!.map { it.name }.toSet())
    }

    private fun JSONObject.flags(): List<String> = getJSONArray("flags").let { array -> List(array.length()) { array.getString(it) } }

    /** The row a HAR entry came from, from the comment Devin writes on each entry. */
    private fun JSONObject.rowIdOfComment(): Long = Regex("row (\\d+):").find(getString("comment"))!!.groupValues[1].toLong()
}
