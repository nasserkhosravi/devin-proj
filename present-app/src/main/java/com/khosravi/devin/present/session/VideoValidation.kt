package com.khosravi.devin.present.session

import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * Whether a video file Devin wrote can actually be read by Android, not merely opened.
 *
 * `MediaExtractor.setDataSource` succeeds on a file whose MP4 header is intact even when the
 * frames after the header are truncated or unreadable. A non-empty file whose first video track
 * cannot give up a readable sample must never be reported as playable.
 */
internal object VideoValidation {

    /**
     * Checks that [file] holds a readable video track and, when known, matches the finalized
     * [expectedSizeBytes] byte count and [expectedFrameCount] frame count recorded when the video
     * was closed. A non-positive [expectedSizeBytes] or [expectedFrameCount] marks a legacy
     * record whose value is not known and skips that comparison.
     *
     * Every readable sample on the video track is walked through to clean EOF: a reader exception
     * on a later sample, an early end of samples, or an `advance()` that stops without reaching
     * end-of-stream is rejected. One reusable buffer bounded by [MAX_SAMPLE_BUFFER_BYTES] keeps
     * memory bounded; call off the UI thread, as a long video takes time to read.
     *
     * Limits: this validates the container's readable sample sequence and byte count, not a full
     * H.264 decode or a cryptographic hash. Two files of the exact same length whose later sample
     * bytes were overwritten without upsetting the reader can only be told apart by a checksum or decode.
     */
    fun hasVideoTrack(file: File, expectedSizeBytes: Long = 0L, expectedFrameCount: Int = 0): Boolean {
        if (!file.isFile) return false
        val length = file.length()
        if (length == 0L) return false

        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.path)
            val track = (0 until extractor.trackCount).firstOrNull { candidate ->
                extractor.getTrackFormat(candidate).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: return false
            extractor.selectTrack(track)
            val sizeMatches = expectedSizeBytes <= 0L || length == expectedSizeBytes
            hasAllReadableSamples(extractor, extractor.getTrackFormat(track), expectedFrameCount, sizeMatches)
        } catch (exception: Exception) {
            Log.w(TAG, "Video track check failed for ${file.path}: ${exception.javaClass.simpleName}", exception)
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun hasAllReadableSamples(
        extractor: MediaExtractor,
        format: MediaFormat,
        expectedFrameCount: Int,
        sizeMatches: Boolean = true,
    ): Boolean {
        val declaredMaxInput = try {
            if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else {
                DEFAULT_SAMPLE_BUFFER_BYTES
            }
        } catch (exception: Exception) {
            DEFAULT_SAMPLE_BUFFER_BYTES
        }
        var bufferCapacity = declaredMaxInput.coerceIn(MIN_SAMPLE_BUFFER_BYTES, MAX_SAMPLE_BUFFER_BYTES)
        var buffer = ByteBuffer.allocate(bufferCapacity)
        val deadlineMs = SystemClock.elapsedRealtime() + MAX_VALIDATION_WALL_MS
        var samplesRead = 0
        var retriedWithMaxBuffer = false

        while (true) {
            if (SystemClock.elapsedRealtime() > deadlineMs) return false
            val sampleSize = try {
                buffer.clear()
                extractor.readSampleData(buffer, 0)
            } catch (exception: IllegalArgumentException) {
                // A single sample larger than the default buffer: retry once with the maximum bounded buffer.
                if (retriedWithMaxBuffer || bufferCapacity >= MAX_SAMPLE_BUFFER_BYTES) return false
                retriedWithMaxBuffer = true
                bufferCapacity = MAX_SAMPLE_BUFFER_BYTES
                buffer = ByteBuffer.allocate(bufferCapacity)
                try {
                    buffer.clear()
                    extractor.readSampleData(buffer, 0)
                } catch (second: Exception) {
                    return false
                }
            } catch (exception: Exception) {
                // A later sample that cannot be read means the video is not playable in full.
                return false
            }
            // readSampleData returns -1 (or 0) when there is no readable sample at the current position.
            if (sampleSize <= 0) return false
            if (extractor.sampleTime < 0L) return false
            samplesRead++

            val advanced = try {
                extractor.advance()
            } catch (exception: Exception) {
                return false
            }
            if (!advanced) {
                // Clean EOF reports no further sample time; a stalled extractor with a non-negative
                // timestamp has stopped prematurely rather than reaching the end of the track.
                val endTime = try {
                    extractor.sampleTime
                } catch (exception: Exception) {
                    return false
                }
                if (endTime >= 0L) return false
                if (!sizeMatches) return false
                if (expectedFrameCount > 0 && samplesRead < expectedFrameCount) return false
                return true
            }
            if (extractor.sampleTime < 0L) return false
            if (samplesRead > MAX_SAMPLE_COUNT) return false
        }
    }

    private const val TAG = "VideoValidation"
    private const val DEFAULT_SAMPLE_BUFFER_BYTES = 4 * 1024 * 1024
    private const val MIN_SAMPLE_BUFFER_BYTES = 64 * 1024
    private const val MAX_SAMPLE_BUFFER_BYTES = 16 * 1024 * 1024
    private const val MAX_VALIDATION_WALL_MS = 15_000L
    private const val MAX_SAMPLE_COUNT = 1_000_000
}
