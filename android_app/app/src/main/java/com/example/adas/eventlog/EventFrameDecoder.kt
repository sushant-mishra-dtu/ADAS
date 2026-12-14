package com.example.adas.eventlog

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Result of safely decoding a single JPEG frame for in-app playback. */
sealed interface FrameDecodeResult {
    data class Success(val bitmap: Bitmap) : FrameDecodeResult
    data class Error(val message: String) : FrameDecodeResult
}

/**
 * Decodes JPEG frames one at a time on [Dispatchers.IO] with bounded resolution
 * and file-size guards so corrupt, missing, or oversized files never crash playback.
 */
object EventFrameDecoder {

    private const val MAX_FRAME_BYTES = 10L * 1024L * 1024L
    private const val MAX_DECODE_EDGE_PX = 1280

    suspend fun decodeFrame(
        frame: SavedEventFrame,
        eventDir: File
    ): FrameDecodeResult = withContext(Dispatchers.IO) {
        val safeFile = EventLogRepository.resolveSafeFrameFile(eventDir, frame.fileName)
            ?: return@withContext FrameDecodeResult.Error("Blocked unsafe frame path")

        if (!safeFile.isFile || !safeFile.canRead()) {
            return@withContext FrameDecodeResult.Error("Frame file missing")
        }

        val sizeBytes = safeFile.length()
        if (sizeBytes <= 0L || sizeBytes > MAX_FRAME_BYTES) {
            return@withContext FrameDecodeResult.Error("Frame file invalid or too large")
        }

        try {
            val bounds = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            BitmapFactory.decodeFile(safeFile.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return@withContext FrameDecodeResult.Error("Unreadable JPEG frame")
            }

            var sampleSize = 1
            while (
                bounds.outWidth / sampleSize > MAX_DECODE_EDGE_PX ||
                bounds.outHeight / sampleSize > MAX_DECODE_EDGE_PX
            ) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = BitmapFactory.decodeFile(safeFile.absolutePath, decodeOpts)
                ?: return@withContext FrameDecodeResult.Error("Failed to decode JPEG frame")

            FrameDecodeResult.Success(bitmap)
        } catch (_: OutOfMemoryError) {
            FrameDecodeResult.Error("Out of memory decoding frame")
        } catch (_: Exception) {
            FrameDecodeResult.Error("Frame decode error")
        }
    }
}
