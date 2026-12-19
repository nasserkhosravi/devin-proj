package com.khosravi.devin.present.session

import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * Says whether a finished recording can be read as a video. A file counts as playable when
 * Android can open it, finds a video track in it, and can read a first sample of that track.
 * A file whose index was never written, because the recorder was stopped before it could close
 * the file, has no track to find; one that was closed before any frame was written has a track
 * without a sample.
 */
internal object VideoValidation {

    /** Size of the buffer a frame is read into, when the track does not say how large its frames are. */
    private const val DEFAULT_SAMPLE_BUFFER_BYTES = 4 * 1024 * 1024

    /** The most that is read into, whatever the track says of its frames. */
    private const val MAX_SAMPLE_BUFFER_BYTES = 16 * 1024 * 1024

    /** Whether [file] holds a video track with a frame that Android can read. */
    fun hasVideoTrack(file: File): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).firstOrNull { candidate ->
                extractor.getTrackFormat(candidate).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return false
            extractor.selectTrack(track)
            hasSample(extractor, extractor.getTrackFormat(track))
        } catch (exception: Exception) {
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Whether a sample of the selected track can be read. A track without a sample, as a file
     * whose encoder failed before its first frame, ends the track at once.
     *
     * Android refusing to hand out a sample, as into a buffer it finds too small, is not taken
     * for an empty file: the track was found and the file is given the benefit of the doubt, as
     * it was before samples were read. Only a track that ends before its first sample is rejected.
     */
    private fun hasSample(extractor: MediaExtractor, format: MediaFormat): Boolean = try {
        // The track says how large its largest sample is: a buffer of that size takes any frame.
        val largestSample = if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0
        val bufferBytes = largestSample.takeIf { it > 0 }?.coerceAtMost(MAX_SAMPLE_BUFFER_BYTES) ?: DEFAULT_SAMPLE_BUFFER_BYTES
        val buffer = ByteBuffer.allocateDirect(bufferBytes)
        extractor.readSampleData(buffer, 0) >= 0 && extractor.sampleTime >= 0L
    } catch (exception: Exception) {
        Log.w("VideoValidation", "A frame of the video could not be read; its track is taken as found", exception)
        true
    }
}
