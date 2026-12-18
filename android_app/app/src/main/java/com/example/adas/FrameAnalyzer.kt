package com.example.adas

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.example.adas.lane.LaneDetector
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
 * `KEEP_ONLY_LATEST`), while [EventRecorder] encoding runs asynchronously on a dedicated
 * single-thread worker with drop-oldest backpressure so JPEG compression never stalls
 * [InferenceEngine.detect].
 */
class FrameAnalyzer @JvmOverloads constructor(
    private val engine: InferenceEngine,
    private val session: Long,
    private val recorder: EventRecorder,
    private val main: Executor,
    private val viewModel: AdasViewModel,
    recorderExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "adas-recorder").apply { isDaemon = true }
    }
) : ImageAnalysis.Analyzer {

    private data class RecorderFrame(val bitmap: Bitmap, val timestampMs: Long)

    private val lanes = LaneDetector()
    private val rotateMatrix = Matrix()
    private var count = 0L
    private var reportedError = false

    private val recorderDispatcher = LatestFrameDispatcher<RecorderFrame>(
        executor = recorderExecutor,
        onProcess = ::recordFrame,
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

        // Hand off exclusive bitmap ownership to the background recorder worker.
        recorderDispatcher.submit(RecorderFrame(bitmap, now))
    }

    private fun recordFrame(frame: RecorderFrame) {
        try {
            recorder.offerFrame(session, frame.bitmap, frame.timestampMs)
        } finally {
            if (!frame.bitmap.isRecycled) {
                frame.bitmap.recycle()
            }
        }
    }

    /** Drops any queued frame and shuts down the recorder worker cleanly. */
    fun close() {
        recorderDispatcher.close()
    }

    private fun failed(error: Throwable) {
        if (!reportedError) Log.e("FrameAnalyzer", "Detection unavailable", error)
        reportedError = true
        main.execute { viewModel.cameraFailed(session) }
    }
}
