package com.example.adas

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.floatOrNull

/**
 * Manifest describing a dynamically provisioned model in `filesDir/models/active.json`.
 */
@Serializable
data class ActiveModelManifest(
    val version: String,
    val sha256: String,
    val format: String = "fp32",
    val inputWidth: Int = 320,
    val inputHeight: Int = 320
)

/**
 * Result of resolving the active model directory against integrity rules.
 */
sealed class ModelSelection {
    data class External(
        val modelFile: File,
        val version: String,
        val format: String?,
        val expectedWidth: Int?,
        val expectedHeight: Int?,
        val labels: List<String>?
    ) : ModelSelection()

    data object Bundled : ModelSelection()
}

/**
 * Resolves dynamically downloaded TFLite models, labels, and per-class confidence
 * thresholds from `filesDir/models/`, verifying SHA-256 integrity before loading
 * and falling back safely to the bundled asset model on any error.
 */
object ModelLoader {
    const val DEFAULT_MODELS_DIR = "models"
    const val ACTIVE_MODEL_FILE = "active.tflite"
    const val ACTIVE_MANIFEST_FILE = "active.json"
    const val LABELS_FILE = "labels.txt"
    const val THRESHOLDS_FILE = "thresholds.json"
    const val BUNDLED_MODEL_VERSION = "bundled"
    const val LOCAL_MODEL_VERSION = "local"

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Resolves whether an external model in [modelsDir] should be loaded or whether
     * the caller must fall back to [ModelSelection.Bundled].
     *
     * Rules:
     * - If `active.tflite` is missing or empty, returns [ModelSelection.Bundled].
     * - If `active.json` exists, it must parse cleanly, specify a valid 64-hex SHA-256,
     *   and match the SHA-256 of `active.tflite`; any mismatch or corruption refuses the
     *   external file and returns [ModelSelection.Bundled].
     * - If `active.json` does not exist, an existing non-empty `active.tflite` is
     *   accepted with version [LOCAL_MODEL_VERSION].
     */
    fun resolveModel(modelsDir: File): ModelSelection {
        val modelFile = File(modelsDir, ACTIVE_MODEL_FILE)
        if (!modelFile.isFile || modelFile.length() <= 0L) {
            return ModelSelection.Bundled
        }

        val manifestFile = File(modelsDir, ACTIVE_MANIFEST_FILE)
        val manifest: ActiveModelManifest? = if (manifestFile.isFile) {
            val text = try {
                manifestFile.readText(Charsets.UTF_8)
            } catch (_: IOException) {
                return ModelSelection.Bundled
            }
            val parsed = parseManifest(text) ?: return ModelSelection.Bundled
            val actualHash = try {
                sha256Hex(modelFile)
            } catch (_: IOException) {
                return ModelSelection.Bundled
            }
            if (!actualHash.equals(parsed.sha256.trim(), ignoreCase = true)) {
                return ModelSelection.Bundled
            }
            parsed
        } else {
            null
        }

        val labels = loadLabelsFile(File(modelsDir, LABELS_FILE))
        return if (manifest != null) {
            ModelSelection.External(
                modelFile = modelFile,
                version = manifest.version.trim(),
                format = manifest.format.trim().lowercase().ifEmpty { null },
                expectedWidth = manifest.inputWidth,
                expectedHeight = manifest.inputHeight,
                labels = labels
            )
        } else {
            ModelSelection.External(
                modelFile = modelFile,
                version = LOCAL_MODEL_VERSION,
                format = null,
                expectedWidth = null,
                expectedHeight = null,
                labels = labels
            )
        }
    }

    /** Parses and validates [ActiveModelManifest] JSON, returning null if malformed. */
    fun parseManifest(jsonText: String): ActiveModelManifest? {
        val parsed = try {
            json.decodeFromString<ActiveModelManifest>(jsonText)
        } catch (_: Exception) {
            return null
        }
        if (parsed.version.isBlank()) return null
        if (!isValidSha256Hex(parsed.sha256)) return null
        if (parsed.inputWidth <= 0 || parsed.inputHeight <= 0) return null
        return parsed
    }

    /** Returns true if [value] (trimmed) is a 64-character hexadecimal string. */
    fun isValidSha256Hex(value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.length != 64) return false
        return trimmed.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' }
    }

    /** Streams [file] and returns its lowercase 64-character SHA-256 hex digest. */
    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString(separator = "") { b -> "%02x".format(b) }
    }

    /** Loads non-blank trimmed lines from [file], or null if missing/empty/unreadable. */
    fun loadLabelsFile(file: File): List<String>? {
        if (!file.isFile) return null
        return try {
            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.map { it.trim() }.filter { it.isNotEmpty() }.toList()
            }.takeIf { it.isNotEmpty() }
        } catch (_: IOException) {
            null
        }
    }

    /**
     * Loads `thresholds.json` from [modelsDir], returning an empty map if the file is
     * missing, unreadable, or malformed.
     */
    fun loadThresholds(modelsDir: File): Map<String, Float> {
        val file = File(modelsDir, THRESHOLDS_FILE)
        if (!file.isFile) return emptyMap()
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (_: IOException) {
            return emptyMap()
        }
        return parseThresholds(text)
    }

    /**
     * Parses a JSON object mapping class label -> float threshold in [0, 1].
     * Invalid entries are ignored and malformed JSON yields an empty map.
     */
    fun parseThresholds(jsonText: String): Map<String, Float> {
        val root = try {
            json.parseToJsonElement(jsonText)
        } catch (_: Exception) {
            return emptyMap()
        }
        val obj = root as? JsonObject ?: return emptyMap()
        val result = LinkedHashMap<String, Float>(obj.size)
        for ((key, value) in obj) {
            if (key.isBlank()) continue
            val primitive = value as? JsonPrimitive ?: continue
            if (primitive.isString) continue
            val threshold = primitive.floatOrNull ?: continue
            if (threshold.isFinite() && threshold in 0f..1f) {
                result[key] = threshold
            }
        }
        return result
    }

    /** Memory-maps [file] read-only for zero-copy TFLite [org.tensorflow.lite.Interpreter] loading. */
    fun mapFileReadOnly(file: File): MappedByteBuffer {
        FileInputStream(file).use { stream ->
            return stream.channel.map(FileChannel.MapMode.READ_ONLY, 0L, file.length())
        }
    }
}
