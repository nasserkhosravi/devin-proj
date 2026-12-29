package com.khosravi.devin.present.session

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** The `time` of a HAR entry in a report: the whole request, once its body outlived its headers. */
class SessionHarTimeTest {

    private fun entry(time: Long, wait: Long, receive: Long = 0): JSONObject = JSONObject()
        .put("time", time)
        .put("timings", JSONObject().put("wait", wait).put("receive", receive))

    @Test
    fun `a body that arrived after the headers makes the entry cover the whole request`() {
        val entry = entry(time = 4, wait = 4)

        SessionReportBuilder.coverWholeRequest(entry, totalMs = 30_018)

        assertEquals(30_018, entry.getLong("time"))
        assertEquals(4, entry.getJSONObject("timings").getLong("wait"))
        assertEquals(30_014, entry.getJSONObject("timings").getLong("receive"))
    }

    @Test
    fun `a request answered at once keeps its stored time`() {
        val entry = entry(time = 504, wait = 504)

        SessionReportBuilder.coverWholeRequest(entry, totalMs = 504)

        assertEquals(504, entry.getLong("time"))
        assertEquals(504, entry.getJSONObject("timings").getLong("wait"))
        assertEquals(0, entry.getJSONObject("timings").getLong("receive"))
    }

    @Test
    fun `a failed request keeps its unknown time`() {
        val entry = entry(time = -1, wait = -1)

        SessionReportBuilder.coverWholeRequest(entry, totalMs = 526)

        assertEquals(-1, entry.getLong("time"))
        assertEquals(-1, entry.getJSONObject("timings").getLong("wait"))
        assertEquals(0, entry.getJSONObject("timings").getLong("receive"))
    }

    @Test
    fun `an entry without timings keeps its stored time`() {
        val entry = JSONObject().put("time", 4)

        SessionReportBuilder.coverWholeRequest(entry, totalMs = 30_018)

        assertEquals(4, entry.getLong("time"))
    }
}
