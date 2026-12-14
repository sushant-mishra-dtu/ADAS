package com.example.adas

import com.example.adas.upload.AnomalyPacket
import com.example.adas.upload.buildClipUploadPayload
import com.example.adas.upload.postJson
import com.example.adas.upload.syncModelFiles
import com.example.adas.upload.verifySha256
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.encoding.Base64

class UploadModelUpgradeTest {
    @get:Rule val files = TemporaryFolder()

    private val packet = AnomalyPacket(timestampMs = 123, deviceModel = "test-device")

    @Test fun redactedRecorderIndexSuppliesEvenlySpacedKeyframesAndMetadata() {
        val clip = files.newFolder("clip-123")
        val frames = (0..6).joinToString(",") { index ->
            val name = "frame_000$index.jpg"
            File(clip, name).writeBytes(byteArrayOf(index.toByte()))
            """{"file":"$name","tMs":${index * 10},"masksApplied":$index}"""
        }
        val event = File(clip, "event.json")
        event.writeText("""{"reason":"FCW","capturedAtEpochMs":123,"redaction":"best-effort-face-masking","frames":[$frames]}""")
        val payload = checkNotNull(buildClipUploadPayload(clip, packet))
        assertEquals("clip-123", payload.clipId)
        assertEquals("FCW", payload.reason)
        assertEquals(123L, payload.capturedAtEpochMs)
        assertEquals("best-effort-face-masking", payload.redaction)
        assertEquals(packet, payload.packet)
        assertEquals(listOf("frame_0000.jpg", "frame_0003.jpg", "frame_0006.jpg"), payload.keyframes.map { it.file })
        assertEquals(listOf(0L, 30L, 60L), payload.keyframes.map { it.tMs })
        assertEquals(listOf(0, 3, 6), payload.keyframes.map { it.masksApplied })
        assertEquals(listOf<Byte>(0, 3, 6), payload.keyframes.map { Base64.decode(it.jpegBase64).single() })
        assertEquals(1, buildClipUploadPayload(clip, packet, maxKeyframes = 1)?.keyframes?.size)
        assertNull(buildClipUploadPayload(clip, packet, maxKeyframes = 0))

        val clipRequest = AtomicReference<Pair<String?, String>>()
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { server ->
            server.createContext("/ingest/clip") { exchange ->
                exchange.use {
                    clipRequest.set(it.requestHeaders.getFirst("X-API-Key") to it.requestBody.bufferedReader().readText())
                    it.sendResponseHeaders(201, -1)
                }
            }
            server.start()
            try {
                val body = Json.encodeToString(payload)
                assertTrue(postJson("http://127.0.0.1:${server.address.port}/ingest/clip", body, "test-key"))
                assertEquals("test-key" to body, clipRequest.get())
            } finally {
                server.stop(0)
            }
        }
    }

    @Test fun clipBuilderRejectsMissingRedactionAndUnsafeIndexedFiles() {
        val clip = files.newFolder("clip")
        File(clip, "frame_0000.jpg").writeBytes(byteArrayOf(1))
        val event = File(clip, "event.json")
        val frame = """"frames":[{"file":"frame_0000.jpg","tMs":0,"masksApplied":0}]"""
        event.writeText("""{"reason":"FCW","capturedAtEpochMs":123,$frame}""")
        assertNull(buildClipUploadPayload(clip, packet))
        event.writeText("""{"reason":"FCW","capturedAtEpochMs":123,"redaction":"none",$frame}""")
        assertNull(buildClipUploadPayload(clip, packet))
        event.writeText("""{"reason":"FCW","capturedAtEpochMs":123,"redaction":"best-effort-face-masking",${frame.replace("frame_", "../frame_")}}""")
        assertNull(buildClipUploadPayload(clip, packet))
    }

    @Test fun otaVerifiesInstallsSkipsAndPreservesTheActiveModelOnMismatch() {
        val models = files.newFolder("models")
        val bytes = AtomicReference("model-v1".toByteArray())
        val sha = AtomicReference(checksum(bytes.get()).uppercase())
        val version = AtomicReference("v2.0.1")
        val downloads = AtomicInteger()
        val downloadKey = AtomicReference<String>()
        val manifestKey = AtomicReference<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/models/latest") { exchange ->
            exchange.use {
                manifestKey.set(it.requestHeaders.getFirst("X-API-Key"))
                val extras = if (version.get() == "v2.0.1") ",\"labels\":[\"person\"],\"thresholds\":{\"person\":0.35}" else ""
                val body = """{"version":"${version.get()}","format":"fp16","sha256":"${sha.get()}","downloadUrl":"files/model.tflite","inputWidth":480,"inputHeight":288$extras}"""
                    .toByteArray()
                it.sendResponseHeaders(200, body.size.toLong())
                it.responseBody.write(body)
            }
        }
        server.createContext("/models/files/model.tflite") { exchange ->
            exchange.use {
                downloads.incrementAndGet()
                downloadKey.set(it.requestHeaders.getFirst("X-API-Key"))
                val data = bytes.get()
                it.sendResponseHeaders(200, data.size.toLong())
                it.responseBody.write(data)
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}/models/latest"
            assertTrue(syncModelFiles(url, models, "test-key"))
            val active = File(models, "active.json")
            val original = active.readText()
            val model = File(models, "active.tflite")
            assertEquals("model-v1", model.readText())
            assertEquals("person\n", File(models, "labels.txt").readText())
            assertEquals("{\"person\":0.35}", File(models, "thresholds.json").readText())
            assertTrue(original.contains("\"inputWidth\":480,\"inputHeight\":288"))
            assertTrue(verifySha256(model, sha.get()))
            assertEquals("test-key", manifestKey.get())
            assertEquals("test-key", downloadKey.get())
            assertTrue(syncModelFiles(url, models))
            assertEquals(1, downloads.get())

            version.set("v2.0.2")
            bytes.set("model-v2".toByteArray())
            assertFalse(syncModelFiles(url, models))
            assertEquals(original, active.readText())
            assertEquals("model-v1", model.readText())
            assertTrue(models.listFiles().orEmpty().none { it.name.startsWith(".install-") })

            sha.set(checksum(bytes.get()))
            // A directory at the marker path makes the final rename fail after staging.
            assertTrue(active.delete())
            assertTrue(active.mkdir())
            assertFalse(syncModelFiles(url, models))
            assertEquals("model-v1", model.readText())
            assertEquals("person\n", File(models, "labels.txt").readText())
            assertEquals("{\"person\":0.35}", File(models, "thresholds.json").readText())
            assertTrue(active.delete())
            active.writeText(original)

            assertTrue(syncModelFiles(url, models))
            assertEquals(4, downloads.get())
            assertEquals("model-v2", model.readText())
            assertTrue(active.readText().contains("v2.0.2"))
            assertEquals(setOf("active.json", "active.tflite"), models.list().orEmpty().toSet())
        } finally {
            server.stop(0)
        }
    }

    private fun checksum(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
}
