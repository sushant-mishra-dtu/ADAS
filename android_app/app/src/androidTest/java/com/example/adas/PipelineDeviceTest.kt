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
import com.example.adas.upload.AnomalyPacket
import com.example.adas.upload.DetectionSummary
import com.example.adas.upload.UploadClient
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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

    @Test fun liveAdbReverseOtaSyncAndClipUpload() {
        val baseUrl = "http://localhost:8137"
        val apiKey = "a55-demo"
        val reachable = runCatching {
            val conn = (URL("$baseUrl/health").openConnection() as HttpURLConnection).apply {
                connectTimeout = 1_500
                readTimeout = 1_500
            }
            try {
                conn.responseCode == 200
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
        assumeTrue("Local flywheel server not bridged on $baseUrl", reachable)

        val client = UploadClient(context)
        assertTrue("Expected unmetered Wi-Fi for selective upload", client.canUpload())

        // 1. Live OTA model sync: GET /models/latest -> download -> SHA-256 verify -> install in filesDir/models/
        val synced = runBlocking { client.syncModel("$baseUrl/models/latest", apiKey) }
        assertTrue("OTA model sync failed", synced)

        // Verify InferenceEngine loads the freshly synced OTA model and runs cleanly.
        val engine = InferenceEngine(context)
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.DKGRAY)
            engine.detectWithLowConfidence(bitmap)
            assertEquals("v1.1.0-idd-int8", engine.activeModelVersion)
            assertTrue("Expected INT8 quantized flag for v1.1.0-idd-int8", engine.isQuantizedModel)
            android.util.Log.i(
                "AdasFlywheel",
                "OTA loaded version=${engine.activeModelVersion} accel=${engine.activeAccelerator} " +
                    "quantized=${engine.isQuantizedModel} avgMs=${"%.2f".format(engine.rollingAvgInferenceMs)}"
            )
        } finally {
            engine.close()
            bitmap.recycle()
        }

        // 2. Live redacted road-clip upload: pick a current-schema redacted clip from filesDir/events/ -> POST /ingest/clip
        val eventsDir = File(context.filesDir, "events")
        val clipDir = eventsDir.listFiles()
            ?.sortedByDescending { it.lastModified() }
            ?.firstOrNull {
                it.isDirectory && !it.name.startsWith(".") &&
                    File(it, "event.json").let { mf ->
                        mf.isFile && mf.readText().contains("best-effort-face-masking")
                    }
            }
        assertTrue("No redacted clip found in ${eventsDir.absolutePath}", clipDir != null)
        val packet = AnomalyPacket(
            timestampMs = System.currentTimeMillis(),
            deviceModel = android.os.Build.MODEL,
            speedKmh = 42,
            detections = listOf(DetectionSummary("car", 0.78f))
        )
        val uploaded = runBlocking {
            client.uploadClip(clipDir!!, packet, "$baseUrl/ingest", apiKey, maxKeyframes = 3)
        }
        assertTrue("Clip upload failed for ${clipDir!!.name}", uploaded)
        android.util.Log.i("AdasFlywheel", "Uploaded real redacted clip=${clipDir.name} to $baseUrl/ingest/clip")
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
