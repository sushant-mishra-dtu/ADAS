package com.example.adas.eventlog

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Origin of the wall-clock timestamp displayed for a saved event. */
enum class TimestampSource {
    MANIFEST,
    FILE_FALLBACK,
    UNKNOWN
}

/** High-level category derived from an event's trigger reason. */
enum class EventCategory {
    DANGER,
    CAUTION,
    ALERT,
    MANUAL
}

/** Functional filters for the saved event log. */
enum class EventLogFilter(val label: String) {
    ALL("ALL"),
    ALERTS("ALERTS"),
    MANUAL("MANUAL"),
    RECENT_24H("24H")
}

/** One validated frame entry inside a saved event directory. */
data class SavedEventFrame(
    val file: File,
    val fileName: String,
    val tMs: Long?
)

/** Parsed representation of a `filesDir/events/<id>/event.json` clip. */
data class SavedEvent(
    val id: String,
    val directory: File,
    val reason: String,
    val category: EventCategory,
    val triggeredAtMs: Long,
    val capturedAtEpochMs: Long?,
    val timestampSource: TimestampSource,
    val durationMs: Long,
    val frameCount: Int,
    val manifestFrameCount: Int,
    val redacted: Boolean,
    val format: String,
    val frames: List<SavedEventFrame>
)

sealed interface EventLogLoadResult {
    data class Success(
        val events: List<SavedEvent>,
        val skippedCorruptCount: Int = 0
    ) : EventLogLoadResult

    data class Error(
        val message: String
    ) : EventLogLoadResult
}

@Serializable
internal data class RawEventManifest(
    val reason: String? = null,
    val triggeredAtMs: Long? = null,
    val capturedAtEpochMs: Long? = null,
    val frameCount: Int? = null,
    val durationMs: Long? = null,
    val redacted: Boolean? = null,
    val format: String? = null,
    val frames: List<RawEventFrame?>? = null
)

@Serializable
internal data class RawEventFrame(
    val file: String? = null,
    val tMs: Long? = null
)

private sealed interface ParseOutcome {
    data class Valid(val event: SavedEvent) : ParseOutcome
    data object Ignored : ParseOutcome
    data object Corrupt : ParseOutcome
}

object EventLogRepository {

    const val EVENTS_DIR_NAME = "events"
    const val MANIFEST_FILE_NAME = "event.json"
    const val DEFAULT_FRAME_DELAY_MS = 67L
    const val MIN_FRAME_DELAY_MS = 16L
    const val MAX_FRAME_DELAY_MS = 500L
    private const val TWENTY_FOUR_HOURS_MS = 24L * 60L * 60L * 1000L

    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
    }

    fun eventsRoot(filesDir: File): File = File(filesDir, EVENTS_DIR_NAME)

    /** Delete only a selected, complete clip with no nested folders or unrelated data. */
    fun deleteEvent(eventsDir: File, event: SavedEvent): Boolean = runCatching {
        val root = eventsDir.canonicalFile
        val dir = File(root, event.id)
        if (dir.parentFile != root || dir.canonicalFile != dir || dir != event.directory ||
            isStagingDirName(dir.name) || !File(dir, MANIFEST_FILE_NAME).isFile) return false
        val files = dir.listFiles() ?: return false
        if (files.any { file ->
                !file.isFile || file.canonicalFile != file ||
                    (file.name != MANIFEST_FILE_NAME && resolveSafeFrameFile(dir, file.name) == null)
            }) return false
        files.sortedBy { it.name == MANIFEST_FILE_NAME }.all { it.delete() } && dir.delete()
    }.getOrDefault(false)

    fun loadEvents(eventsDir: File): EventLogLoadResult {
        if (!eventsDir.exists()) {
            return EventLogLoadResult.Success(events = emptyList(), skippedCorruptCount = 0)
        }
        if (!eventsDir.isDirectory) {
            return EventLogLoadResult.Error("Event storage path is not a directory")
        }

        val entries = eventsDir.listFiles()
            ?: return EventLogLoadResult.Error("Unable to read saved events directory")

        val loaded = mutableListOf<SavedEvent>()
        var corruptCount = 0

        for (entry in entries) {
            when (val outcome = parseEventDir(entry)) {
                is ParseOutcome.Valid -> loaded.add(outcome.event)
                ParseOutcome.Ignored -> Unit
                ParseOutcome.Corrupt -> corruptCount++
            }
        }

        val sorted = loaded.sortedWith(
            compareByDescending<SavedEvent> { it.capturedAtEpochMs ?: Long.MIN_VALUE }
                .thenByDescending { it.triggeredAtMs }
                .thenByDescending { it.id }
        )

        return EventLogLoadResult.Success(
            events = sorted,
            skippedCorruptCount = corruptCount
        )
    }

    private fun parseEventDir(dir: File): ParseOutcome {
        if (!dir.isDirectory) return ParseOutcome.Ignored
        if (runCatching { dir.canonicalFile.parentFile != dir.parentFile?.canonicalFile }.getOrDefault(true)) {
            return ParseOutcome.Corrupt
        }

        val dirName = dir.name
        if (isStagingDirName(dirName)) return ParseOutcome.Ignored

        val manifestFile = File(dir, MANIFEST_FILE_NAME)
        if (!manifestFile.exists()) {
            // Empty leftover dirs are ignored; non-empty dirs without manifest are counted as incomplete/corrupt.
            val hasChildren = dir.listFiles()?.isNotEmpty() == true
            return if (hasChildren) ParseOutcome.Corrupt else ParseOutcome.Ignored
        }
        if (!manifestFile.isFile || !manifestFile.canRead() || manifestFile.length() > 1_048_576L) {
            return ParseOutcome.Corrupt
        }

        val raw = try {
            val text = manifestFile.readText(Charsets.UTF_8)
            if (text.isBlank()) return ParseOutcome.Corrupt
            json.decodeFromString<RawEventManifest>(text)
        } catch (_: Exception) {
            return ParseOutcome.Corrupt
        }

        // Reject completely empty JSON objects that carry no event data.
        val hasAnyKnownField = raw.reason != null ||
            raw.triggeredAtMs != null ||
            raw.capturedAtEpochMs != null ||
            raw.frameCount != null ||
            raw.durationMs != null ||
            raw.frames != null
        if (!hasAnyKnownField) return ParseOutcome.Corrupt

        val canonicalDir = try {
            dir.canonicalFile
        } catch (_: Exception) {
            return ParseOutcome.Corrupt
        }

        val frames = buildList {
            raw.frames.orEmpty().forEach { frameEntry ->
                if (frameEntry == null) return@forEach
                val safeFile = resolveSafeFrameFile(canonicalDir, frameEntry.file) ?: return@forEach
                add(
                    SavedEventFrame(
                        file = safeFile,
                        fileName = safeFile.name,
                        tMs = frameEntry.tMs
                    )
                )
            }
        }

        val manifestEpoch = raw.capturedAtEpochMs?.takeIf { it > 0L }
        val fileEpoch = manifestFile.lastModified().takeIf { it > 0L }
            ?: dir.lastModified().takeIf { it > 0L }

        val (resolvedEpochMs, timestampSource) = when {
            manifestEpoch != null -> manifestEpoch to TimestampSource.MANIFEST
            fileEpoch != null -> fileEpoch to TimestampSource.FILE_FALLBACK
            else -> null to TimestampSource.UNKNOWN
        }

        val firstT = frames.firstOrNull()?.tMs
        val lastT = frames.lastOrNull()?.tMs
        val computedDuration = if (firstT != null && lastT != null && lastT >= firstT) {
            lastT - firstT
        } else {
            0L
        }
        val durationMs = when {
            raw.durationMs != null && raw.durationMs > 0L -> raw.durationMs
            computedDuration > 0L -> computedDuration
            else -> 0L
        }

        val reason = raw.reason?.trim()?.takeIf { it.isNotEmpty() } ?: "Recorded Event"
        val manifestCount = (raw.frameCount ?: frames.size).coerceAtLeast(0)
        val effectiveCount = if (frames.isNotEmpty()) frames.size else manifestCount

        return ParseOutcome.Valid(
            SavedEvent(
                id = dirName,
                directory = canonicalDir,
                reason = reason,
                category = classifyReason(reason),
                triggeredAtMs = raw.triggeredAtMs ?: 0L,
                capturedAtEpochMs = resolvedEpochMs,
                timestampSource = timestampSource,
                durationMs = durationMs,
                frameCount = effectiveCount,
                manifestFrameCount = manifestCount,
                redacted = raw.redacted ?: false,
                format = raw.format?.takeIf { it.isNotBlank() } ?: "jpeg-sequence",
                frames = frames
            )
        )
    }

    internal fun isStagingDirName(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.startsWith(".") || lower.endsWith(".tmp") || lower.endsWith(".staging")
    }

    /**
     * Resolves a manifest frame filename strictly inside [eventDir] and only
     * allows `.jpg` / `.jpeg` files, blocking path traversal and arbitrary file reads.
     */
    fun resolveSafeFrameFile(eventDir: File, relativeFileName: String?): File? {
        if (relativeFileName.isNullOrBlank()) return null
        if (relativeFileName != relativeFileName.trim()) return null
        if (relativeFileName == "." || relativeFileName == "..") return null
        if (
            relativeFileName.contains('/') ||
            relativeFileName.contains('\\') ||
            relativeFileName.contains('\u0000')
        ) {
            return null
        }
        val lower = relativeFileName.lowercase(Locale.US)
        if (!lower.endsWith(".jpg") && !lower.endsWith(".jpeg")) return null

        return try {
            val canonicalDir = eventDir.canonicalFile
            val candidate = File(canonicalDir, relativeFileName).canonicalFile
            if (candidate.parentFile == canonicalDir) candidate else null
        } catch (_: Exception) {
            null
        }
    }

    fun classifyReason(reason: String): EventCategory {
        val upper = reason.uppercase(Locale.US)
        return when {
            upper == "MANUAL" || upper.startsWith("MANUAL ") || upper.startsWith("MANUAL:") ->
                EventCategory.MANUAL
            upper.contains("DANGER") || upper.contains("BRAKE") ->
                EventCategory.DANGER
            upper.contains("CAUTION") || upper.contains("SLOW DOWN") || upper.contains("CLOSING") ->
                EventCategory.CAUTION
            else ->
                EventCategory.ALERT
        }
    }

    fun filterEvents(
        events: List<SavedEvent>,
        filter: EventLogFilter,
        nowEpochMs: Long = System.currentTimeMillis()
    ): List<SavedEvent> = when (filter) {
        EventLogFilter.ALL -> events
        EventLogFilter.ALERTS -> events.filter { it.category != EventCategory.MANUAL }
        EventLogFilter.MANUAL -> events.filter { it.category == EventCategory.MANUAL }
        EventLogFilter.RECENT_24H -> {
            val cutoff = nowEpochMs - TWENTY_FOUR_HOURS_MS
            events.filter { event ->
                val ts = event.capturedAtEpochMs
                ts != null && ts >= cutoff
            }
        }
    }

    fun formatEventTimestamp(
        epochMs: Long?,
        locale: Locale = Locale.getDefault(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): String {
        if (epochMs == null || epochMs <= 0L) return "Unknown time"
        val formatter = SimpleDateFormat("yyyy-MM-dd  HH:mm:ss", locale).apply {
            this.timeZone = timeZone
        }
        return formatter.format(Date(epochMs))
    }

    fun formatDurationMs(durationMs: Long): String {
        if (durationMs <= 0L) return "0.0 s"
        if (durationMs < 1000L) return "${durationMs} ms"
        if (durationMs < 60_000L) {
            return String.format(Locale.US, "%.1f s", durationMs / 1000.0)
        }
        val totalSeconds = durationMs / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%dm %02ds", minutes, seconds)
    }

    fun formatClipClockMs(offsetMs: Long): String {
        val safe = offsetMs.coerceAtLeast(0L)
        val totalTenths = safe / 100L
        val tenths = totalTenths % 10L
        val totalSeconds = totalTenths / 10L
        val seconds = totalSeconds % 60L
        val minutes = totalSeconds / 60L
        return String.format(Locale.US, "%02d:%02d.%d", minutes, seconds, tenths)
    }

    fun computeFrameDelayMs(current: SavedEventFrame, next: SavedEventFrame): Long {
        val c = current.tMs
        val n = next.tMs
        if (c == null || n == null) return DEFAULT_FRAME_DELAY_MS
        val delta = n - c
        if (delta <= 0L) return DEFAULT_FRAME_DELAY_MS
        return delta.coerceIn(MIN_FRAME_DELAY_MS, MAX_FRAME_DELAY_MS)
    }

    fun frameOffsetMs(frames: List<SavedEventFrame>, index: Int): Long {
        if (frames.isEmpty() || index !in frames.indices) return 0L
        val firstT = frames.first().tMs
        val currentT = frames[index].tMs
        if (firstT != null && currentT != null && currentT >= firstT) {
            return currentT - firstT
        }
        return index * DEFAULT_FRAME_DELAY_MS
    }
}
