package com.khosravi.devin.present.session

import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Outcome of checking a session's video file.
 *
 * [Valid] means the track and its samples were read cleanly to end-of-stream and match the known
 * size and frame count. [Invalid] means conclusive evidence that the file cannot be read as the
 * finished recording (missing, empty, wrong size, truncated sample sequence, unreadable sample).
 * [Inconclusive] means the check itself could not finish (time budget exhausted, memory or other
 * resource limit, temporary I/O failure or an ambiguous extractor failure): nothing is known
 * against the file and it must never be deleted or degraded on this outcome alone.
 */
internal sealed interface VideoValidationResult {
    data object Valid : VideoValidationResult
    data class Invalid(val reason: String) : VideoValidationResult
    data class Inconclusive(val reason: String) : VideoValidationResult
}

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
     * Every readable sample on the video track is walked through to clean EOF. Only conclusive
     * evidence of a broken file returns [VideoValidationResult.Invalid]; running out of time,
     * memory or buffer budget, or hitting a temporary I/O or ambiguous extractor error returns
     * [VideoValidationResult.Inconclusive] so callers never destroy good evidence.
     *
     * Limits: this validates the container's readable sample sequence and byte count, not a full
     * H.264 decode or a cryptographic hash. Two files of the exact same length whose later sample
     * bytes were overwritten without upsetting the reader can only be told apart by a checksum or decode.
     */
    fun validate(file: File, expectedSizeBytes: Long = 0L, expectedFrameCount: Int = 0): VideoValidationResult {
        val extractor = MediaExtractor()
        return try {
            val exists = file.isFile
            val length = if (exists) file.length() else 0L

            try {
                if (exists && length > 0L) extractor.setDataSource(file.path)
            } catch (exception: IllegalArgumentException) {
                return VideoValidationResult.Invalid("MediaExtractor rejected the container: ${exception.message}")
            } catch (exception: IOException) {
                Log.w(TAG, "Temporary I/O failure opening ${file.path}: ${exception.message}")
                return VideoValidationResult.Inconclusive("I/O failure opening video: ${exception.message}")
            } catch (exception: Exception) {
                Log.w(TAG, "Ambiguous extractor failure opening ${file.path}: ${exception.javaClass.simpleName}")
                return VideoValidationResult.Inconclusive("Extractor failure opening video: ${exception.javaClass.simpleName}")
            }

            if (!exists) return VideoValidationResult.Invalid("Video file is missing.")
            if (length == 0L) return VideoValidationResult.Invalid("Video file is empty.")
            if (expectedSizeBytes > 0L && length != expectedSizeBytes) {
                return VideoValidationResult.Invalid("Video size $length differs from finalized size $expectedSizeBytes.")
            }

            val videoTrackIndex = (0 until extractor.trackCount).firstOrNull { candidate ->
                extractor.getTrackFormat(candidate).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
                ?: return VideoValidationResult.Invalid("File has no video track.")

            try {
                extractor.selectTrack(videoTrackIndex)
            } catch (exception: Exception) {
                return VideoValidationResult.Inconclusive("Could not select video track: ${exception.javaClass.simpleName}")
            }
            hasAllReadableSamples(extractor, extractor.getTrackFormat(videoTrackIndex), expectedFrameCount)
        } catch (exception: OutOfMemoryError) {
            Log.w(TAG, "Out of memory validating ${file.path}")
            VideoValidationResult.Inconclusive("Out of memory during video validation.")
        } catch (exception: IllegalArgumentException) {
            VideoValidationResult.Invalid("Malformed track format: ${exception.message}")
        } catch (exception: Exception) {
            Log.w(TAG, "Video track check hit an ambiguous error for ${file.path}: ${exception.javaClass.simpleName}", exception)
            VideoValidationResult.Inconclusive("Ambiguous validation error: ${exception.javaClass.simpleName}")
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Non-destructive availability check kept for callers that only want a boolean. Never use a
     * `false` from this convenience alone to delete media; destructive callers use [validate].
     */
    fun hasVideoTrack(file: File, expectedSizeBytes: Long = 0L, expectedFrameCount: Int = 0): Boolean =
        validate(file, expectedSizeBytes, expectedFrameCount) is VideoValidationResult.Valid

    private fun hasAllReadableSamples(
        extractor: MediaExtractor,
        format: MediaFormat,
        expectedFrameCount: Int,
    ): VideoValidationResult {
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
        var buffer = try {
            ByteBuffer.allocate(bufferCapacity)
        } catch (exception: OutOfMemoryError) {
            return VideoValidationResult.Inconclusive("Out of memory allocating sample buffer.")
        }
        val deadlineMs = SystemClock.elapsedRealtime() + MAX_VALIDATION_WALL_MS
        var samplesRead = 0
        var retriedWithMaxBuffer = false

        while (true) {
            if (SystemClock.elapsedRealtime() > deadlineMs) {
                return VideoValidationResult.Inconclusive("Video validation exceeded its $MAX_VALIDATION_WALL_MS ms budget after $samplesRead samples.")
            }
            val sampleSize = try {
                buffer.clear()
                extractor.readSampleData(buffer, 0)
            } catch (exception: IllegalArgumentException) {
                // A single sample larger than the default buffer: retry once with the maximum bounded buffer.
                if (retriedWithMaxBuffer || bufferCapacity >= MAX_SAMPLE_BUFFER_BYTES) {
                    return VideoValidationResult.Inconclusive("A sample exceeds the maximum readable buffer.")
                }
                retriedWithMaxBuffer = true
                bufferCapacity = MAX_SAMPLE_BUFFER_BYTES
                buffer = try {
                    ByteBuffer.allocate(bufferCapacity)
                } catch (oom: OutOfMemoryError) {
                    return VideoValidationResult.Inconclusive("Out of memory allocating maximum sample buffer.")
                }
                try {
                    buffer.clear()
                    extractor.readSampleData(buffer, 0)
                } catch (second: IllegalArgumentException) {
                    return VideoValidationResult.Inconclusive("Sample still could not be read within the maximum buffer.")
                } catch (oom: OutOfMemoryError) {
                    return VideoValidationResult.Inconclusive("Out of memory reading sample.")
                } catch (second: Exception) {
                    return VideoValidationResult.Inconclusive("Ambiguous failure reading sample after buffer retry: ${second.javaClass.simpleName}")
                }
            } catch (exception: OutOfMemoryError) {
                return VideoValidationResult.Inconclusive("Out of memory reading sample.")
            } catch (exception: Exception) {
                // Temporary I/O failures and ambiguous extractor errors are not proof of corruption.
                return VideoValidationResult.Inconclusive("Could not read sample ${samplesRead + 1}: ${exception.javaClass.simpleName}")
            }
            // readSampleData returns -1 (or 0) when there is no readable sample at the current position.
            if (sampleSize <= 0) {
                return VideoValidationResult.Invalid("Readable sample sequence ended at sample ${samplesRead + 1}.")
            }
            if (extractor.sampleTime < 0L) {
                return VideoValidationResult.Invalid("Sample ${samplesRead + 1} has a negative timestamp before end-of-stream.")
            }
            samplesRead++

            val advanced = try {
                extractor.advance()
            } catch (exception: OutOfMemoryError) {
                return VideoValidationResult.Inconclusive("Out of memory advancing extractor.")
            } catch (exception: IllegalArgumentException) {
                return VideoValidationResult.Inconclusive("Ambiguous extractor advance failure: ${exception.message}")
            } catch (exception: Exception) {
                return VideoValidationResult.Inconclusive("Ambiguous extractor advance failure: ${exception.javaClass.simpleName}")
            }
            if (!advanced) {
                // Clean EOF reports no further sample time; a stalled extractor with a non-negative
                // timestamp has stopped prematurely rather than reaching the end of the track.
                val endTime = try {
                    extractor.sampleTime
                } catch (exception: Exception) {
                    return VideoValidationResult.Inconclusive("Could not read end-of-stream timestamp.")
                }
                if (endTime >= 0L) return VideoValidationResult.Invalid("Extractor stalled at timestamp $endTime before end-of-stream.")
                if (expectedFrameCount > 0 && samplesRead < expectedFrameCount) {
                    return VideoValidationResult.Invalid("Only $samplesRead samples readable, expected $expectedFrameCount.")
                }
                return VideoValidationResult.Valid
            }
            if (extractor.sampleTime < 0L) {
                return VideoValidationResult.Invalid("Extractor reported a negative timestamp mid-track after $samplesRead samples.")
            }
            if (samplesRead > MAX_SAMPLE_COUNT) {
                return VideoValidationResult.Inconclusive("Sample count exceeded the safety limit of $MAX_SAMPLE_COUNT.")
            }
        }
    }

    private const val TAG = "VideoValidation"
    private const val DEFAULT_SAMPLE_BUFFER_BYTES = 4 * 1024 * 1024
    private const val MIN_SAMPLE_BUFFER_BYTES = 64 * 1024
    private const val MAX_SAMPLE_BUFFER_BYTES = 16 * 1024 * 1024
    private const val MAX_VALIDATION_WALL_MS = 15_000L
    private const val MAX_SAMPLE_COUNT = 1_000_000
}
