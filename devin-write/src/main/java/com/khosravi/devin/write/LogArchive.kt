package com.khosravi.devin.write

import android.database.Cursor
import android.icu.text.SimpleDateFormat
import android.icu.util.ULocale
import android.util.JsonWriter
import androidx.annotation.RestrictTo
import com.khosravi.devin.write.room.LogTable
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.Writer
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Devin's per-tag export format. A null tag requests the full index. */
@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)
object LogArchive {
    fun write(
        destination: File,
        tags: Collection<String>,
        includeIndex: Boolean,
        exporterId: String,
        versionName: String,
        exportConfig: JSONObject,
        query: (tag: String?) -> Cursor?,
        persianDateTime: (Long) -> String = persianDateFormatter(),
    ) {
        ZipOutputStream(destination.outputStream().buffered()).use { zip ->
            val writer = zip.writer(Charsets.UTF_8).buffered()
            fun writeEntry(name: String, tag: String?) {
                zip.putNextEntry(ZipEntry(name))
                query(tag)?.use { cursor ->
                    writeLogs(writer, cursor, exporterId, versionName, exportConfig, persianDateTime)
                } ?: writer.write("[]")
                writer.flush()
                zip.closeEntry()
            }
            tags.distinct().forEach { tag ->
                val entryTag = if (includeIndex && tag == "index") "%69ndex" else tag.toEntryName()
                writeEntry("$entryTag.json", tag)
            }
            if (includeIndex) writeEntry("index.json", null)
        }
    }

    fun writeJsonl(
        destination: File,
        clientId: String,
        cursor: Cursor?,
        persianDateTime: (Long) -> String = persianDateFormatter(),
    ) {
        destination.outputStream().buffered().writer(Charsets.UTF_8).buffered().use { writer ->
            if (cursor != null) {
                writeJsonlLines(writer, cursor, clientId, persianDateTime)
            }
            writer.flush()
        }
    }

    fun writeJsonlZip(
        destination: File,
        tags: Collection<String>,
        includeIndex: Boolean,
        clientId: String,
        query: (tag: String?) -> Cursor?,
        persianDateTime: (Long) -> String = persianDateFormatter(),
    ) {
        ZipOutputStream(destination.outputStream().buffered()).use { zip ->
            val writer = zip.writer(Charsets.UTF_8).buffered()
            fun writeEntry(name: String, tag: String?) {
                zip.putNextEntry(ZipEntry(name))
                query(tag)?.use { cursor ->
                    writeJsonlLines(writer, cursor, clientId, persianDateTime)
                }
                writer.flush()
                zip.closeEntry()
            }
            tags.distinct().forEach { tag ->
                val entryTag = if (includeIndex && tag == "index") "%69ndex" else tag.toEntryName()
                writeEntry("$entryTag.jsonl", tag)
            }
            if (includeIndex) writeEntry("index.jsonl", null)
        }
    }

    fun writeSingleJson(
        destination: File,
        exporterId: String,
        versionName: String,
        exportConfig: JSONObject,
        cursor: Cursor?,
        persianDateTime: (Long) -> String = persianDateFormatter(),
    ) {
        destination.outputStream().buffered().writer(Charsets.UTF_8).buffered().use { writer ->
            if (cursor != null) {
                writeLogs(writer, cursor, exporterId, versionName, exportConfig, persianDateTime)
            } else {
                writer.write("[]")
            }
            writer.flush()
        }
    }

    private fun String.toEntryName(): String =
        replace("%", "%25").replace("/", "%2F").replace("\\", "%5C").replace("\u0000", "%00")

    private fun writeLogs(
        output: Writer,
        cursor: Cursor,
        exporterId: String,
        versionName: String,
        exportConfig: JSONObject,
        persianDateTime: (Long) -> String,
    ) {
        val writer = JsonWriter(output)
        writer.beginObject()
        writer.name("agent").beginObject()
        writer.name("name").value(exporterId)
        writer.name("version_name").value(versionName)
        writer.name("export_config")
        writer.writeJson(exportConfig)
        writer.endObject()
        writer.name("logs").beginArray()

        val id = cursor.getColumnIndexOrThrow(LogTable.COLUMN_ID)
        val value = cursor.getColumnIndexOrThrow(LogTable.COLUMN_VALUE)
        val date = cursor.getColumnIndexOrThrow(LogTable.COLUMN_DATE)
        val type = cursor.getColumnIndexOrThrow(LogTable.COLUMN_TYPE_ID)
        val meta = cursor.getColumnIndexOrThrow(LogTable.COLUMN_META)
        while (cursor.moveToNext()) {
            val timestamp = cursor.getLong(date)
            writer.beginObject()
            writer.name(LogTable.COLUMN_ID).value(cursor.getLong(id))
            writer.name(LogTable.COLUMN_VALUE).value(cursor.getString(value))
            writer.name(LogTable.COLUMN_DATE).value(timestamp)
            writer.name(LogTable.COLUMN_TYPE_ID).value(cursor.getString(type))
            val metadata = cursor.getString(meta)?.let {
                try { JSONObject(it) } catch (_: JSONException) { null }
            }
            metadata?.let { writer.name(LogTable.COLUMN_META).writeJson(it) }
            writer.name("java_date_time").value(Date(timestamp).toString())
            writer.name("persian_date_time").value(persianDateTime(timestamp))
            writer.endObject()
        }
        writer.endArray()
        writer.endObject()
        writer.flush()
    }

    private fun writeJsonlLines(
        output: Writer,
        cursor: Cursor,
        clientId: String,
        persianDateTime: (Long) -> String,
    ) {
        val isoFormat = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val idIdx = cursor.getColumnIndexOrThrow(LogTable.COLUMN_ID)
        val tagIdx = cursor.getColumnIndexOrThrow(LogTable.COLUMN_TAG)
        val valueIdx = cursor.getColumnIndexOrThrow(LogTable.COLUMN_VALUE)
        val dateIdx = cursor.getColumnIndexOrThrow(LogTable.COLUMN_DATE)
        val typeIdx = cursor.getColumnIndexOrThrow(LogTable.COLUMN_TYPE_ID)
        val metaIdx = cursor.getColumnIndexOrThrow(LogTable.COLUMN_META)
        while (cursor.moveToNext()) {
            val timestamp = cursor.getLong(dateIdx)
            val obj = JSONObject()
                .put("timestamp", isoFormat.format(Date(timestamp)))
                .put("timestampMs", timestamp)
                .put("id", cursor.getLong(idIdx))
                .put("tag", cursor.getString(tagIdx))
                .put("type", cursor.getString(typeIdx))
                .put("message", cursor.getString(valueIdx))
            val metadata = cursor.getString(metaIdx)?.let {
                try { JSONObject(it) } catch (_: JSONException) { null }
            }
            if (metadata != null) {
                obj.put("meta", metadata)
            }
            obj.put("clientId", clientId)
                .put("persianDateTime", persianDateTime(timestamp))
            output.write(obj.toString())
            output.write("\n")
        }
        output.flush()
    }

    private fun JsonWriter.writeJson(value: Any?) {
        when (value) {
            is JSONObject -> {
                beginObject()
                value.keys().forEach { key -> name(key).writeJson(value.get(key)) }
                endObject()
            }
            is JSONArray -> {
                beginArray()
                for (i in 0 until value.length()) writeJson(value.get(i))
                endArray()
            }
            is Boolean -> value(value)
            is Number -> value(value)
            null, JSONObject.NULL -> nullValue()
            else -> value(value.toString())
        }
    }

    private fun persianDateFormatter(): (Long) -> String {
        val format = SimpleDateFormat("yyyy-M-d HH:mm:ss", ULocale("en@calendar=persian"))
        return { timestamp -> format.format(Date(timestamp)) }
    }
}
