package com.example.adas

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.roundToInt
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Tensor
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate

/**
 * Normalized [0, 1] region of interest within a source camera frame.
 *
 * When supplied to [InferenceEngine], preprocessing crops to this region before
 * letterboxing into the model's input tensor and maps output boxes back to
 * full-frame [0, 1] coordinates.
 */
data class NormalizedRoi(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    init {
        require(left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f) {
            "ROI coordinates must be in [0, 1]: $this"
        }
        require(right > left && bottom > top) {
            "ROI must have positive width and height: $this"
        }
    }
}

/**
 * Two-tier detection result from a single forward pass for trackers (e.g. ByteTrack)
 * that associate low-confidence detections with existing tracks.
 */
data class DetectionBatch(
    val high: List<Detection>,
    val low: List<Detection>
)

/** Tensor channel ordering supported by [InferenceEngine]. */
enum class TensorLayout {
    NCHW,
    NHWC
}

/** Pure-Kotlin normalized [0, 1] box used for unit-testable geometry and NMS. */
internal data class NormalizedBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

/** Pure-Kotlin parsed detection before conversion to Android [Detection]. */
internal data class RawDetection(
    val label: String,
    val confidence: Float,
    val box: NormalizedBox
)

/** Pure-Kotlin two-tier parsed detections. */
internal data class RawDetectionBatch(
    val high: List<RawDetection>,
    val low: List<RawDetection>
)

/** Resolved input tensor dimensions and channel ordering. */
internal data class InputSpec(
    val width: Int,
    val height: Int,
    val layout: TensorLayout
)

/** Resolved output tensor layout and class/anchor counts. */
internal data class OutputSpec(
    val numClasses: Int,
    val numAnchors: Int,
    val featuresFirst: Boolean
) {
    val numFeatures: Int get() = 4 + numClasses
}

/**
 * Pixel-exact crop + letterbox transform used during preprocessing and inverted
 * when mapping model output coordinates back to full-frame [0, 1] space.
 */
internal data class LetterboxTransform(
    val padX: Float,
    val padY: Float,
    val contentW: Float,
    val contentH: Float,
    val targetW: Int,
    val targetH: Int,
    val srcLeftPx: Int,
    val srcTopPx: Int,
    val srcRightPx: Int,
    val srcBottomPx: Int,
    val roiLeft: Float,
    val roiTop: Float,
    val roiWidth: Float,
    val roiHeight: Float
)

/** Inspects a 4D TFLite input tensor shape (`[1, 3, H, W]` or `[1, H, W, 3]`). */
internal fun inspectInputShape(
    shape: IntArray,
    expectedWidth: Int? = null,
    expectedHeight: Int? = null
): InputSpec {
    require(shape.size == 4 && shape[0] == 1) {
        "Expected 4D input tensor with batch=1, got ${shape.contentToString()}"
    }
    val layout: TensorLayout
    val height: Int
    val width: Int
    when {
        shape[1] == 3 && shape[3] != 3 -> {
            layout = TensorLayout.NCHW
            height = shape[2]
            width = shape[3]
        }
        shape[3] == 3 && shape[1] != 3 -> {
            layout = TensorLayout.NHWC
            height = shape[1]
            width = shape[2]
        }
        shape[1] == 3 -> {
            layout = TensorLayout.NCHW
            height = expectedHeight ?: shape[2]
            width = expectedWidth ?: shape[3]
        }
        shape[3] == 3 -> {
            layout = TensorLayout.NHWC
            height = expectedHeight ?: shape[1]
            width = expectedWidth ?: shape[2]
        }
        else -> throw IllegalArgumentException("Unsupported 3-channel input shape: ${shape.contentToString()}")
    }
    require(width > 0 && height > 0) {
        "Invalid input tensor dimensions ${width}x${height} from ${shape.contentToString()}"
    }
    return InputSpec(width = width, height = height, layout = layout)
}

/** Inspects a 3D YOLO output tensor shape (`[1, 4+C, A]` or `[1, A, 4+C]`). */
internal fun inspectOutputShape(shape: IntArray, labelCount: Int? = null): OutputSpec {
    require(shape.size == 3 && shape[0] == 1) {
        "Expected 3D output tensor with batch=1, got ${shape.contentToString()}"
    }
    val d1 = shape[1]
    val d2 = shape[2]
    val featuresFirst = when {
        labelCount != null && labelCount > 0 && d1 == 4 + labelCount && d2 != 4 + labelCount -> true
        labelCount != null && labelCount > 0 && d2 == 4 + labelCount && d1 != 4 + labelCount -> false
        else -> d1 <= d2
    }
    val numFeatures = if (featuresFirst) d1 else d2
    val numAnchors = if (featuresFirst) d2 else d1
    require(numFeatures > 4 && numAnchors > 0) {
        "Invalid YOLO output shape ${shape.contentToString()}"
    }
    return OutputSpec(
        numClasses = numFeatures - 4,
        numAnchors = numAnchors,
        featuresFirst = featuresFirst
    )
}

/**
 * Computes the integer source crop and letterbox transform for drawing a frame of
 * size [srcW]×[srcH] (optionally restricted to [roi]) into [targetW]×[targetH].
 */
internal fun computeLetterbox(
    srcW: Int,
    srcH: Int,
    targetW: Int,
    targetH: Int,
    roi: NormalizedRoi? = null
): LetterboxTransform {
    require(srcW > 0 && srcH > 0 && targetW > 0 && targetH > 0) {
        "Invalid dimensions src=${srcW}x${srcH}, target=${targetW}x${targetH}"
    }
    val srcLeftPx: Int
    val srcTopPx: Int
    val srcRightPx: Int
    val srcBottomPx: Int
    if (roi == null) {
        srcLeftPx = 0
        srcTopPx = 0
        srcRightPx = srcW
        srcBottomPx = srcH
    } else {
        srcLeftPx = (roi.left * srcW).roundToInt().coerceIn(0, srcW - 1)
        srcTopPx = (roi.top * srcH).roundToInt().coerceIn(0, srcH - 1)
        srcRightPx = (roi.right * srcW).roundToInt().coerceIn(srcLeftPx + 1, srcW)
        srcBottomPx = (roi.bottom * srcH).roundToInt().coerceIn(srcTopPx + 1, srcH)
    }
    val cropW = srcRightPx - srcLeftPx
    val cropH = srcBottomPx - srcTopPx
    val scale = minOf(targetW.toFloat() / cropW, targetH.toFloat() / cropH)
    val contentW = (cropW * scale).roundToInt().coerceIn(1, targetW)
    val contentH = (cropH * scale).roundToInt().coerceIn(1, targetH)
    val padX = (targetW - contentW) / 2f
    val padY = (targetH - contentH) / 2f

    return LetterboxTransform(
        padX = padX,
        padY = padY,
        contentW = contentW.toFloat(),
        contentH = contentH.toFloat(),
        targetW = targetW,
        targetH = targetH,
        srcLeftPx = srcLeftPx,
        srcTopPx = srcTopPx,
        srcRightPx = srcRightPx,
        srcBottomPx = srcBottomPx,
        roiLeft = srcLeftPx.toFloat() / srcW,
        roiTop = srcTopPx.toFloat() / srcH,
        roiWidth = cropW.toFloat() / srcW,
        roiHeight = cropH.toFloat() / srcH
    )
}

/**
 * Maps a YOLO center-format box `(cx, cy, bw, bh)` normalized to `[0, 1]` of the
 * letterboxed tensor back into full-frame `[0, 1]` coordinates, returning null if
 * the clamped box is degenerate.
 */
internal fun mapBoxToFullFrame(
    cx: Float,
    cy: Float,
    bw: Float,
    bh: Float,
    lb: LetterboxTransform
): NormalizedBox? {
    val halfW = bw * 0.5f
    val halfH = bh * 0.5f
    val roiLeftNorm = (((cx - halfW) * lb.targetW) - lb.padX) / lb.contentW
    val roiTopNorm = (((cy - halfH) * lb.targetH) - lb.padY) / lb.contentH
    val roiRightNorm = (((cx + halfW) * lb.targetW) - lb.padX) / lb.contentW
    val roiBottomNorm = (((cy + halfH) * lb.targetH) - lb.padY) / lb.contentH

    val left = (lb.roiLeft + roiLeftNorm * lb.roiWidth).coerceIn(0f, 1f)
    val top = (lb.roiTop + roiTopNorm * lb.roiHeight).coerceIn(0f, 1f)
    val right = (lb.roiLeft + roiRightNorm * lb.roiWidth).coerceIn(0f, 1f)
    val bottom = (lb.roiTop + roiBottomNorm * lb.roiHeight).coerceIn(0f, 1f)

    if (right - left < 0.01f || bottom - top < 0.01f) return null
    return NormalizedBox(left = left, top = top, right = right, bottom = bottom)
}

/**
 * Packs ARGB_8888 [pixels] (`width * height`) into [floatOut] (`3 * width * height`)
 * normalized to `[0, 1]` in a single pass using either planar [TensorLayout.NCHW] or
 * interleaved [TensorLayout.NHWC] layout.
 */
internal fun packPixelsToFloatArray(
    pixels: IntArray,
    floatOut: FloatArray,
    width: Int,
    height: Int,
    layout: TensorLayout
) {
    val pixelCount = width * height
    require(pixels.size >= pixelCount) { "Expected at least $pixelCount pixels, got ${pixels.size}" }
    require(floatOut.size >= 3 * pixelCount) {
        "Expected floatOut length >= ${3 * pixelCount}, got ${floatOut.size}"
    }
    val inv255 = 1.0f / 255.0f
    when (layout) {
        TensorLayout.NCHW -> {
            val gOffset = pixelCount
            val bOffset = pixelCount * 2
            for (i in 0 until pixelCount) {
                val pixel = pixels[i]
                floatOut[i] = ((pixel shr 16) and 0xFF) * inv255
                floatOut[gOffset + i] = ((pixel shr 8) and 0xFF) * inv255
                floatOut[bOffset + i] = (pixel and 0xFF) * inv255
            }
        }
        TensorLayout.NHWC -> {
            var outIdx = 0
            for (i in 0 until pixelCount) {
                val pixel = pixels[i]
                floatOut[outIdx++] = ((pixel shr 16) and 0xFF) * inv255
                floatOut[outIdx++] = ((pixel shr 8) and 0xFF) * inv255
                floatOut[outIdx++] = (pixel and 0xFF) * inv255
            }
        }
    }
}

/** Computes Intersection-over-Union for two normalized boxes. */
internal fun boxIou(a: NormalizedBox, b: NormalizedBox): Float {
    val interLeft = maxOf(a.left, b.left)
    val interTop = maxOf(a.top, b.top)
    val interRight = minOf(a.right, b.right)
    val interBottom = minOf(a.bottom, b.bottom)

    val interW = (interRight - interLeft).coerceAtLeast(0f)
    val interH = (interBottom - interTop).coerceAtLeast(0f)
    val interArea = interW * interH
    val union = a.width * a.height + b.width * b.height - interArea
    return if (union <= 0f) 0f else interArea / union
}

/**
 * Parses a flat row-major YOLO output buffer into per-class-filtered and NMS-deduplicated
 * [RawDetectionBatch]. When [lowFloor] is null, [RawDetectionBatch.low] is always empty.
 */
internal fun parseYoloDetections(
    output: FloatArray,
    spec: OutputSpec,
    lb: LetterboxTransform,
    labels: List<String>,
    defaultThreshold: Float,
    classThresholds: Map<String, Float> = emptyMap(),
    lowFloor: Float? = null,
    iouThreshold: Float = InferenceEngine.DEFAULT_IOU_THRESHOLD
): RawDetectionBatch {
    val numClasses = spec.numClasses
    val numAnchors = spec.numAnchors
    val numFeatures = spec.numFeatures
    require(output.size >= numFeatures * numAnchors) {
        "Output buffer too small: ${output.size} < ${numFeatures * numAnchors}"
    }

    val highRaw = mutableListOf<RawDetection>()
    val lowRaw = if (lowFloor != null) mutableListOf<RawDetection>() else null

    for (i in 0 until numAnchors) {
        val cx: Float
        val cy: Float
        val bw: Float
        val bh: Float
        var maxScore = 0f
        var bestClass = 0

        if (spec.featuresFirst) {
            cx = output[i]
            cy = output[numAnchors + i]
            bw = output[2 * numAnchors + i]
            bh = output[3 * numAnchors + i]
            for (c in 0 until numClasses) {
                val score = output[(4 + c) * numAnchors + i]
                if (score > maxScore) {
                    maxScore = score
                    bestClass = c
                }
            }
        } else {
            val base = i * numFeatures
            cx = output[base]
            cy = output[base + 1]
            bw = output[base + 2]
            bh = output[base + 3]
            for (c in 0 until numClasses) {
                val score = output[base + 4 + c]
                if (score > maxScore) {
                    maxScore = score
                    bestClass = c
                }
            }
        }

        val label = if (bestClass < labels.size) labels[bestClass] else "object"
        val highThreshold = classThresholds[label] ?: defaultThreshold
        val minKeep = if (lowFloor != null) minOf(highThreshold, lowFloor) else highThreshold
        if (maxScore < minKeep) continue

        val box = mapBoxToFullFrame(cx, cy, bw, bh, lb) ?: continue
        val detection = RawDetection(label = label, confidence = maxScore, box = box)
        if (maxScore >= highThreshold) {
            highRaw.add(detection)
        } else if (lowRaw != null && maxScore >= lowFloor!!) {
            lowRaw.add(detection)
        }
    }

    val highKept = applyNmsRaw(highRaw, iouThreshold)
    val lowKept = if (lowRaw != null && lowRaw.isNotEmpty()) {
        val highByLabel = highKept.groupBy { it.label }
        val filteredLow = lowRaw.filter { lowDet ->
            val peers = highByLabel[lowDet.label] ?: return@filter true
            peers.none { highDet -> boxIou(highDet.box, lowDet.box) > iouThreshold }
        }
        applyNmsRaw(filteredLow, iouThreshold)
    } else {
        emptyList()
    }
    return RawDetectionBatch(high = highKept, low = lowKept)
}

/** Greedy per-class NMS on pure-Kotlin [RawDetection]s. */
internal fun applyNmsRaw(
    detections: List<RawDetection>,
    iouThreshold: Float = InferenceEngine.DEFAULT_IOU_THRESHOLD
): List<RawDetection> {
    if (detections.isEmpty()) return emptyList()
    val byClass = detections.groupBy { it.label }
    val kept = ArrayList<RawDetection>(detections.size)
    for ((_, group) in byClass) {
        val sorted = group.sortedByDescending { it.confidence }.toMutableList()
        while (sorted.isNotEmpty()) {
            val best = sorted.removeAt(0)
            kept.add(best)
            sorted.removeAll { boxIou(best.box, it.box) > iouThreshold }
        }
    }
    return kept
}

/**
 * Resolves the pre-interpreter quantization hint from manifest `format` or bundled status.
 * Bundled `adas_v2_int8.tflite` is INT8 quantized with FLOAT32 I/O tensors, so it returns `true`.
 */
internal fun formatQuantizedHint(format: String?, isBundled: Boolean): Boolean? {
    if (isBundled) return true
    return when (format?.trim()?.lowercase()) {
        "int8" -> true
        "fp16", "fp32" -> false
        else -> null
    }
}

/**
 * Resolves final [InferenceEngine.isQuantizedModel] combining manifest/bundled format
 * metadata with the interpreter's actual I/O tensor data types.
 */
internal fun resolveQuantizedFlag(
    format: String?,
    isBundled: Boolean,
    ioTensorQuantized: Boolean
): Boolean = ioTensorQuantized || (formatQuantizedHint(format, isBundled) == true)

/**
 * On-device YOLO inference using TensorFlow Lite / LiteRT.
 *
 * Supports dynamically provisioned models in `filesDir/models/` (verified via
 * `active.json` SHA-256, optional `labels.txt`, and optional `thresholds.json`),
 * dynamic input/output tensor shapes (320×320, 416×416, 480×288; NCHW or NHWC),
 * optional road-horizon ROI cropping, single-pass preprocessing, and two-threshold
 * output for ByteTrack association.
 */
class InferenceEngine @JvmOverloads constructor(
    private val context: Context,
    private val confidenceThreshold: Float = DEFAULT_CONFIDENCE_THRESHOLD,
    /**
     * Compute path. Defaults to [Accelerator.CPU] — the XNNPACK path that
     * measured 12–15 FPS on the A55. GPU enables FP16 precision loss for float
     * models and quantized support for INT8 models, falling back safely to CPU.
     */
    private val accelerator: Accelerator = Accelerator.CPU,
    private val roi: NormalizedRoi? = null,
    private val modelsDir: File = File(context.filesDir, ModelLoader.DEFAULT_MODELS_DIR)
) {

    companion object {
        private const val TAG = "InferenceEngine"
        private const val BUNDLED_MODEL_FILENAME = "adas_v2_int8.tflite"
        private const val BUNDLED_LABELS_FILENAME = "idd_labels.txt"
        /** Chosen for the bundled v2 model; see "Choosing the confidence limit" in training/README.md. */
        const val DEFAULT_CONFIDENCE_THRESHOLD = 0.30f
        const val DEFAULT_LOW_CONFIDENCE_FLOOR = 0.15f
        internal const val DEFAULT_INPUT_SIZE = 320
        internal const val DEFAULT_IOU_THRESHOLD = 0.45f
        private const val PAD_GRAY = 114
        private const val METRICS_WINDOW_SIZE = 30
    }

    enum class Accelerator {
        /** XNNPACK-accelerated CPU, 4 threads. */
        CPU,
        /** GPU delegate, falling back to [CPU] if unavailable at runtime. */
        GPU
    }

    /** Which compute path actually initialized — GPU can fall back to CPU. */
    @Volatile
    var activeAccelerator: Accelerator = accelerator
        private set

    /** Version string from `active.json`, `"local"`, or `"bundled"`. */
    @Volatile
    var activeModelVersion: String = ModelLoader.BUNDLED_MODEL_VERSION
        private set

    /** True if the active model uses quantized weights/tensors (bundled INT8, `format == "int8"`, or quantized I/O). */
    @Volatile
    var isQuantizedModel: Boolean = false
        private set

    /** Width of the active model's input tensor (updated on initialization). */
    @Volatile
    var activeInputWidth: Int = DEFAULT_INPUT_SIZE
        private set

    /** Height of the active model's input tensor (updated on initialization). */
    @Volatile
    var activeInputHeight: Int = DEFAULT_INPUT_SIZE
        private set

    /** End-to-end duration (ms) of the most recent inference call. */
    @Volatile
    var lastInferenceMs: Float = 0f
        private set

    /** Rolling average inference duration (ms) over up to the last 30 calls. */
    @Volatile
    var rollingAvgInferenceMs: Float = 0f
        private set

    private class LoadedRuntime(
        val interpreter: Interpreter,
        val gpuDelegate: GpuDelegate?,
        val inputSpec: InputSpec,
        val outputSpec: OutputSpec,
        val inputDataType: DataType,
        val outputDataType: DataType,
        val inputScale: Float,
        val inputZeroPoint: Int,
        val outputScale: Float,
        val outputZeroPoint: Int,
        val labels: List<String>,
        val classThresholds: Map<String, Float>,
        val pixels: IntArray,
        val floatPixels: FloatArray,
        val inputBytes: ByteArray?,
        val inputBuffer: ByteBuffer,
        val inputFloatBuffer: FloatBuffer?,
        val outputBuffer: ByteBuffer,
        val outputFloatView: FloatBuffer?,
        val outputBytes: ByteArray?,
        val outputFloats: FloatArray,
        val letterboxBitmap: Bitmap,
        val letterboxCanvas: Canvas
    )

    private var runtime: LoadedRuntime? = null
    private var closed = false
    private val initLock = Any()

    // Reused across frames to ensure zero per-frame allocations in preprocessing.
    private val srcRect = Rect()
    private val dstRect = RectF()
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val padColor = Color.rgb(PAD_GRAY, PAD_GRAY, PAD_GRAY)

    // Rolling latency window (updated on the single analysis thread).
    private val metricsWindow = FloatArray(METRICS_WINDOW_SIZE)
    private var metricsSum = 0f
    private var metricsCount = 0
    private var metricsIndex = 0

    /**
     * Runs detection and returns NMS-filtered detections above the per-class threshold
     * (or [confidenceThreshold] for unlisted classes).
     */
    fun detect(bitmap: Bitmap): List<Detection> =
        runDetection(bitmap, lowFloor = null).high

    /**
     * Runs a single forward pass and splits NMS-filtered detections into `high`
     * (`>= perClassThreshold`) and `low` (`lowFloor until perClassThreshold`).
     */
    fun detectWithLowConfidence(
        bitmap: Bitmap,
        lowFloor: Float = DEFAULT_LOW_CONFIDENCE_FLOOR
    ): DetectionBatch = runDetection(bitmap, lowFloor = lowFloor)

    private fun runDetection(bitmap: Bitmap, lowFloor: Float?): DetectionBatch {
        val rt = ensureInitialized()
        val startNs = System.nanoTime()

        val lb = preprocessBitmap(bitmap, rt)
        rt.outputBuffer.clear()
        rt.interpreter.run(rt.inputBuffer, rt.outputBuffer)
        readOutputToFloats(rt)

        val rawBatch = parseYoloDetections(
            output = rt.outputFloats,
            spec = rt.outputSpec,
            lb = lb,
            labels = rt.labels,
            defaultThreshold = confidenceThreshold,
            classThresholds = rt.classThresholds,
            lowFloor = lowFloor,
            iouThreshold = DEFAULT_IOU_THRESHOLD
        )

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000f
        recordLatency(elapsedMs)

        return DetectionBatch(
            high = rawBatch.high.map { Detection(it.label, it.confidence, RectF(it.box.left, it.box.top, it.box.right, it.box.bottom)) },
            low = rawBatch.low.map { Detection(it.label, it.confidence, RectF(it.box.left, it.box.top, it.box.right, it.box.bottom)) }
        )
    }

    private fun recordLatency(durationMs: Float) {
        lastInferenceMs = durationMs
        if (metricsCount < METRICS_WINDOW_SIZE) {
            metricsWindow[metricsIndex] = durationMs
            metricsSum += durationMs
            metricsCount++
        } else {
            metricsSum -= metricsWindow[metricsIndex]
            metricsWindow[metricsIndex] = durationMs
            metricsSum += durationMs
        }
        metricsIndex = (metricsIndex + 1) % METRICS_WINDOW_SIZE
        rollingAvgInferenceMs = metricsSum / metricsCount
    }

    /**
     * Releases the native TFLite interpreter and GPU delegate. Safe to call multiple
     * times and a no-op if the interpreter was never initialized.
     */
    fun close() {
        synchronized(initLock) {
            closed = true
            val rt = runtime ?: return
            runtime = null
            try {
                rt.interpreter.close()
            } catch (e: Throwable) {
                Log.w(TAG, "Interpreter close failed", e)
            }
            // The delegate outlives the interpreter and leaks GPU memory if not released;
            // order matters — interpreter first, delegate second.
            try {
                rt.gpuDelegate?.close()
            } catch (e: Throwable) {
                Log.w(TAG, "GpuDelegate close failed", e)
            }
            if (!rt.letterboxBitmap.isRecycled) {
                rt.letterboxBitmap.recycle()
            }
        }
    }

    // ── Initialization & Dynamic Model Loading ───────────────────────────────

    private fun ensureInitialized(): LoadedRuntime {
        runtime?.let { return it }
        synchronized(initLock) {
            check(!closed) { "InferenceEngine has been closed" }
            runtime?.let { return it }

            val bundledLabels = loadBundledLabels()
            val classThresholds = ModelLoader.loadThresholds(modelsDir)
            val selection = ModelLoader.resolveModel(modelsDir)

            val loaded = if (selection is ModelSelection.External) {
                try {
                    val mapped = ModelLoader.mapFileReadOnly(selection.modelFile)
                    buildRuntime(
                        modelBuffer = mapped,
                        version = selection.version,
                        modelFormat = selection.format,
                        isBundled = false,
                        expectedW = selection.expectedWidth,
                        expectedH = selection.expectedHeight,
                        labels = selection.labels ?: bundledLabels,
                        classThresholds = classThresholds
                    )
                } catch (e: Throwable) {
                    Log.w(TAG, "External model ${selection.modelFile.name} failed; falling back to bundled", e)
                    null
                }
            } else {
                null
            }

            val finalRuntime = loaded ?: run {
                val bundledBuffer = loadBundledModelFile()
                buildRuntime(
                    modelBuffer = bundledBuffer,
                    version = ModelLoader.BUNDLED_MODEL_VERSION,
                    modelFormat = null,
                    isBundled = true,
                    expectedW = null,
                    expectedH = null,
                    labels = bundledLabels,
                    classThresholds = classThresholds
                )
            }

            runtime = finalRuntime
            return finalRuntime
        }
    }

    private fun buildRuntime(
        modelBuffer: MappedByteBuffer,
        version: String,
        modelFormat: String?,
        isBundled: Boolean,
        expectedW: Int?,
        expectedH: Int?,
        labels: List<String>,
        classThresholds: Map<String, Float>
    ): LoadedRuntime {
        var delegate: GpuDelegate? = null
        var interpreter: Interpreter? = null
        try {
            val isQuantizedHint = formatQuantizedHint(modelFormat, isBundled)
            val (interp, createdDelegate, usedAccel, tensorQuantized) =
                buildInterpreter(modelBuffer, isQuantizedHint)
            interpreter = interp
            delegate = createdDelegate

            val inputTensor = interp.getInputTensor(0)
            val outputTensor = interp.getOutputTensor(0)
            val inputSpec = inspectInputShape(inputTensor.shape(), expectedW, expectedH)
            val outputSpec = inspectOutputShape(outputTensor.shape(), labels.size)

            val inType = inputTensor.dataType()
            val outType = outputTensor.dataType()
            validateSupportedDataType(inType, "input")
            validateSupportedDataType(outType, "output")

            val inQuant = inputTensor.quantizationParams()
            val outQuant = outputTensor.quantizationParams()

            val pixelCount = inputSpec.width * inputSpec.height
            val channelElems = 3 * pixelCount
            val inputBytesPerElem = inType.byteSize()
            val inputBuffer = ByteBuffer
                .allocateDirect(channelElems * inputBytesPerElem)
                .order(ByteOrder.nativeOrder())
            val inputFloatBuffer = if (inType == DataType.FLOAT32) inputBuffer.asFloatBuffer() else null
            val inputBytes = if (inType != DataType.FLOAT32) ByteArray(channelElems) else null

            val outElems = outputSpec.numFeatures * outputSpec.numAnchors
            val outBytesPerElem = outType.byteSize()
            val outputBuffer = ByteBuffer
                .allocateDirect(outElems * outBytesPerElem)
                .order(ByteOrder.nativeOrder())
            val outputFloatView = if (outType == DataType.FLOAT32) outputBuffer.asFloatBuffer() else null
            val outputBytes = if (outType != DataType.FLOAT32) ByteArray(outElems) else null
            val outputFloats = FloatArray(outElems)

            val letterboxBitmap = Bitmap.createBitmap(
                inputSpec.width,
                inputSpec.height,
                Bitmap.Config.ARGB_8888
            )
            val letterboxCanvas = Canvas(letterboxBitmap)

            activeAccelerator = usedAccel
            activeModelVersion = version
            activeInputWidth = inputSpec.width
            activeInputHeight = inputSpec.height
            isQuantizedModel = resolveQuantizedFlag(
                format = modelFormat,
                isBundled = isBundled,
                ioTensorQuantized = tensorQuantized
            )

            Log.i(
                TAG,
                "Loaded model version=$version accel=$usedAccel quantized=$isQuantizedModel " +
                    "in=${inputSpec.width}x${inputSpec.height}(${inputSpec.layout},$inType) " +
                    "out=(classes=${outputSpec.numClasses},anchors=${outputSpec.numAnchors},$outType)"
            )

            return LoadedRuntime(
                interpreter = interp,
                gpuDelegate = delegate,
                inputSpec = inputSpec,
                outputSpec = outputSpec,
                inputDataType = inType,
                outputDataType = outType,
                inputScale = inQuant.scale,
                inputZeroPoint = inQuant.zeroPoint,
                outputScale = outQuant.scale,
                outputZeroPoint = outQuant.zeroPoint,
                labels = labels,
                classThresholds = classThresholds,
                pixels = IntArray(pixelCount),
                floatPixels = FloatArray(channelElems),
                inputBytes = inputBytes,
                inputBuffer = inputBuffer,
                inputFloatBuffer = inputFloatBuffer,
                outputBuffer = outputBuffer,
                outputFloatView = outputFloatView,
                outputBytes = outputBytes,
                outputFloats = outputFloats,
                letterboxBitmap = letterboxBitmap,
                letterboxCanvas = letterboxCanvas
            )
        } catch (t: Throwable) {
            try {
                interpreter?.close()
            } catch (_: Throwable) {
            }
            try {
                delegate?.close()
            } catch (_: Throwable) {
            }
            throw t
        }
    }

    private data class InterpreterBuildResult(
        val interpreter: Interpreter,
        val gpuDelegate: GpuDelegate?,
        val accelerator: Accelerator,
        val tensorQuantized: Boolean
    )

    /**
     * Builds the interpreter on the requested accelerator, falling back to CPU
     * XNNPACK if GPU initialization fails.
     */
    private fun buildInterpreter(
        model: MappedByteBuffer,
        isQuantizedHint: Boolean?
    ): InterpreterBuildResult {
        if (accelerator == Accelerator.GPU) {
            var delegate: GpuDelegate? = null
            var interp: Interpreter? = null
            try {
                val quantized = isQuantizedHint ?: probeTensorQuantized(model)
                val baseOptions = CompatibilityList().use { compat ->
                    if (compat.isDelegateSupportedOnThisDevice) {
                        compat.bestOptionsForThisDevice
                    } else {
                        // Unallowlisted GPUs (e.g. Samsung Xclipse 530) may still support the
                        // GPU delegate; attempt default options and fall back cleanly on failure.
                        Log.i(TAG, "GPU not in CompatibilityList allowlist; attempting GpuDelegate anyway")
                        GpuDelegate.Options()
                    }
                }
                val gpuOptions = baseOptions.apply {
                    setPrecisionLossAllowed(!quantized)
                    setQuantizedModelsAllowed(true)
                }
                delegate = GpuDelegate(gpuOptions)
                val options = Interpreter.Options().apply { addDelegate(delegate) }
                interp = Interpreter(model.duplicate(), options)
                interp.allocateTensors()
                val ioQuantized = isTensorQuantized(interp.getInputTensor(0)) ||
                    isTensorQuantized(interp.getOutputTensor(0))
                return InterpreterBuildResult(
                    interpreter = interp,
                    gpuDelegate = delegate,
                    accelerator = Accelerator.GPU,
                    tensorQuantized = ioQuantized
                )
            } catch (e: Throwable) {
                Log.w(TAG, "GPU delegate init failed; falling back to CPU", e)
                try {
                    interp?.close()
                } catch (_: Throwable) {
                }
                try {
                    delegate?.close()
                } catch (_: Throwable) {
                }
            }
        }

        val cpuOptions = Interpreter.Options().apply {
            numThreads = 4
            setUseXNNPACK(true)
        }
        val interp = Interpreter(model.duplicate(), cpuOptions)
        val ioQuantized = isTensorQuantized(interp.getInputTensor(0)) ||
            isTensorQuantized(interp.getOutputTensor(0))
        return InterpreterBuildResult(
            interpreter = interp,
            gpuDelegate = null,
            accelerator = Accelerator.CPU,
            tensorQuantized = ioQuantized
        )
    }

    private fun probeTensorQuantized(model: MappedByteBuffer): Boolean {
        return try {
            val opts = Interpreter.Options().apply {
                numThreads = 1
                setUseXNNPACK(false)
            }
            Interpreter(model.duplicate(), opts).use { probe ->
                isTensorQuantized(probe.getInputTensor(0)) ||
                    isTensorQuantized(probe.getOutputTensor(0))
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun isTensorQuantized(tensor: Tensor): Boolean =
        when (tensor.dataType()) {
            DataType.INT8, DataType.UINT8, DataType.INT16 -> true
            else -> false
        }

    private fun validateSupportedDataType(dataType: DataType, role: String) {
        require(dataType == DataType.FLOAT32 || dataType == DataType.INT8 || dataType == DataType.UINT8) {
            "Unsupported $role tensor data type: $dataType"
        }
    }

    private fun loadBundledModelFile(): MappedByteBuffer =
        context.assets.openFd(BUNDLED_MODEL_FILENAME).use { fd ->
            fd.createInputStream().use { stream ->
                stream.channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
            }
        }

    private fun loadBundledLabels(): List<String> =
        context.assets.open(BUNDLED_LABELS_FILENAME).bufferedReader().useLines { lines ->
            lines.map { it.trim() }.filter { it.isNotEmpty() }.toList()
        }

    // ── Pre-processing & Output Reading ───────────────────────────────────────

    private fun preprocessBitmap(bitmap: Bitmap, rt: LoadedRuntime): LetterboxTransform {
        val spec = rt.inputSpec
        val lb = computeLetterbox(bitmap.width, bitmap.height, spec.width, spec.height, roi)

        srcRect.set(lb.srcLeftPx, lb.srcTopPx, lb.srcRightPx, lb.srcBottomPx)
        dstRect.set(lb.padX, lb.padY, lb.padX + lb.contentW, lb.padY + lb.contentH)

        rt.letterboxCanvas.drawColor(padColor)
        rt.letterboxCanvas.drawBitmap(bitmap, srcRect, dstRect, scalePaint)
        rt.letterboxBitmap.getPixels(rt.pixels, 0, spec.width, 0, 0, spec.width, spec.height)

        packPixelsToFloatArray(
            pixels = rt.pixels,
            floatOut = rt.floatPixels,
            width = spec.width,
            height = spec.height,
            layout = spec.layout
        )

        when (rt.inputDataType) {
            DataType.FLOAT32 -> {
                val floatBuf = checkNotNull(rt.inputFloatBuffer)
                floatBuf.clear()
                floatBuf.put(rt.floatPixels)
                rt.inputBuffer.position(0)
                rt.inputBuffer.limit(4 * rt.floatPixels.size)
            }
            DataType.INT8 -> {
                val bytes = checkNotNull(rt.inputBytes)
                val invScale = if (rt.inputScale > 0f) 1.0f / rt.inputScale else 1.0f
                val zp = rt.inputZeroPoint
                for (i in rt.floatPixels.indices) {
                    bytes[i] = (rt.floatPixels[i] * invScale + zp).roundToInt().coerceIn(-128, 127).toByte()
                }
                rt.inputBuffer.clear()
                rt.inputBuffer.put(bytes)
                rt.inputBuffer.rewind()
            }
            DataType.UINT8 -> {
                val bytes = checkNotNull(rt.inputBytes)
                val invScale = if (rt.inputScale > 0f) 1.0f / rt.inputScale else 1.0f
                val zp = rt.inputZeroPoint
                for (i in rt.floatPixels.indices) {
                    bytes[i] = (rt.floatPixels[i] * invScale + zp).roundToInt().coerceIn(0, 255).toByte()
                }
                rt.inputBuffer.clear()
                rt.inputBuffer.put(bytes)
                rt.inputBuffer.rewind()
            }
            else -> error("Unsupported input tensor type ${rt.inputDataType}")
        }

        return lb
    }

    private fun readOutputToFloats(rt: LoadedRuntime) {
        when (rt.outputDataType) {
            DataType.FLOAT32 -> {
                val view = checkNotNull(rt.outputFloatView)
                view.rewind()
                view.get(rt.outputFloats)
            }
            DataType.INT8 -> {
                val bytes = checkNotNull(rt.outputBytes)
                rt.outputBuffer.rewind()
                rt.outputBuffer.get(bytes)
                val scale = rt.outputScale
                val zp = rt.outputZeroPoint
                for (i in bytes.indices) {
                    rt.outputFloats[i] = (bytes[i].toInt() - zp) * scale
                }
            }
            DataType.UINT8 -> {
                val bytes = checkNotNull(rt.outputBytes)
                rt.outputBuffer.rewind()
                rt.outputBuffer.get(bytes)
                val scale = rt.outputScale
                val zp = rt.outputZeroPoint
                for (i in bytes.indices) {
                    rt.outputFloats[i] = ((bytes[i].toInt() and 0xFF) - zp) * scale
                }
            }
            else -> error("Unsupported output tensor type ${rt.outputDataType}")
        }
    }
}
