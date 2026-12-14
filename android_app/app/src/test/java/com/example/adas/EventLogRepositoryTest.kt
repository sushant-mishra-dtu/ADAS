package com.example.adas

import com.example.adas.eventlog.EventCategory
import com.example.adas.eventlog.EventLogFilter
import com.example.adas.eventlog.EventLogLoadResult
import com.example.adas.eventlog.EventLogRepository
import com.example.adas.eventlog.SavedEventFrame
import com.example.adas.eventlog.TimestampSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale
import java.util.TimeZone

/**
 * JVM unit tests for [EventLogRepository]: manifest parsing, legacy timestamp
 * fallback, staging/corrupt handling, path traversal guards, filtering, and
 * playback timing helpers.
 */
class EventLogRepositoryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `missing events directory returns empty success`() {
        val missing = File(tempFolder.root, "events")
        val result = EventLogRepository.loadEvents(missing)
        assertTrue(result is EventLogLoadResult.Success)
        val success = result as EventLogLoadResult.Success
        assertTrue(success.events.isEmpty())
        assertEquals(0, success.skippedCorruptCount)
    }

    @Test
    fun `events path as file returns error`() {
        val file = tempFolder.newFile("events")
        val result = EventLogRepository.loadEvents(file)
        assertTrue(result is EventLogLoadResult.Error)
    }

    @Test
    fun `parses capturedAtEpochMs and falls back to manifest file timestamp for legacy clips`() {
        val eventsDir = tempFolder.newFolder("events")

        // Legacy clip without capturedAtEpochMs
        val legacyDir = File(eventsDir, "1000").apply { mkdirs() }
        File(legacyDir, "frame_0000.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(legacyDir, "frame_0001.jpg").writeBytes(byteArrayOf(4, 5, 6))
        val legacyManifest = File(legacyDir, "event.json")
        legacyManifest.writeText(
            """
            {
              "reason": "MANUAL",
              "triggeredAtMs": 1000,
              "frameCount": 2,
              "durationMs": 500,
              "redacted": true,
              "format": "jpeg-sequence",
              "frames": [
                { "file": "frame_0000.jpg", "tMs": 500 },
                { "file": "frame_0001.jpg", "tMs": 1000 }
              ]
            }
            """.trimIndent()
        )
        val fallbackEpoch = 1_700_000_000_000L
        legacyManifest.setLastModified(fallbackEpoch)

        // Newer clip with explicit capturedAtEpochMs
        val newerDir = File(eventsDir, "2000").apply { mkdirs() }
        File(newerDir, "frame_0000.jpg").writeBytes(byteArrayOf(7, 8, 9))
        val newerEpoch = 1_750_000_000_000L
        File(newerDir, "event.json").writeText(
            """
            {
              "reason": "⚠️  PERSON AHEAD — BRAKE!  ·  TTC 1.2s",
              "triggeredAtMs": 2000,
              "capturedAtEpochMs": $newerEpoch,
              "frameCount": 1,
              "durationMs": 0,
              "redacted": true,
              "format": "jpeg-sequence",
              "frames": [
                { "file": "frame_0000.jpg", "tMs": 2000 }
              ]
            }
            """.trimIndent()
        )

        val result = EventLogRepository.loadEvents(eventsDir) as EventLogLoadResult.Success
        assertEquals(0, result.skippedCorruptCount)
        assertEquals(2, result.events.size)

        // Sorted newest first
        val first = result.events[0]
        assertEquals("2000", first.id)
        assertEquals(newerEpoch, first.capturedAtEpochMs)
        assertEquals(TimestampSource.MANIFEST, first.timestampSource)
        assertEquals(EventCategory.DANGER, first.category)
        assertEquals(1, first.frameCount)

        val second = result.events[1]
        assertEquals("1000", second.id)
        assertEquals(TimestampSource.FILE_FALLBACK, second.timestampSource)
        assertTrue((second.capturedAtEpochMs ?: 0L) > 0L)
        assertEquals(EventCategory.MANUAL, second.category)
        assertEquals(500L, second.durationMs)
        assertEquals(2, second.frameCount)
    }

    @Test
    fun `computes duration from frames when durationMs is missing or zero`() {
        val eventsDir = tempFolder.newFolder("events")
        val dir = File(eventsDir, "clip1").apply { mkdirs() }
        File(dir, "frame_0000.jpg").writeBytes(byteArrayOf(1))
        File(dir, "frame_0001.jpg").writeBytes(byteArrayOf(2))
        File(dir, "event.json").writeText(
            """
            {
              "reason": "CAUTION: vehicle closing",
              "triggeredAtMs": 5000,
              "capturedAtEpochMs": 1750000000000,
              "frames": [
                { "file": "frame_0000.jpg", "tMs": 4200 },
                { "file": "frame_0001.jpg", "tMs": 5450 }
              ]
            }
            """.trimIndent()
        )

        val result = EventLogRepository.loadEvents(eventsDir) as EventLogLoadResult.Success
        assertEquals(1, result.events.size)
        assertEquals(1250L, result.events.first().durationMs)
        assertEquals(EventCategory.CAUTION, result.events.first().category)
    }

    @Test
    fun `ignores staging directories and counts corrupt manifests`() {
        val eventsDir = tempFolder.newFolder("events")

        // Staging dir should be ignored silently
        val staging = File(eventsDir, ".tmp-999").apply { mkdirs() }
        File(staging, "frame_0000.jpg").writeBytes(byteArrayOf(1))

        val stagingSuffix = File(eventsDir, "888.tmp").apply { mkdirs() }
        File(stagingSuffix, "frame_0000.jpg").writeBytes(byteArrayOf(1))

        // Corrupt JSON manifest
        val corrupt = File(eventsDir, "bad_clip").apply { mkdirs() }
        File(corrupt, "event.json").writeText("{not valid json")

        // Valid clip
        val valid = File(eventsDir, "good_clip").apply { mkdirs() }
        File(valid, "frame_0000.jpg").writeBytes(byteArrayOf(1))
        File(valid, "event.json").writeText(
            """
            {
              "reason": "MANUAL",
              "triggeredAtMs": 100,
              "capturedAtEpochMs": 1750000000000,
              "frameCount": 1,
              "durationMs": 0,
              "frames": [{ "file": "frame_0000.jpg", "tMs": 100 }]
            }
            """.trimIndent()
        )

        val result = EventLogRepository.loadEvents(eventsDir) as EventLogLoadResult.Success
        assertEquals(1, result.events.size)
        assertEquals("good_clip", result.events.first().id)
        assertEquals(1, result.skippedCorruptCount)
    }

    @Test
    fun `resolveSafeFrameFile blocks traversal and non-jpeg files`() {
        val eventDir = tempFolder.newFolder("events", "clip")
        assertNotNull(EventLogRepository.resolveSafeFrameFile(eventDir, "frame_0000.jpg"))
        assertNotNull(EventLogRepository.resolveSafeFrameFile(eventDir, "frame_0001.JPEG"))

        assertNull(EventLogRepository.resolveSafeFrameFile(eventDir, "../secret.jpg"))
        assertNull(EventLogRepository.resolveSafeFrameFile(eventDir, "sub/frame_0000.jpg"))
        assertNull(EventLogRepository.resolveSafeFrameFile(eventDir, "sub\\frame_0000.jpg"))
        assertNull(EventLogRepository.resolveSafeFrameFile(eventDir, "/etc/passwd.jpg"))
        assertNull(EventLogRepository.resolveSafeFrameFile(eventDir, "event.json"))
        assertNull(EventLogRepository.resolveSafeFrameFile(eventDir, ""))
        assertNull(EventLogRepository.resolveSafeFrameFile(eventDir, null))
    }

    @Test
    fun `filters events by alerts manual and last 24h`() {
        val eventsDir = tempFolder.newFolder("events")
        val now = 1_800_000_000_000L
        val twoHoursAgo = now - 2L * 60L * 60L * 1000L
        val threeDaysAgo = now - 72L * 60L * 60L * 1000L

        fun writeClip(id: String, reason: String, epochMs: Long) {
            val dir = File(eventsDir, id).apply { mkdirs() }
            File(dir, "frame_0000.jpg").writeBytes(byteArrayOf(1))
            File(dir, "event.json").writeText(
                """
                {
                  "reason": "$reason",
                  "triggeredAtMs": 100,
                  "capturedAtEpochMs": $epochMs,
                  "frameCount": 1,
                  "durationMs": 1000,
                  "frames": [{ "file": "frame_0000.jpg", "tMs": 100 }]
                }
                """.trimIndent()
            )
        }

        writeClip("1", "MANUAL", twoHoursAgo)
        writeClip("2", "DANGER: person ahead", threeDaysAgo)
        writeClip("3", "CAUTION: vehicle closing", twoHoursAgo)

        val loaded = (EventLogRepository.loadEvents(eventsDir) as EventLogLoadResult.Success).events
        assertEquals(3, EventLogRepository.filterEvents(loaded, EventLogFilter.ALL, now).size)
        assertEquals(2, EventLogRepository.filterEvents(loaded, EventLogFilter.ALERTS, now).size)
        assertEquals(1, EventLogRepository.filterEvents(loaded, EventLogFilter.MANUAL, now).size)
        assertEquals(2, EventLogRepository.filterEvents(loaded, EventLogFilter.RECENT_24H, now).size)
    }

    @Test
    fun `formatting and frame delay helpers clamp edge cases`() {
        val dummyFile = File(tempFolder.root, "frame_0000.jpg")
        assertEquals(
            EventLogRepository.DEFAULT_FRAME_DELAY_MS,
            EventLogRepository.computeFrameDelayMs(
                SavedEventFrame(dummyFile, "frame_0000.jpg", 1000L),
                SavedEventFrame(dummyFile, "frame_0001.jpg", 900L)
            )
        )
        assertEquals(
            EventLogRepository.MIN_FRAME_DELAY_MS,
            EventLogRepository.computeFrameDelayMs(
                SavedEventFrame(dummyFile, "frame_0000.jpg", 1000L),
                SavedEventFrame(dummyFile, "frame_0001.jpg", 1002L)
            )
        )
        assertEquals(
            EventLogRepository.MAX_FRAME_DELAY_MS,
            EventLogRepository.computeFrameDelayMs(
                SavedEventFrame(dummyFile, "frame_0000.jpg", 1000L),
                SavedEventFrame(dummyFile, "frame_0001.jpg", 10_000L)
            )
        )
        assertEquals("0.0 s", EventLogRepository.formatDurationMs(0L))
        assertEquals("500 ms", EventLogRepository.formatDurationMs(500L))
        assertEquals("12.4 s", EventLogRepository.formatDurationMs(12_400L))
        assertEquals("1m 05s", EventLogRepository.formatDurationMs(65_000L))
        assertEquals("00:04.2", EventLogRepository.formatClipClockMs(4_250L))
        assertEquals(
            "1970-01-01  00:00:01",
            EventLogRepository.formatEventTimestamp(1000L, Locale.US, TimeZone.getTimeZone("UTC"))
        )
        assertEquals("Unknown time", EventLogRepository.formatEventTimestamp(null))
    }
    @Test
    fun deleteOnlySelectedEventAndRejectUnrelatedFiles() {
        val root = tempFolder.newFolder("saved")
        val first = File(root, "1").apply { mkdir() }
        val second = File(root, "2").apply { mkdir() }
        for (dir in listOf(first, second)) {
            File(dir, "event.json").writeText("""{"reason":"MANUAL","frames":[{"file":"frame_0000.jpg"}]}""")
            File(dir, "frame_0000.jpg").writeBytes(byteArrayOf(1))
        }
        val clips = (EventLogRepository.loadEvents(root) as EventLogLoadResult.Success).events
        assertTrue(EventLogRepository.deleteEvent(root, clips.single { it.id == "1" }))
        assertTrue(!first.exists() && second.isDirectory)
        File(second, "notes.txt").writeText("Keep")
        assertTrue(!EventLogRepository.deleteEvent(root, clips.single { it.id == "2" }))
        assertTrue(File(second, "notes.txt").exists())
    }
}
