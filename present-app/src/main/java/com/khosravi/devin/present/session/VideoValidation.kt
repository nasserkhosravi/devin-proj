package com.khosravi.devin.present.session

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File

/**
 * Says whether a finished recording can be read as a video. A file counts as playable when
 * Android can open it and finds a video track in it. A file whose index was never written,
 * because the recorder was stopped before it could close the file, has no track to find.
 */
internal object VideoValidation {

    /** Whether [file] holds a video track that Android can read. */
    fun hasVideoTrack(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.path)
            (0 until extractor.trackCount).any { track ->
                extractor.getTrackFormat(track).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
        } catch (exception: Exception) {
            false
        } finally {
            runCatching { extractor.release() }
        }
    }
}
