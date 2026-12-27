package com.khosravi.devin.present.present.http

import org.junit.Assert.assertEquals
import org.junit.Test

class HttpResponseSaveTargetTest {
    @Test fun `json mime maps to json extension and mime`() {
        assertEquals(HttpResponseSaveTarget("application/json", "json"), httpResponseSaveTarget("application/json"))
    }
    @Test fun `mime with charset parameter maps by base type`() {
        assertEquals(HttpResponseSaveTarget("application/json", "json"), httpResponseSaveTarget("application/json; charset=utf-8"))
    }
    @Test fun `html and plain text map to their extensions`() {
        assertEquals(HttpResponseSaveTarget("text/html", "html"), httpResponseSaveTarget("text/html"))
        assertEquals(HttpResponseSaveTarget("text/plain", "txt"), httpResponseSaveTarget("text/plain"))
    }
    @Test fun `xml maps to xml`() {
        assertEquals(HttpResponseSaveTarget("application/xml", "xml"), httpResponseSaveTarget("application/xml"))
    }
    @Test fun `unknown vendor mime falls back to txt`() {
        assertEquals(HttpResponseSaveTarget("text/plain", "txt"), httpResponseSaveTarget("application/vnd.api+json"))
    }
    @Test fun `null and blank mime fall back to txt`() {
        assertEquals(HttpResponseSaveTarget("text/plain", "txt"), httpResponseSaveTarget(null))
        assertEquals(HttpResponseSaveTarget("text/plain", "txt"), httpResponseSaveTarget(""))
    }
    @Test fun `file name follows Devin export pattern with extension`() {
        assertEquals("Devin_2026-12-09_10-30.json", createBodyFileNameForExport("2026-12-09_10-30", "json"))
    }
}
