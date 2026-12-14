package com.example.adas.upload

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import kotlin.io.encoding.Base64
import kotlin.math.roundToInt

/** One detection, trimmed to what the cloud ingestion API needs. */
@Serializable
data class DetectionSummary(val label: String, val confidence: Float)

/**
 * An anomaly packet uploaded to the cloud ingestion API. Metadata only for now
 * (no frame bytes) — enough to prove the selective-upload path end-to-end.
 */
@Serializable
data class AnomalyPacket(
    val timestampMs: Long,
    val deviceModel: String,
    val speedKmh: Int? = null,
    val rpm: Int? = null,
    val coolantC: Int? = null,
    val throttlePct: Int? = null,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val accuracyM: Float? = null,
    val detections: List<DetectionSummary> = emptyList()
)

@Serializable
data class ClipKeyframe(val file: String, val tMs: Long, val masksApplied: Int, val jpegBase64: String)

@Serializable
data class ClipUploadPayload(
    val clipId: String,
    val reason: String,
    val capturedAtEpochMs: Long,
    val redaction: String,
    val packet: AnomalyPacket,
    val keyframes: List<ClipKeyframe>
)

@Serializable
private data class RecordedFrame(val file: String, val tMs: Long, val masksApplied: Int)

@Serializable
private data class ClipManifest(
    val reason: String,
    val capturedAtEpochMs: Long,
    val redaction: String? = null,
    val frames: List<RecordedFrame>
)

@Serializable
internal data class ModelManifest(
    val version: String,
    val format: String,
    val downloadUrl: String,
    val sha256: String,
    val inputWidth: Int,
    val inputHeight: Int,
    val labels: List<String> = emptyList(),
    val thresholds: Map<String, Float> = emptyMap()
)

@Serializable
private data class ActiveModel(
    val version: String,
    val sha256: String,
    val format: String,
    val inputWidth: Int,
    val inputHeight: Int
)

private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
private const val REDACTION = "best-effort-face-masking"
private val frameName = Regex("frame_[0-9]{4,}\\.jpg")
private val sha256Pattern = Regex("[0-9a-fA-F]{64}")
private val modelSyncLock = Any()

/** Build a payload from the recorder's frame index. An invalid or unredacted clip yields null. */
internal fun buildClipUploadPayload(
    clipDir: File,
    packet: AnomalyPacket,
    maxKeyframes: Int = 3
): ClipUploadPayload? = try {
    val directory = clipDir.canonicalFile
    val manifest = json.decodeFromString<ClipManifest>(File(directory, "event.json").readText())
    val count = minOf(maxKeyframes, manifest.frames.size)
    if (manifest.redaction != REDACTION || count <= 0) null else {
        val keyframes = List(count) { index ->
            val frameIndex = if (count == 1) 0 else
                (index.toDouble() * (manifest.frames.lastIndex) / (count - 1)).roundToInt()
            val frame = manifest.frames[frameIndex]
            require(frameName.matches(frame.file) && frame.masksApplied >= 0)
            val file = File(directory, frame.file)
            require(file.canonicalFile == file && file.isFile)
            ClipKeyframe(frame.file, frame.tMs, frame.masksApplied, Base64.encode(file.readBytes()))
        }
        ClipUploadPayload(directory.name, manifest.reason, manifest.capturedAtEpochMs, REDACTION, packet, keyframes)
    }
} catch (_: Exception) {
    null
}

private fun httpConnection(url: URL, apiKey: String?): HttpURLConnection {
    require(url.protocol == "http" || url.protocol == "https")
    return (url.openConnection() as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 5_000
        readTimeout = 5_000
        if (!apiKey.isNullOrBlank()) setRequestProperty("X-API-Key", apiKey)
    }
}

internal fun postJson(endpoint: String, body: String, apiKey: String?): Boolean = try {
    val conn = httpConnection(URL(endpoint), apiKey)
    try {
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        conn.responseCode in 200..299
    } finally {
        conn.disconnect()
    }
} catch (_: Exception) {
    false
}

private fun <T> get(url: URL, apiKey: String?, read: (InputStream) -> T): T {
    val conn = httpConnection(url, apiKey)
    try {
        check(conn.responseCode in 200..299) { "GET failed: HTTP ${conn.responseCode}" }
        return conn.inputStream.use(read)
    } finally {
        conn.disconnect()
    }
}

private fun URL.effectivePort(): Int = if (port == -1) defaultPort else port

internal fun verifySha256(file: File, expected: String): Boolean {
    if (!sha256Pattern.matches(expected) || !file.isFile) return false
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { stream ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().toHexString().equals(expected, ignoreCase = true)
}

/** Fetch and install a verified model. True means this version is already active or was installed. */
internal fun syncModelFiles(manifestUrl: String, modelsDir: File, apiKey: String? = null): Boolean =
    synchronized(modelSyncLock) {
        try {
            val url = URL(manifestUrl)
            val manifest = get(url, apiKey) { json.decodeFromString<ModelManifest>(it.bufferedReader().readText()) }
            require(manifest.version.isNotBlank() && manifest.format.isNotBlank() &&
                manifest.downloadUrl.isNotBlank() && sha256Pattern.matches(manifest.sha256) &&
                manifest.inputWidth > 0 && manifest.inputHeight > 0)
            val active = File(modelsDir, "active.json")
            val current = runCatching { json.decodeFromString<ActiveModel>(active.readText()) }.getOrNull()
            if (current?.version == manifest.version && current.sha256.equals(manifest.sha256, ignoreCase = true) &&
                verifySha256(File(modelsDir, "active.tflite"), manifest.sha256)) {
                return@synchronized true
            }

            val download = URL(url, manifest.downloadUrl)
            val sameOrigin = download.protocol == url.protocol && download.host.equals(url.host, ignoreCase = true) &&
                download.effectivePort() == url.effectivePort()
            check(modelsDir.isDirectory || modelsDir.mkdirs())
            val staging = File(modelsDir, ".install-${UUID.randomUUID()}")
            check(staging.mkdir())
            try {
                val model = File(staging, "active.tflite")
                get(download, apiKey.takeIf { sameOrigin }) { input ->
                    model.outputStream().use { input.copyTo(it) }
                }
                if (!verifySha256(model, manifest.sha256)) return@synchronized false
                if (manifest.labels.isNotEmpty()) {
                    require(manifest.labels.none { it.isBlank() || '\n' in it || '\r' in it })
                    File(staging, "labels.txt").writeText(manifest.labels.joinToString("\n", postfix = "\n"))
                }
                if (manifest.thresholds.isNotEmpty()) {
                    File(staging, "thresholds.json").writeText(json.encodeToString(manifest.thresholds))
                }
                val metadata = ActiveModel(manifest.version, manifest.sha256.lowercase(), manifest.format,
                    manifest.inputWidth, manifest.inputHeight)
                File(staging, "active.json").writeText(json.encodeToString(metadata))
                installModelFiles(staging, modelsDir)
                true
            } finally {
                staging.deleteRecursively()
            }
        } catch (_: Exception) {
            false
        }
    }

private fun installModelFiles(staging: File, modelsDir: File) {
    val names = listOf("active.tflite", "labels.txt", "thresholds.json", "active.json")
    // Stage every backup before touching the active files, so a failed install can restore them.
    val backups = names.dropLast(1).associateWith { name ->
        val target = File(modelsDir, name)
        if (target.exists()) {
            check(target.isFile)
            target.copyTo(File(staging, "$name.previous"))
        } else null
    }
    val installed = mutableListOf<String>()
    try {
        // Same-filesystem rename replaces each file atomically on Android. Publish the marker last.
        for (name in names) {
            val staged = File(staging, name)
            val target = File(modelsDir, name)
            if (staged.exists()) check(staged.renameTo(target)) { "Could not install $name" }
            else check(!target.exists() || target.delete()) { "Could not clear $name" }
            installed.add(name)
        }
    } catch (error: Exception) {
        for (name in installed.asReversed()) {
            val target = File(modelsDir, name)
            val backup = backups[name]
            val restored = if (backup != null) backup.renameTo(target) else !target.exists() || target.delete()
            if (!restored) error.addSuppressed(IOException("Could not restore $name"))
        }
        throw error
    }
}

/**
 * Model-agnostic upload client. Serializes an [AnomalyPacket] to JSON and POSTs it
 * over plain [HttpURLConnection] (no OkHttp/Ktor dependency), gated by a selective
 * connectivity policy. Kept decoupled from the detector/IDD model; the cloud side
 * itself is Phase 4 / commercial.
 */
class UploadClient(context: Context) {

    private val appContext = context.applicationContext

    /**
     * Selective-upload policy: only upload on an unmetered Wi-Fi connection (don't
     * burn the driver's mobile data). Flip the transport check to also allow
     * cellular later if desired.
     */
    fun canUpload(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    /** POST [packet] as JSON to [endpoint]. Returns true on a 2xx response. */
    suspend fun upload(packet: AnomalyPacket, endpoint: String): Boolean =
        upload(packet, endpoint, null)

    suspend fun upload(packet: AnomalyPacket, endpoint: String, apiKey: String? = null): Boolean =
        withContext(Dispatchers.IO) {
            postJson(endpoint, json.encodeToString(packet), apiKey)
        }

    /** POST a recorded clip on unmetered Wi-Fi. Accepts a base URL or an ingest endpoint. */
    suspend fun uploadClip(
        clipDir: File,
        packet: AnomalyPacket,
        endpoint: String,
        apiKey: String? = null,
        maxKeyframes: Int = 3
    ): Boolean = withContext(Dispatchers.IO) {
        if (!canUpload()) return@withContext false
        val payload = buildClipUploadPayload(clipDir, packet, maxKeyframes) ?: return@withContext false
        val base = endpoint.trimEnd('/')
        val clipEndpoint = when {
            base.endsWith("/ingest/clip") -> base
            base.endsWith("/ingest") -> "$base/clip"
            else -> "$base/ingest/clip"
        }
        postJson(clipEndpoint, json.encodeToString(payload), apiKey)
    }

    /** Fetch the manifest at [manifestUrl] on unmetered Wi-Fi and sync into the app's models directory. */
    suspend fun syncModel(manifestUrl: String, apiKey: String? = null): Boolean = withContext(Dispatchers.IO) {
        if (!canUpload()) return@withContext false
        syncModelFiles(manifestUrl, File(appContext.filesDir, "models"), apiKey)
    }
}
