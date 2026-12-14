package com.example.adas.dms

import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.facemesh.FaceMeshDetection
import com.google.mlkit.vision.facemesh.FaceMeshDetectorOptions
import java.util.concurrent.TimeUnit

/** Opt-in front camera. No driver image is recorded or passed to the road recorder. */
class DriverAnalyzer(
    private val onSample: (FaceLandmarks?, Long) -> Unit,
    private val onError: () -> Unit
) : ImageAnalysis.Analyzer {
    private val detector = lazy { FaceMeshDetection.getClient(FaceMeshDetectorOptions.Builder().build()) }
    private var lastTime = -100L

    override fun analyze(image: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        try {
            if (now - lastTime < 80L) return
            lastTime = now
            val rotation = image.imageInfo.rotationDegrees
            val input = InputImage.fromBitmap(image.toBitmap(), rotation)
            val faces = Tasks.await(detector.value.process(input), 2, TimeUnit.SECONDS)
            // Do not pick a passenger when multiple faces are visible.
            val face = faces.singleOrNull()
            val points = face?.allPoints?.sortedBy { it.index }?.map {
                Landmark(it.position.x, it.position.y)
            }
            // Pixel coordinates preserve the same scale for both axes in the eye/mouth ratios.
            onSample(points?.let(::FaceLandmarks)?.takeIf { it.isUsable }, now)
        } catch (_: Exception) {
            onError()
        } catch (_: LinkageError) {
            onError()
        } finally {
            image.close()
        }
    }

    fun close() {
        if (detector.isInitialized()) detector.value.close()
    }
}
