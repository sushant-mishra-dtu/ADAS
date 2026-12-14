package com.example.adas

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.example.adas.lane.LaneDetector
import com.example.adas.privacy.FaceBlurrer
import com.example.adas.rec.EventRecorder
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Single-slot drop-oldest dispatcher backed by a single-thread [executor].
 *
 * When a new item arrives while the worker is busy and an unstarted item is waiting,
 * the waiting item is displaced immediately and handed to [onDrop] on the caller thread.
 * Ownership is transferred atomically via [pending] so each submitted item is passed to
 * either [onProcess] or [onDrop] exactly once.
 */
internal class LatestFrameDispatcher<T : Any>(
    private val executor: ExecutorService,
    private val onProcess: (T) -> Unit,
    private val onDrop: (T) -> Unit = {}
) {
    private val pending = AtomicReference<T?>(null)
    private val scheduled = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    /** Enqueues [item] for processing, dropping any older unstarted item. */
    fun submit(item: T): Boolean {
        if (closed.get()) {
            onDrop(item)
            return false
        }
        val displaced = pending.getAndSet(item)
        if (displaced != null) {
            onDrop(displaced)
        }
        if (closed.get()) {
            pending.getAndSet(null)?.let(onDrop)
            return false
        }
        scheduleDrain()
        return true
    }

    private fun scheduleDrain() {
        if (scheduled.compareAndSet(false, true)) {
            try {
                executor.execute(::drainLoop)
            } catch (_: RejectedExecutionException) {
                scheduled.set(false)
                pending.getAndSet(null)?.let(onDrop)
            }
        }
    }

    private fun drainLoop() {
        try {
            while (!closed.get()) {
                val item = pending.getAndSet(null) ?: break
                try {
                    onProcess(item)
                } catch (_: Throwable) {
                    // Caller handles/logs processing errors; keep the drain worker alive.
                }
            }
        } finally {
            scheduled.set(false)
            if (!closed.get() && pending.get() != null) {
                scheduleDrain()
            } else if (closed.get()) {
                pending.getAndSet(null)?.let(onDrop)
            }
        }
    }

    /** Drops any unstarted pending frame and shuts down the underlying [executor]. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        pending.getAndSet(null)?.let(onDrop)
        executor.shutdown()
    }
}

/**
 * CameraX frame analyzer.
 *
 * Object detection and lane sampling run on CameraX's analysis executor (which uses
 * `KEEP_ONLY_LATEST`), while [FaceBlurrer] + [EventRecorder] encoding run asynchronously
 * on a dedicated single-thread worker with drop-oldest backpressure so privacy masking
 * and JPEG compression never stall [InferenceEngine.detect].
 */
class FrameAnalyzer @JvmOverloads constructor(
    private val engine: InferenceEngine,
    private val session: Long,
    private val recorder: EventRecorder,
    private val main: Executor,
    private val viewModel: AdasViewModel,
    privacyExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "adas-privacy-recorder").apply { isDaemon = true }
    }
) : ImageAnalysis.Analyzer {

    private data class PrivacyFrame(
        val session: Long,
        val bitmap: Bitmap,
        val personBoxes: List<RectF>,
        val timestampMs: Long
    )

    private val faces = FaceBlurrer()
    private val lanes = LaneDetector()
    private val rotateMatrix = Matrix()
    private var count = 0L
    private var reportedError = false

    private val privacyDispatcher = LatestFrameDispatcher<PrivacyFrame>(
        executor = privacyExecutor,
        onProcess = ::processPrivacyFrame,
        onDrop = { dropped ->
            if (!dropped.bitmap.isRecycled) {
                dropped.bitmap.recycle()
            }
        }
    )

    override fun analyze(image: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        var bitmap: Bitmap? = null
        val batch: DetectionBatch
        try {
            bitmap = try {
                val rotation = image.imageInfo.rotationDegrees
                val raw = image.toBitmap()
                if (rotation == 0) {
                    raw
                } else {
                    rotateMatrix.reset()
                    rotateMatrix.postRotate(rotation.toFloat())
                    val rotated = Bitmap.createBitmap(
                        raw, 0, 0, raw.width, raw.height, rotateMatrix, true
                    )
                    if (rotated !== raw && !raw.isRecycled) {
                        raw.recycle()
                    }
                    rotated
                }
            } finally {
                image.close()
            }
            batch = engine.detectWithLowConfidence(bitmap)
            reportedError = false
        } catch (e: Exception) {
            if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
            return failed(e)
        } catch (e: LinkageError) {
            if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
            return failed(e)
        }

        val results = batch.high
        val aspect = bitmap.width.toFloat() / bitmap.height
        val info = AdasViewModel.InferenceRuntimeInfo(
            modelVersion = engine.activeModelVersion,
            accelerator = engine.activeAccelerator,
            isQuantized = engine.isQuantizedModel,
            inputWidth = engine.activeInputWidth,
            inputHeight = engine.activeInputHeight,
            avgInferenceMs = engine.rollingAvgInferenceMs
        )
        main.execute {
            viewModel.updateInferenceInfo(session, info)
            viewModel.onDetection(session, now, aspect, results, batch.low)
        }
        if (count++ % 3 == 0L) {
            val lane = try {
                val (left, right) = lanes.detect(bitmap)
                left to right.takeIf { lanes.isPlausibleLane(left, right) }
            } catch (e: Exception) {
                Log.w("FrameAnalyzer", "Lane analysis failed", e)
                null to null
            }
            main.execute { viewModel.updateLane(session, lane.first, lane.second) }
        }

        val personBoxes = results.mapNotNull {
            if (it.label == "person" || it.label == "rider") RectF(it.boundingBox) else null
        }
        // Hand off exclusive bitmap ownership to the background privacy/recorder worker.
        privacyDispatcher.submit(PrivacyFrame(session, bitmap, personBoxes, now))
    }

    private fun processPrivacyFrame(frame: PrivacyFrame) {
        try {
            // Inspect every stored frame. Mask detected road users too, including profiles
            // that the frontal face detector can miss. Never store a frame on analysis error.
            val boxes = try {
                faces.detect(frame.bitmap)
            } catch (e: Exception) {
                Log.w("FrameAnalyzer", "Masking failed", e)
                recorder.frameUnavailable(frame.session)
                return
            } catch (e: LinkageError) {
                Log.w("FrameAnalyzer", "Masking failed", e)
                recorder.frameUnavailable(frame.session)
                return
            }
            main.execute { viewModel.updateFaceBoxes(frame.session, boxes) }
            val masks = if (frame.personBoxes.isEmpty()) boxes else boxes + frame.personBoxes
            recorder.offerFrame(frame.session, frame.bitmap, masks, frame.timestampMs)
        } finally {
            if (!frame.bitmap.isRecycled) {
                frame.bitmap.recycle()
            }
        }
    }

    /** Drops any queued unredacted frame and shuts down the privacy/recorder worker cleanly. */
    fun close() {
        privacyDispatcher.close()
    }

    private fun failed(error: Throwable) {
        if (!reportedError) Log.e("FrameAnalyzer", "Detection unavailable", error)
        reportedError = true
        main.execute { viewModel.cameraFailed(session) }
    }
}
