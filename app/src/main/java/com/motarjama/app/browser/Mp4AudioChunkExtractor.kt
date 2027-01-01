package com.motarjama.app.browser

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

data class ExtractedAudioChunk(
    val bytes: ByteArray,
    val mimeType: String,
    val actualStartMs: Long
)

/**
 * Extracts a lightweight audio-only MP4/M4A slice (e.g. 45 seconds) directly from an
 * HTTP/HTTPS MP4 stream using Android's built-in [MediaExtractor] + [MediaMuxer].
 *
 * Keeps upload size tiny (~350–700 KB per 45s instead of tens of MB of video) and requires
 * zero external libraries or FFmpeg binaries.
 */
object Mp4AudioChunkExtractor {
    private const val BUFFER_SIZE = 256 * 1024

    suspend fun extractChunk(
        context: Context,
        mp4Url: String,
        startMs: Long,
        durationMs: Long
    ): Result<ExtractedAudioChunk> = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        val tempFile = File.createTempFile("motarjama_chunk_", ".m4a", context.cacheDir)

        try {
            extractor.setDataSource(mp4Url, emptyMap())

            var audioTrackIndex = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    audioFormat = fmt
                    break
                }
            }

            if (audioTrackIndex == -1 || audioFormat == null) {
                return@withContext Result.failure(IllegalStateException("لا يوجد مسار صوتي في الفيديو"))
            }

            extractor.selectTrack(audioTrackIndex)
            val startUs = startMs.coerceAtLeast(0L) * 1000L
            val endUs = startUs + durationMs.coerceAtLeast(1000L) * 1000L

            if (startUs > 0L) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            }

            val actualStartUs = extractor.sampleTime.takeIf { it >= 0L } ?: startUs

            muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outTrackIndex = muxer.addTrack(audioFormat)
            muxer.start()

            val buffer = ByteBuffer.allocate(BUFFER_SIZE)
            val info = MediaCodec.BufferInfo()
            var wroteAnySample = false

            while (true) {
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                val sampleTimeUs = extractor.sampleTime
                if (sampleTimeUs < 0L || sampleTimeUs > endUs) break

                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = (sampleTimeUs - actualStartUs).coerceAtLeast(0L)
                info.flags = extractor.sampleFlags

                muxer.writeSampleData(outTrackIndex, buffer, info)
                wroteAnySample = true
                extractor.advance()
            }

            muxer.stop()
            muxer.release()
            muxer = null

            if (!wroteAnySample || tempFile.length() == 0L) {
                return@withContext Result.failure(IllegalStateException("انتهى الصوت أو تعذّر استخراج المقطع"))
            }

            val bytes = tempFile.readBytes()
            Result.success(
                ExtractedAudioChunk(
                    bytes = bytes,
                    mimeType = "audio/mp4",
                    actualStartMs = actualStartUs / 1000L
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
            try {
                tempFile.delete()
            } catch (_: Exception) {
            }
        }
    }
}
