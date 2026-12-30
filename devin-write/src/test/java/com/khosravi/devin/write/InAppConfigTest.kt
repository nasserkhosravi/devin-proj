package com.khosravi.devin.write

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class InAppConfigTest {

    @Test
    fun `InAppStoreConfig defaults to mirroring with one day retention and no count cap`() {
        val config = InAppStoreConfig()

        assertTrue(config.mirrorToPresenter)
        assertEquals(1, config.maxAgeDays)
        assertNull(config.maxLogCount)
    }

    @Test
    fun `InAppStoreConfig rejects non positive limits`() {
        assertRejected { InAppStoreConfig(maxAgeDays = 0) }
        assertRejected { InAppStoreConfig(maxLogCount = 0) }
        assertRejected { InAppStoreConfig(maxLogCount = -5) }
    }

    @Test
    fun `LogReportPreset defaults to all tags and no age limit`() {
        val preset = LogReportPreset()

        assertTrue(preset.tagWhitelist.isEmpty())
        assertNull(preset.upToDays)
    }

    @Test
    fun `LogReportPreset rejects non positive upToDays`() {
        assertRejected { LogReportPreset(upToDays = 0) }
        assertRejected { LogReportPreset(upToDays = -1) }
    }

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }
}
