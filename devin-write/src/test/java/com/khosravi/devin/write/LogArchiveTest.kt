package com.khosravi.devin.write

import android.database.Cursor
import android.database.MatrixCursor
import com.khosravi.devin.write.room.LogTable
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
class LogArchiveTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val columns = arrayOf(
        LogTable.COLUMN_ID, LogTable.COLUMN_VALUE, LogTable.COLUMN_DATE, LogTable.COLUMN_TYPE_ID, LogTable.COLUMN_META,
    )

    private fun cursor(vararg rows: Array<Any?>): Cursor =
        MatrixCursor(columns).apply { rows.forEach { addRow(it) } }

    private fun write(
        tags: List<String>,
        includeIndex: Boolean,
        query: (String?) -> Cursor?,
    ): Map<String, JSONObject> {
        val file = folder.newFile()
        LogArchive.write(
            file, tags, includeIndex, "com.example", "1.2.3",
            JSONObject().put("id", "preset"), query, persianDateTime = { "persian-$it" },
        )
        return ZipFile(file).use { zip ->
            zip.entries().asSequence().associate { entry ->
                entry.name to JSONObject(zip.getInputStream(entry).reader().readText())
            }
        }
    }

    @Test
    fun `writes one entry per tag and an index entry`() {
        val entries = write(listOf("a", "b"), includeIndex = true) { cursor() }

        assertEquals(setOf("a.json", "b.json", "index.json"), entries.keys)
    }

    @Test
    fun `omits the index entry when not requested`() {
        val entries = write(listOf("a"), includeIndex = false) { cursor() }

        assertEquals(setOf("a.json"), entries.keys)
    }

    @Test
    fun `entry holds agent info and log fields`() {
        val entries = write(listOf("a"), includeIndex = false) {
            cursor(arrayOf(7L, "hello", 1000L, "type", "{\"k\":\"v\",\"n\":2}"))
        }

        val json = entries.getValue("a.json")
        val agent = json.getJSONObject("agent")
        assertEquals("com.example", agent.getString("name"))
        assertEquals("1.2.3", agent.getString("version_name"))
        assertEquals("preset", agent.getJSONObject("export_config").getString("id"))
        val log = json.getJSONArray("logs").getJSONObject(0)
        assertEquals(7L, log.getLong(LogTable.COLUMN_ID))
        assertEquals("hello", log.getString(LogTable.COLUMN_VALUE))
        assertEquals(1000L, log.getLong(LogTable.COLUMN_DATE))
        assertEquals("type", log.getString(LogTable.COLUMN_TYPE_ID))
        assertEquals("v", log.getJSONObject(LogTable.COLUMN_META).getString("k"))
        assertEquals(2, log.getJSONObject(LogTable.COLUMN_META).getInt("n"))
        assertEquals("persian-1000", log.getString("persian_date_time"))
    }

    @Test
    fun `invalid or missing meta is skipped`() {
        val entries = write(listOf("a"), includeIndex = false) {
            cursor(
                arrayOf(1L, "x", 1L, null, "not json"),
                arrayOf(2L, "y", 2L, null, null),
            )
        }

        val logs: JSONArray = entries.getValue("a.json").getJSONArray("logs")
        assertEquals(2, logs.length())
        assertFalse(logs.getJSONObject(0).has(LogTable.COLUMN_META))
        assertFalse(logs.getJSONObject(1).has(LogTable.COLUMN_META))
    }

    @Test
    fun `a null cursor writes an empty array`() {
        val file = folder.newFile()
        LogArchive.write(file, listOf("a"), false, "id", "1", JSONObject(), { null }, { "" })

        val text = ZipFile(file).use { it.getInputStream(it.getEntry("a.json")).reader().readText() }
        assertEquals("[]", text)
    }

    @Test
    fun `tag names are made safe for zip entry names`() {
        val entries = write(listOf("a/b", "c\\d", "100%"), includeIndex = false) { cursor() }

        assertEquals(setOf("a%2Fb.json", "c%5Cd.json", "100%25.json"), entries.keys)
    }

    @Test
    fun `a tag named index does not collide with the index entry`() {
        val queried = mutableListOf<String?>()
        val entries = write(listOf("index"), includeIndex = true) { queried.add(it); cursor() }

        assertEquals(setOf("%69ndex.json", "index.json"), entries.keys)
        assertTrue(queried.containsAll(listOf("index", null)))
    }
}
