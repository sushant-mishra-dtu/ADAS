package com.example.adas

import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pure-JVM unit tests for the ADAS inference & pipeline upgrades:
 * - [ModelLoader] SHA-256 verification, manifest parsing, and safe fallback
 * - `thresholds.json` parsing and per-class confidence filtering
 * - Dynamic tensor shapes (320×320, 416×416, 480×288; NCHW/NHWC) & road-horizon ROI un-letterboxing
 * - Single-pass NCHW/NHWC pixel packing math
 * - High/low confidence two-tier splitting and NMS deduplication
 * - [LatestFrameDispatcher] drop-oldest backpressure and clean shutdown
 */
class InferenceUpgradeTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("adas-model-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    // ── ModelLoader SHA-256 verification & fallback ───────────────────────────

    @Test
    fun `resolveModel accepts external model when sha256 matches manifest`() {
        val modelBytes = "fake-tflite-model-payload-v2".toByteArray()
        val modelFile = File(tempDir, ModelLoader.ACTIVE_MODEL_FILE).apply { writeBytes(modelBytes) }
        val sha = ModelLoader.sha256Hex(modelFile)

        File(tempDir, ModelLoader.ACTIVE_MANIFEST_FILE).writeText(
            """
            {
              "version": "v2.1-fp16",
              "sha256": "${sha.uppercase()}",
              "format": "fp16",
              "inputWidth": 480,
              "inputHeight": 288,
              "extraFieldIgnored": true
            }
            """.trimIndent()
        )
        File(tempDir, ModelLoader.LABELS_FILE).writeText("person\ncar\n\nautorickshaw\n")

        val selection = ModelLoader.resolveModel(tempDir)
        assertTrue(selection is ModelSelection.External)
        val ext = selection as ModelSelection.External
        assertEquals(modelFile, ext.modelFile)
        assertEquals("v2.1-fp16", ext.version)
        assertEquals("fp16", ext.format)
        assertEquals(480, ext.expectedWidth)
        assertEquals(288, ext.expectedHeight)
        assertEquals(listOf("person", "car", "autorickshaw"), ext.labels)
    }

    @Test
    fun `resolveModel refuses tampered model with sha256 mismatch and falls back to bundled`() {
        File(tempDir, ModelLoader.ACTIVE_MODEL_FILE).writeBytes("tampered-bytes".toByteArray())
        val wrongHash = "0".repeat(64)
        File(tempDir, ModelLoader.ACTIVE_MANIFEST_FILE).writeText(
            """{"version":"v2","sha256":"$wrongHash","format":"int8","inputWidth":320,"inputHeight":320}"""
        )

        assertEquals(ModelSelection.Bundled, ModelLoader.resolveModel(tempDir))
    }

    @Test
    fun `resolveModel falls back to bundled on corrupt manifest or missing model`() {
        val modelFile = File(tempDir, ModelLoader.ACTIVE_MODEL_FILE).apply {
            writeBytes("valid-bytes".toByteArray())
        }
        File(tempDir, ModelLoader.ACTIVE_MANIFEST_FILE).writeText("{not-valid-json")
        assertEquals(ModelSelection.Bundled, ModelLoader.resolveModel(tempDir))

        // Invalid hex digest length
        File(tempDir, ModelLoader.ACTIVE_MANIFEST_FILE).writeText(
            """{"version":"v2","sha256":"abcd","format":"fp16"}"""
        )
        assertEquals(ModelSelection.Bundled, ModelLoader.resolveModel(tempDir))

        // Missing active.tflite even with valid manifest
        val validSha = ModelLoader.sha256Hex(modelFile)
        File(tempDir, ModelLoader.ACTIVE_MANIFEST_FILE).writeText(
            """{"version":"v2","sha256":"$validSha","format":"fp16"}"""
        )
        assertTrue(modelFile.delete())
        assertEquals(ModelSelection.Bundled, ModelLoader.resolveModel(tempDir))

        // Empty 0-byte active.tflite
        modelFile.writeBytes(ByteArray(0))
        assertEquals(ModelSelection.Bundled, ModelLoader.resolveModel(tempDir))
    }

    @Test
    fun `resolveModel accepts external model without manifest as local version`() {
        File(tempDir, ModelLoader.ACTIVE_MODEL_FILE).writeBytes("local-dev-model".toByteArray())

        val selection = ModelLoader.resolveModel(tempDir)
        assertTrue(selection is ModelSelection.External)
        val ext = selection as ModelSelection.External
        assertEquals(ModelLoader.LOCAL_MODEL_VERSION, ext.version)
        assertNull(ext.format)
    }

    // ── thresholds.json parsing & per-class filtering ─────────────────────────

    @Test
    fun `loadThresholds parses valid thresholds and ignores invalid entries`() {
        File(tempDir, ModelLoader.THRESHOLDS_FILE).writeText(
            """
            {
              "person": 0.25,
              "rider": 0.30,
              "car": 0.55,
              "badString": "0.5",
              "tooHigh": 1.2,
              "negative": -0.1,
              "nested": {"a": 1}
            }
            """.trimIndent()
        )
        val thresholds = ModelLoader.loadThresholds(tempDir)
        assertEquals(3, thresholds.size)
        assertEquals(0.25f, thresholds.getValue("person"), 1e-6f)
        assertEquals(0.30f, thresholds.getValue("rider"), 1e-6f)
        assertEquals(0.55f, thresholds.getValue("car"), 1e-6f)

        // Malformed JSON safely yields empty map
        File(tempDir, ModelLoader.THRESHOLDS_FILE).writeText("{broken")
        assertTrue(ModelLoader.loadThresholds(tempDir).isEmpty())
    }

    @Test
    fun `parseYoloDetections applies per-class thresholds and falls back for unlisted classes`() {
        val labels = listOf("person", "car", "bus")
        val spec = OutputSpec(numClasses = 3, numAnchors = 4, featuresFirst = true)
        val lb = computeLetterbox(srcW = 640, srcH = 480, targetW = 320, targetH = 320)
        val output = FloatArray(spec.numFeatures * spec.numAnchors)

        // Anchor 0: person @ 0.30 (per-class threshold 0.25 -> HIGH)
        setAnchorFeaturesFirst(output, spec.numAnchors, 0, cx = 0.2f, cy = 0.5f, w = 0.1f, h = 0.2f, classIdx = 0, score = 0.30f)
        // Anchor 1: car @ 0.45 (per-class threshold 0.55 -> LOW since >= 0.15)
        setAnchorFeaturesFirst(output, spec.numAnchors, 1, cx = 0.5f, cy = 0.5f, w = 0.2f, h = 0.2f, classIdx = 1, score = 0.45f)
        // Anchor 2: bus (unlisted, falls back to 0.40) @ 0.42 -> HIGH
        setAnchorFeaturesFirst(output, spec.numAnchors, 2, cx = 0.8f, cy = 0.5f, w = 0.15f, h = 0.2f, classIdx = 2, score = 0.42f)
        // Anchor 3: bus @ 0.10 -> dropped (< lowFloor 0.15)
        setAnchorFeaturesFirst(output, spec.numAnchors, 3, cx = 0.8f, cy = 0.8f, w = 0.15f, h = 0.15f, classIdx = 2, score = 0.10f)

        val thresholds = mapOf("person" to 0.25f, "car" to 0.55f)
        val batch = parseYoloDetections(
            output = output,
            spec = spec,
            lb = lb,
            labels = labels,
            defaultThreshold = 0.40f,
            classThresholds = thresholds,
            lowFloor = 0.15f
        )

        assertEquals(setOf("person", "bus"), batch.high.map { it.label }.toSet())
        assertEquals(listOf("car"), batch.low.map { it.label })
    }

    // ── Dynamic shapes + ROI un-letterbox + full-frame coordinate mapping ─────

    @Test
    fun `inspectInputShape and inspectOutputShape handle square rectangular NCHW and NHWC tensors`() {
        assertEquals(InputSpec(320, 320, TensorLayout.NCHW), inspectInputShape(intArrayOf(1, 3, 320, 320)))
        assertEquals(InputSpec(416, 416, TensorLayout.NCHW), inspectInputShape(intArrayOf(1, 3, 416, 416)))
        assertEquals(InputSpec(480, 288, TensorLayout.NCHW), inspectInputShape(intArrayOf(1, 3, 288, 480)))
        assertEquals(InputSpec(480, 288, TensorLayout.NHWC), inspectInputShape(intArrayOf(1, 288, 480, 3)))

        assertEquals(OutputSpec(12, 2100, featuresFirst = true), inspectOutputShape(intArrayOf(1, 16, 2100), labelCount = 12))
        assertEquals(OutputSpec(12, 2835, featuresFirst = true), inspectOutputShape(intArrayOf(1, 16, 2835), labelCount = 12))
        assertEquals(OutputSpec(80, 3549, featuresFirst = true), inspectOutputShape(intArrayOf(1, 84, 3549), labelCount = 80))
        assertEquals(OutputSpec(12, 2100, featuresFirst = false), inspectOutputShape(intArrayOf(1, 2100, 16), labelCount = 12))
    }

    @Test
    fun `unletterbox maps rectangular 480x288 full-frame coordinates accurately`() {
        // 640x480 frame letterboxed into 480x288:
        // scale = min(480/640=0.75, 288/480=0.60) = 0.60 -> content 384x288, padX=48, padY=0
        val lb = computeLetterbox(srcW = 640, srcH = 480, targetW = 480, targetH = 288, roi = null)
        assertEquals(48f, lb.padX, 1e-4f)
        assertEquals(0f, lb.padY, 1e-4f)
        assertEquals(384f, lb.contentW, 1e-4f)
        assertEquals(288f, lb.contentH, 1e-4f)

        // Box spanning full content width in tensor space: x in [48/480=0.1, 432/480=0.9], y in [0.25, 0.75]
        val mapped = mapBoxToFullFrame(cx = 0.5f, cy = 0.5f, bw = 0.8f, bh = 0.5f, lb = lb)
        assertNotNull(mapped)
        assertEquals(0.0f, mapped!!.left, 1e-4f)
        assertEquals(0.25f, mapped.top, 1e-4f)
        assertEquals(1.0f, mapped.right, 1e-4f)
        assertEquals(0.75f, mapped.bottom, 1e-4f)
    }

    @Test
    fun `road-horizon ROI crop unletterboxes back to exact full-frame coordinates`() {
        // 1000x1000 frame with ROI [0.1, 0.2, 0.9, 0.8] -> crop 800x600
        // Letterboxed into 400x400 -> scale = min(400/800=0.5, 400/600=0.667) = 0.5
        // contentW = 400, contentH = 300, padX = 0, padY = 50
        val roi = NormalizedRoi(left = 0.1f, top = 0.2f, right = 0.9f, bottom = 0.8f)
        val lb = computeLetterbox(srcW = 1000, srcH = 1000, targetW = 400, targetH = 400, roi = roi)
        assertEquals(0f, lb.padX, 1e-4f)
        assertEquals(50f, lb.padY, 1e-4f)
        assertEquals(400f, lb.contentW, 1e-4f)
        assertEquals(300f, lb.contentH, 1e-4f)

        // An object occupying the center half of the ROI:
        // In ROI normalized coords: x in [0.25, 0.75], y in [0.25, 0.75]
        // In 400x400 tensor coords:
        //   x in [0.25, 0.75] -> cx=0.5, bw=0.5
        //   y in [(50 + 0.25*300)/400 = 125/400 = 0.3125, (50 + 0.75*300)/400 = 275/400 = 0.6875]
        //   -> cy = 0.5, bh = 0.375
        // Expected in full-frame [0, 1]:
        //   x in [0.1 + 0.25*0.8 = 0.30, 0.1 + 0.75*0.8 = 0.70]
        //   y in [0.2 + 0.25*0.6 = 0.35, 0.2 + 0.75*0.6 = 0.65]
        val full = mapBoxToFullFrame(cx = 0.5f, cy = 0.5f, bw = 0.5f, bh = 0.375f, lb = lb)
        assertNotNull(full)
        assertEquals(0.30f, full!!.left, 1e-4f)
        assertEquals(0.35f, full.top, 1e-4f)
        assertEquals(0.70f, full.right, 1e-4f)
        assertEquals(0.65f, full.bottom, 1e-4f)
    }

    // ── Single-pass NCHW / NHWC pixel packing math ────────────────────────────

    @Test
    fun `packPixelsToFloatArray produces exact planar NCHW and interleaved NHWC layout`() {
        // 2x2 ARGB pixels
        val pixels = intArrayOf(
            argb(255, 0, 51),     // pixel 0: R=1.0, G=0.0, B=0.2
            argb(51, 255, 102),   // pixel 1: R=0.2, G=1.0, B=0.4
            argb(0, 153, 255),    // pixel 2: R=0.0, G=0.6, B=1.0
            argb(102, 51, 0)      // pixel 3: R=0.4, G=0.2, B=0.0
        )

        val nchw = FloatArray(3 * 4)
        packPixelsToFloatArray(pixels, nchw, width = 2, height = 2, layout = TensorLayout.NCHW)
        assertArrayEquals(
            floatArrayOf(
                1.0f, 0.2f, 0.0f, 0.4f, // R plane
                0.0f, 1.0f, 0.6f, 0.2f, // G plane
                0.2f, 0.4f, 1.0f, 0.0f  // B plane
            ),
            nchw,
            1e-5f
        )

        val nhwc = FloatArray(3 * 4)
        packPixelsToFloatArray(pixels, nhwc, width = 2, height = 2, layout = TensorLayout.NHWC)
        assertArrayEquals(
            floatArrayOf(
                1.0f, 0.0f, 0.2f, // pixel 0
                0.2f, 1.0f, 0.4f, // pixel 1
                0.0f, 0.6f, 1.0f, // pixel 2
                0.4f, 0.2f, 0.0f  // pixel 3
            ),
            nhwc,
            1e-5f
        )
    }

    // ── High / low confidence splitting & NMS ─────────────────────────────────

    @Test
    fun `two-threshold splitting deduplicates overlapping high anchors and preserves disjoint low detections`() {
        val labels = listOf("car", "person")
        val spec = OutputSpec(numClasses = 2, numAnchors = 4, featuresFirst = false)
        val lb = computeLetterbox(srcW = 320, srcH = 320, targetW = 320, targetH = 320)
        val output = FloatArray(spec.numFeatures * spec.numAnchors)

        // Anchor 0: strong car @ (0.3, 0.5), score 0.85 -> HIGH
        setAnchorAnchorsFirst(output, spec.numFeatures, 0, cx = 0.30f, cy = 0.50f, w = 0.20f, h = 0.20f, classIdx = 0, score = 0.85f)
        // Anchor 1: overlapping duplicate car anchor @ same box, score 0.22 -> suppressed by high NMS!
        setAnchorAnchorsFirst(output, spec.numFeatures, 1, cx = 0.31f, cy = 0.50f, w = 0.20f, h = 0.20f, classIdx = 0, score = 0.22f)
        // Anchor 2: disjoint low-confidence car @ (0.8, 0.5), score 0.28 -> kept in LOW for ByteTrack!
        setAnchorAnchorsFirst(output, spec.numFeatures, 2, cx = 0.80f, cy = 0.50f, w = 0.15f, h = 0.15f, classIdx = 0, score = 0.28f)
        // Anchor 3: overlapping person @ (0.3, 0.5), score 0.20 -> different class, kept in LOW!
        setAnchorAnchorsFirst(output, spec.numFeatures, 3, cx = 0.30f, cy = 0.50f, w = 0.10f, h = 0.20f, classIdx = 1, score = 0.20f)

        val batch = parseYoloDetections(
            output = output,
            spec = spec,
            lb = lb,
            labels = labels,
            defaultThreshold = 0.40f,
            lowFloor = 0.15f
        )

        assertEquals(1, batch.high.size)
        assertEquals("car", batch.high[0].label)
        assertEquals(0.85f, batch.high[0].confidence, 1e-5f)

        assertEquals(2, batch.low.size)
        assertEquals(setOf("car", "person"), batch.low.map { it.label }.toSet())
        assertTrue(batch.low.all { it.confidence in 0.15f..0.40f })
    }

    // ── Drop-oldest backpressure behavior ─────────────────────────────────────

    @Test
    fun `LatestFrameDispatcher drops oldest unstarted frames and shuts down cleanly`() {
        val executor = Executors.newSingleThreadExecutor()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val processed = Collections.synchronizedList(mutableListOf<Int>())
        val dropped = Collections.synchronizedList(mutableListOf<Int>())

        val dispatcher = LatestFrameDispatcher<Int>(
            executor = executor,
            onProcess = { id ->
                processed.add(id)
                if (id == 1) {
                    firstStarted.countDown()
                    releaseFirst.await(5, TimeUnit.SECONDS)
                }
            },
            onDrop = { id -> dropped.add(id) }
        )

        try {
            assertTrue(dispatcher.submit(1))
            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))

            // While frame 1 is blocked, frames 2 and 3 should be displaced by frame 4.
            assertTrue(dispatcher.submit(2))
            assertTrue(dispatcher.submit(3))
            assertTrue(dispatcher.submit(4))

            assertEquals(listOf(2, 3), dropped)

            releaseFirst.countDown()
            // Wait for frame 4 to process
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (processed.size < 2 && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            assertEquals(listOf(1, 4), processed)
            assertEquals(listOf(2, 3), dropped)

            // Subsequent submissions after close() are immediately dropped and never processed.
            dispatcher.close()
            assertFalse(dispatcher.submit(5))
            assertEquals(listOf(2, 3, 5), dropped)
            assertEquals(listOf(1, 4), processed)
        } finally {
            releaseFirst.countDown()
            dispatcher.close()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `LatestFrameDispatcher drops queued pending item when closed before execution`() {
        val executor = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val dropped = Collections.synchronizedList(mutableListOf<Int>())

        val dispatcher = LatestFrameDispatcher<Int>(
            executor = executor,
            onProcess = { id ->
                if (id == 1) {
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            },
            onDrop = { id -> dropped.add(id) }
        )

        try {
            assertTrue(dispatcher.submit(1))
            assertTrue(started.await(2, TimeUnit.SECONDS))
            assertTrue(dispatcher.submit(99))

            dispatcher.close()
            assertEquals(listOf(99), dropped)
        } finally {
            release.countDown()
            dispatcher.close()
            executor.awaitTermination(2, TimeUnit.SECONDS)
        }
    }

    // ── Precision / quantized resolution & input dimension defaults ───────────

    @Test
    fun `formatQuantizedHint and resolveQuantizedFlag handle bundled int8 and external fp16 fp32 models`() {
        // Bundled adas_v2_int8.tflite has INT8 weights with FLOAT32 I/O tensors.
        assertEquals(true, formatQuantizedHint(format = null, isBundled = true))
        assertTrue(resolveQuantizedFlag(format = null, isBundled = true, ioTensorQuantized = false))

        // External models respect manifest.format and tensor data types.
        assertEquals(true, formatQuantizedHint(format = "INT8", isBundled = false))
        assertTrue(resolveQuantizedFlag(format = "int8", isBundled = false, ioTensorQuantized = false))
        assertTrue(resolveQuantizedFlag(format = "int8", isBundled = false, ioTensorQuantized = true))

        assertEquals(false, formatQuantizedHint(format = "fp32", isBundled = false))
        assertFalse(resolveQuantizedFlag(format = "fp32", isBundled = false, ioTensorQuantized = false))

        assertEquals(false, formatQuantizedHint(format = "FP16", isBundled = false))
        assertFalse(resolveQuantizedFlag(format = "fp16", isBundled = false, ioTensorQuantized = false))
        assertTrue(resolveQuantizedFlag(format = "fp16", isBundled = false, ioTensorQuantized = true))

        // Missing or unknown format defers to actual I/O tensor inspection.
        assertNull(formatQuantizedHint(format = null, isBundled = false))
        assertNull(formatQuantizedHint(format = "unknown", isBundled = false))
        assertFalse(resolveQuantizedFlag(format = null, isBundled = false, ioTensorQuantized = false))
        assertTrue(resolveQuantizedFlag(format = null, isBundled = false, ioTensorQuantized = true))
    }

    @Test
    fun `default input dimension is 320 and manifest dimensions default to 320`() {
        assertEquals(320, InferenceEngine.DEFAULT_INPUT_SIZE)
        val manifest = ModelLoader.parseManifest(
            """{"version":"v2","sha256":"${"a".repeat(64)}","format":"fp16"}"""
        )
        assertNotNull(manifest)
        assertEquals(320, manifest!!.inputWidth)
        assertEquals(320, manifest.inputHeight)
    }

    // ── Test helpers ──────────────────────────────────────────────────────────

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun setAnchorFeaturesFirst(
        output: FloatArray,
        numAnchors: Int,
        anchorIdx: Int,
        cx: Float,
        cy: Float,
        w: Float,
        h: Float,
        classIdx: Int,
        score: Float
    ) {
        output[anchorIdx] = cx
        output[numAnchors + anchorIdx] = cy
        output[2 * numAnchors + anchorIdx] = w
        output[3 * numAnchors + anchorIdx] = h
        output[(4 + classIdx) * numAnchors + anchorIdx] = score
    }

    private fun setAnchorAnchorsFirst(
        output: FloatArray,
        numFeatures: Int,
        anchorIdx: Int,
        cx: Float,
        cy: Float,
        w: Float,
        h: Float,
        classIdx: Int,
        score: Float
    ) {
        val base = anchorIdx * numFeatures
        output[base] = cx
        output[base + 1] = cy
        output[base + 2] = w
        output[base + 3] = h
        output[base + 4 + classIdx] = score
    }
}
