package com.example.adas

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.example.adas.eventlog.EventLogLoadResult
import com.example.adas.eventlog.EventLogRepository
import com.example.adas.rec.EventRecorder
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** No camera permission or driving required. These exercise Android native code. */
class PipelineDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun bundledModelCanProcessTwoFramesWithReusedBuffers() {
        val engine = InferenceEngine(context)
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.GRAY)
            val first = engine.detect(bitmap)
            assertEquals(first.map { it.label }, engine.detect(bitmap).map { it.label })
        } finally {
            engine.close()
            bitmap.recycle()
        }
    }

    @Test fun benchmarkCpuVsGpuOnDevice() {
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.DKGRAY)
        try {
            for (accel in listOf(InferenceEngine.Accelerator.CPU, InferenceEngine.Accelerator.GPU)) {
                val engine = InferenceEngine(context, accelerator = accel)
                try {
                    // Warm up 3 frames, measure 15 frames.
                    repeat(3) { engine.detectWithLowConfidence(bitmap) }
                    repeat(15) { engine.detectWithLowConfidence(bitmap) }
                    android.util.Log.i(
                        "AdasBench",
                        "requested=$accel active=${engine.activeAccelerator} " +
                            "model=${engine.activeModelVersion} quantized=${engine.isQuantizedModel} " +
                            "avgMs=${"%.2f".format(engine.rollingAvgInferenceMs)}"
                    )
                    assertTrue(engine.rollingAvgInferenceMs > 0f)
                } finally {
                    engine.close()
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun recordedClipContainsOnlyMaskedFramesFromItsOwnSession() {
        val dir = File(context.cacheDir, "test-${UUID.randomUUID()}")
        val isolated = object : ContextWrapper(context) {
            override fun getFilesDir(): File = dir
        }
        val recorder = EventRecorder(isolated)
        val bitmap = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        try {
            val now = SystemClock.elapsedRealtime()
            recorder.begin(1)
            recorder.end(1, now)
            recorder.begin(2)
            recorder.offerFrame(1, bitmap, emptyList(), now)
            recorder.offerFrame(2, bitmap, listOf(RectF(0.2f, 0.2f, 0.8f, 0.8f)), now)
            recorder.toggleManual(now)
            recorder.toggleManual(now + 1)
            val result = runBlocking {
                withTimeout(10_000) { recorder.state.first { it.pending == 0 } }
            }
            assertEquals(result.lastError, 1, result.clipsWritten)
            val log = EventLogRepository.loadEvents(File(dir, "events")) as EventLogLoadResult.Success
            val frame = log.events.single().frames.single()
            val saved = BitmapFactory.decodeFile(frame.file.absolutePath)!!
            assertEquals(640, saved.width)
            assertTrue(Color.red(saved.getPixel(320, 240)) < 10)
            assertTrue(Color.red(saved.getPixel(10, 10)) > 240)
            saved.recycle()
        } finally {
            recorder.close()
            bitmap.recycle()
            dir.deleteRecursively()
        }
    }
}
