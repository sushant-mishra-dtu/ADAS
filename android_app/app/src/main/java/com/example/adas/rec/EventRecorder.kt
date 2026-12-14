package com.example.adas.rec

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** Only buffer mutations take the lock. Encoding runs on the camera worker and disk IO on a writer. */
class EventRecorder(context: Context) {
    data class RecorderState(
        val isRecording: Boolean = false,
        val pending: Int = 0,
        val clipsWritten: Int = 0,
        val lastError: String? = null
    )

    private data class Frame(val jpeg: ByteArray, val masks: Int)
    private val buffer = EventBuffer<Frame>()
    private val events = File(context.filesDir, "events")
    private val _state = MutableStateFlow(RecorderState())
    val state = _state.asStateFlow()
    private var activeSession: Long? = null
    private val writer = ThreadPoolExecutor(
        1, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue(2)
    ).apply { allowCoreThreadTimeOut(true) }

    @Synchronized fun begin(session: Long) {
        check(activeSession == null)
        activeSession = session
    }

    @Synchronized fun end(session: Long, now: Long) {
        if (session != activeSession) return
        activeSession = null
        publish(buffer.endSession(now))
    }

    @Synchronized fun interrupt(session: Long, now: Long) {
        if (session == activeSession) publish(buffer.endSession(now))
    }

    @Synchronized fun trigger(reason: String, now: Long) {
        if (activeSession != null && buffer.trigger(reason, now)) publish(null)
    }

    @Synchronized fun toggleManual(now: Long) {
        if (activeSession != null) publish(buffer.toggleManual(now))
    }

    fun offerFrame(session: Long, bitmap: Bitmap, boxes: List<RectF>, time: Long) {
        val frame = try {
            Frame(encode(bitmap, boxes), boxes.size)
        } catch (e: Exception) {
            Log.w("EventRecorder", "Frame dropped", e)
            frameUnavailable(session)
            return
        }
        synchronized(this) {
            if (session != activeSession) return
            val clip = buffer.add(frame, time)
            if (clip != null) publish(clip)
        }
    }

    @Synchronized fun frameUnavailable(session: Long) {
        if (session == activeSession) {
            _state.update { it.copy(lastError = "Recording frame skipped") }
        }
    }

    private fun publish(clip: Clip<Frame>?) {
        _state.update { it.copy(isRecording = buffer.isRecording) }
        if (clip == null) return
        if (clip.frames.isEmpty()) {
            _state.update { it.copy(lastError = "No frames to save") }
            return
        }
        val epoch = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - clip.triggeredAtMs)
        _state.update { it.copy(pending = it.pending + 1) }
        try {
            writer.execute {
                try {
                    persist(clip, epoch)
                    _state.update {
                        it.copy(pending = it.pending - 1, clipsWritten = it.clipsWritten + 1, lastError = null)
                    }
                } catch (e: Exception) {
                    Log.e("EventRecorder", "Clip write failed", e)
                    val message = if (e is LowStorage) "Storage low · clip lost" else "Clip save failed"
                    _state.update { it.copy(pending = it.pending - 1, lastError = message) }
                }
            }
        } catch (_: RejectedExecutionException) {
            _state.update { it.copy(pending = it.pending - 1, lastError = "Save queue full · clip lost") }
        }
    }

    private val mask = Paint().apply { color = Color.BLACK }

    private fun encode(source: Bitmap, boxes: List<RectF>): ByteArray {
        val scale = minOf(1f, 640f / maxOf(source.width, source.height))
        val w = (source.width * scale).roundToInt().coerceAtLeast(1)
        val h = (source.height * scale).roundToInt().coerceAtLeast(1)
        val working = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(working)
            canvas.drawBitmap(source, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), null)
            for (box in boxes) {
                canvas.drawRect(box.left*w, box.top*h, box.right*w, box.bottom*h, mask)
            }
            return ByteArrayOutputStream().use {
                check(working.compress(Bitmap.CompressFormat.JPEG, 70, it))
                it.toByteArray()
            }
        } finally {
            working.recycle()
        }
    }

    private class LowStorage : java.io.IOException()

    private fun persist(clip: Clip<Frame>, epoch: Long) {
        check(events.isDirectory || events.mkdirs())
        // Preserve existing evidence when space is low. Never evict a saved clip automatically.
        val bytes = clip.frames.sumOf { it.payload.jpeg.size.toLong() }
        if (events.usableSpace < bytes + 64L * 1024 * 1024) throw LowStorage()
        val id = "$epoch-${UUID.randomUUID()}"
        val temp = File(events, ".$id")
        check(temp.mkdir())
        try {
            val index = JSONArray()
            clip.frames.forEachIndexed { i, frame ->
                val name = "frame_%04d.jpg".format(Locale.ROOT, i)
                File(temp, name).writeBytes(frame.payload.jpeg)
                index.put(JSONObject().put("file", name).put("tMs", frame.tMs)
                    .put("masksApplied", frame.payload.masks))
            }
            val manifest = JSONObject()
                .put("reason", clip.reason)
                .put("triggeredAtMs", clip.triggeredAtMs)
                .put("capturedAtEpochMs", epoch)
                .put("frameCount", clip.frameCount)
                .put("durationMs", clip.durationMs)
                .put("redaction", "best-effort-face-masking")
                .put("format", "jpeg-sequence")
                .put("frames", index)
            File(temp, "event.json").writeText(manifest.toString())
            check(temp.renameTo(File(events, id)))
        } finally {
            if (temp.exists()) temp.deleteRecursively()
        }
    }

    fun close() = writer.shutdown()
}
