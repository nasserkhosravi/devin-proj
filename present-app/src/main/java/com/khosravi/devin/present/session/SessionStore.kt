package com.khosravi.devin.present.session

import org.json.JSONObject
import java.io.File

/**
 * Keeps one session record per session, as a JSON file in the session's own folder, next to
 * its video. The Devin log database is not used, so the writer library stays unchanged.
 *
 * All methods are synchronized: the provider, the recording service and the screens reach
 * the store from different threads. The class and its methods are open so that a test can pass
 * a store that refuses a write, as one on a full storage does.
 */
open class SessionStore(private val rootDir: File) {

    open fun sessionDir(sessionId: String): File = File(rootDir, sessionId)

    open fun videoFile(sessionId: String): File = File(sessionDir(sessionId), VIDEO_FILE_NAME)

    open fun reportFile(sessionId: String): File = File(sessionDir(sessionId), REPORT_FILE_NAME)

    open fun harFile(sessionId: String): File = File(sessionDir(sessionId), HAR_FILE_NAME)

    /** Notes of the requests that were open when the first frame was written. It stays in Devin and is not shared. */
    open fun startSnapshotFile(sessionId: String): File = File(sessionDir(sessionId), START_SNAPSHOT_FILE_NAME)

    @Synchronized
    open fun save(record: SessionRecord) {
        val dir = sessionDir(record.sessionId)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IllegalStateException("Cannot create session folder ${dir.path}")
        }
        // Written to a temporary file first, so a process that dies mid-write leaves the old record intact.
        val target = File(dir, RECORD_FILE_NAME)
        val temporary = File(dir, "$RECORD_FILE_NAME.tmp")
        temporary.writeText(record.toJson().toString())
        if (!temporary.renameTo(target)) {
            temporary.delete()
            throw IllegalStateException("Cannot save session record ${target.path}")
        }
    }

    @Synchronized
    open fun load(sessionId: String): SessionRecord? {
        val file = File(sessionDir(sessionId), RECORD_FILE_NAME)
        if (!file.exists()) return null
        return try {
            SessionRecord.fromJson(JSONObject(file.readText()))
        } catch (exception: Exception) {
            null
        }
    }

    /** Every session that has a record, newest request first. */
    @Synchronized
    open fun loadAll(): List<SessionRecord> =
        rootDir.listFiles { file -> file.isDirectory }.orEmpty()
            .mapNotNull { directory -> load(directory.name) }
            .sortedByDescending { it.requestedAtUtcMs }

    /** Deletes the record, the video and every other file of the session. */
    @Synchronized
    open fun delete(sessionId: String) {
        sessionDir(sessionId).deleteRecursively()
    }

    /** Deletes the video only: a session that recorded no frame keeps its record but has nothing to share. */
    @Synchronized
    open fun deleteVideo(sessionId: String) {
        videoFile(sessionId).delete()
    }

    @Synchronized
    open fun videoSizeBytes(sessionId: String): Long = videoFile(sessionId).takeIf { it.exists() }?.length() ?: 0L

    private companion object {
        private const val RECORD_FILE_NAME = "session.json"
        private const val VIDEO_FILE_NAME = "screen.mp4"
        private const val REPORT_FILE_NAME = "report.json"
        private const val HAR_FILE_NAME = "network.har"
        private const val START_SNAPSHOT_FILE_NAME = "pending_at_start.json"
    }
}
