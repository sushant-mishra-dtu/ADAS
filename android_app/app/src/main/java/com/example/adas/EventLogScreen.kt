package com.example.adas

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.adas.eventlog.EventCategory
import com.example.adas.eventlog.EventFrameDecoder
import com.example.adas.eventlog.EventLogFilter
import com.example.adas.eventlog.EventLogLoadResult
import com.example.adas.eventlog.EventLogRepository
import com.example.adas.eventlog.FrameDecodeResult
import com.example.adas.eventlog.SavedEvent
import com.example.adas.eventlog.TimestampSource
import com.example.adas.theme.AdasTheme
import com.example.adas.theme.HudFontFamily
import java.io.File
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen saved event log backed by `filesDir/events/<id>/event.json`
 * manifests written by [com.example.adas.rec.EventRecorder].
 * Preserves dynamic Light/Dark theme support and the `EventLogScreen(onBack)` API.
 */
@Composable
fun EventLogScreen(onBack: () -> Unit) {
    EventLogScreen(onBack, uploadStatus = AdasViewModel.UploadStatus.IDLE)
}

@Composable
fun EventLogScreen(
    onBack: () -> Unit,
    uploadStatus: AdasViewModel.UploadStatus = AdasViewModel.UploadStatus.IDLE,
    onUploadClip: ((File) -> Unit)? = null
) {
    val colors = AdasTheme.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var isLoading by remember { mutableStateOf(true) }
    var events by remember { mutableStateOf<List<SavedEvent>>(emptyList()) }
    var skippedCorruptCount by remember { mutableIntStateOf(0) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var selectedFilter by remember { mutableStateOf(EventLogFilter.ALL) }
    var deleteCandidate by remember { mutableStateOf<SavedEvent?>(null) }
    var activePlaybackEvent by remember { mutableStateOf<SavedEvent?>(null) }

    suspend fun loadSavedEvents() {
        isLoading = true
        loadError = null
        val result = withContext(Dispatchers.IO) {
            EventLogRepository.loadEvents(EventLogRepository.eventsRoot(context.filesDir))
        }
        when (result) {
            is EventLogLoadResult.Success -> {
                events = result.events
                skippedCorruptCount = result.skippedCorruptCount
                loadError = null
            }
            is EventLogLoadResult.Error -> {
                events = emptyList()
                skippedCorruptCount = 0
                loadError = result.message
            }
        }
        isLoading = false
    }

    LaunchedEffect(Unit) {
        loadSavedEvents()
    }

    val nowEpochMs = remember(events, selectedFilter) { System.currentTimeMillis() }
    val filteredEvents = remember(events, selectedFilter, nowEpochMs) {
        EventLogRepository.filterEvents(events, selectedFilter, nowEpochMs)
    }
    val alertCount = remember(events) {
        events.count { it.category != EventCategory.MANUAL }
    }
    val manualCount = remember(events) {
        events.count { it.category == EventCategory.MANUAL }
    }
    val recentCount = remember(events, nowEpochMs) {
        EventLogRepository.filterEvents(events, EventLogFilter.RECENT_24H, nowEpochMs).size
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .navigationBarsPadding()
    ) {
        Column(modifier = Modifier.fillMaxSize()) {

            Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                RoundAction(Symbol.Back, "Back", onBack)
                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                    Text("Saved events", style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
                    Text(when {
                        isLoading -> "Loading clips…"
                        loadError != null -> "Storage unavailable"
                        else -> "$alertCount alerts · $manualCount manual"
                    }, style = MaterialTheme.typography.bodyMedium, color = colors.hudDim)
                }
                RoundAction(Symbol.Refresh, "Refresh clips") {
                    if (!isLoading) scope.launch { loadSavedEvents() }
                }
            }

            // ── Filter chips ─────────────────────────────────────────────────────
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                EventLogFilter.entries.forEach { filter ->
                    val count = when (filter) {
                        EventLogFilter.ALL -> events.size
                        EventLogFilter.ALERTS -> alertCount
                        EventLogFilter.MANUAL -> manualCount
                        EventLogFilter.RECENT_24H -> recentCount
                    }
                    FilterChip(
                        label = "${filter.label.lowercase().replaceFirstChar { it.uppercase() }}  $count",
                        selected = selectedFilter == filter,
                        onClick = { selectedFilter = filter }
                    )
                }
            }

            HorizontalDivider(color = colors.hudDim.copy(alpha = 0.2f))

            // ── Body states ──────────────────────────────────────────────────────
            when {
                isLoading -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(
                                color = colors.cyan,
                                modifier = Modifier.size(32.dp),
                                strokeWidth = 2.5.dp
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "Loading clips…",
                                fontFamily = HudFontFamily,
                                fontSize = 14.sp,
                                letterSpacing = 0.25.sp,
                                color = colors.hudDim
                            )
                        }
                    }
                }

                loadError != null -> {
                    StatusStateCard(
                        title = "Storage unavailable",
                        message = loadError ?: "Failed to read saved event manifests.",
                        actionLabel = "Retry",
                        accentColor = colors.danger,
                        onAction = { scope.launch { loadSavedEvents() } }
                    )
                }

                events.isEmpty() && skippedCorruptCount > 0 -> {
                    StatusStateCard(
                        title = "Some clips are unreadable",
                        message = "Could not read the details for $skippedCorruptCount saved events.",
                        actionLabel = "Retry",
                        accentColor = colors.amber,
                        onAction = { scope.launch { loadSavedEvents() } }
                    )
                }

                events.isEmpty() -> {
                    StatusStateCard(
                        title = "No clips yet",
                        message = "Clips appear here after a collision warning or when you tap Record during a drive.",
                        actionLabel = "Refresh",
                        accentColor = colors.cyan,
                        onAction = { scope.launch { loadSavedEvents() } }
                    )
                }

                filteredEvents.isEmpty() -> {
                    StatusStateCard(
                        title = "No matching clips",
                        message = "No saved clips match the ${selectedFilter.label} filter.",
                        actionLabel = "Show all",
                        accentColor = colors.cyan,
                        onAction = { selectedFilter = EventLogFilter.ALL }
                    )
                }

                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item { Spacer(modifier = Modifier.height(6.dp)) }

                        if (skippedCorruptCount > 0) {
                            item(key = "corrupt_banner") {
                                CorruptWarningBanner(count = skippedCorruptCount)
                            }
                        }

                        items(filteredEvents, key = { it.id }) { event ->
                            SavedEventCard(
                                event = event,
                                onClick = { activePlaybackEvent = event }
                            )
                        }

                        item { Spacer(modifier = Modifier.height(24.dp)) }
                    }
                }
            }
        }
    }

    activePlaybackEvent?.let { event ->
        EventPlaybackDialog(
            event = event,
            uploadStatus = uploadStatus,
            onUploadClip = onUploadClip,
            onDismiss = { activePlaybackEvent = null },
            onDelete = {
                activePlaybackEvent = null
                deleteCandidate = event
            }
        )
    }
    deleteCandidate?.let { event ->
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            title = { Text("Delete this event?") },
            text = { Text("This permanently removes the saved frames for " + event.reason) },
            dismissButton = {
                TextButton(onClick = { deleteCandidate = null }) { Text("Cancel") }
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteCandidate = null
                    scope.launch {
                        isLoading = true
                        val deleted = withContext(Dispatchers.IO) {
                            EventLogRepository.deleteEvent(EventLogRepository.eventsRoot(context.filesDir), event)
                        }
                        loadSavedEvents()
                        if (!deleted) loadError = "Could not delete the selected event."
                    }
                }) { Text("Delete", color = colors.danger) }
            }
        )
    }
}

@Composable
private fun CorruptWarningBanner(count: Int) {
    val colors = AdasTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(colors.amber.copy(alpha = 0.12f))
            .border(1.dp, colors.amber.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "⚠ Skipped $count unreadable event manifest(s).",
            fontFamily = HudFontFamily,
            fontSize = 13.sp,
            color = colors.amber
        )
    }
}

@Composable
private fun StatusStateCard(
    title: String,
    message: String,
    actionLabel: String,
    accentColor: Color,
    onAction: () -> Unit
) {
    val colors = AdasTheme.colors
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 400.dp).verticalScroll(rememberScrollState()).padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(80.dp).background(colors.surface, RoundedCornerShape(24.dp)),
                contentAlignment = Alignment.Center) {
                Glyph(Symbol.Clips, accentColor, Modifier.size(34.dp))
            }
            Text(title, style = MaterialTheme.typography.titleLarge, color = colors.textPrimary)
            Text(message, style = MaterialTheme.typography.bodyLarge, color = colors.hudDim,
                textAlign = TextAlign.Center)
            TextButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

@Composable
private fun SavedEventCard(
    event: SavedEvent,
    onClick: () -> Unit
) {
    val colors = AdasTheme.colors
    val accentColor = when (event.category) {
        EventCategory.DANGER -> colors.pink
        EventCategory.CAUTION -> colors.amber
        EventCategory.ALERT -> colors.amber
        EventCategory.MANUAL -> colors.cyan
    }
    val categoryLabel = when (event.category) {
        EventCategory.DANGER -> "DANGER"
        EventCategory.CAUTION -> "CAUTION"
        EventCategory.ALERT -> "ALERT"
        EventCategory.MANUAL -> "MANUAL"
    }
    val formattedTime = remember(event.capturedAtEpochMs) {
        EventLogRepository.formatEventTimestamp(event.capturedAtEpochMs)
    }
    val formattedDuration = remember(event.durationMs) {
        EventLogRepository.formatDurationMs(event.durationMs)
    }
    val hasFrames = event.frames.isNotEmpty()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(colors.surface)
            .border(1.dp, colors.hudDim.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(accentColor)
        )

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = categoryLabel,
                    fontFamily = HudFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    letterSpacing = 0.25.sp,
                    color = accentColor
                )
                if (event.timestampSource == TimestampSource.FILE_FALLBACK) {
                    Text(
                        text = "· FILE TIME",
                        fontFamily = HudFontFamily,
                        fontSize = 12.sp,
                        color = colors.hudDim
                    )
                }
            }

            Spacer(modifier = Modifier.height(3.dp))

            Text(
                text = event.reason.removePrefix("⚠️").trim(),
                fontFamily = HudFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                color = colors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = formattedTime,
                fontFamily = HudFontFamily,
                fontSize = 13.sp,
                color = colors.hudText
            )

            Spacer(modifier = Modifier.height(2.dp))

            Text(
                text = "$formattedDuration  ·  ${event.frameCount} frames",
                fontFamily = HudFontFamily,
                fontSize = 13.sp,
                color = colors.hudDim
            )
        }

        Spacer(modifier = Modifier.width(8.dp))

        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(
                    if (hasFrames) colors.cyan.copy(alpha = 0.14f)
                    else colors.hudDim.copy(alpha = 0.12f)
                )
                .padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
            Text(
                text = if (hasFrames) "Play" else "Empty",
                fontFamily = HudFontFamily,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                letterSpacing = 0.sp,
                color = if (hasFrames) colors.cyan else colors.hudDim
            )
        }
    }
}

@Composable
private fun FilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colors = AdasTheme.colors
    Box(
        modifier = Modifier
            .heightIn(min = 44.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(
                if (selected) colors.cyan.copy(alpha = 0.15f)
                else colors.surface
            )
            .border(
                width = 1.dp,
                color = if (selected) colors.cyan.copy(alpha = 0.45f) else colors.hudDim.copy(alpha = 0.15f),
                shape = RoundedCornerShape(20.dp)
            )
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp)
    ) {
        Text(
            text = label,
            fontFamily = HudFontFamily,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            fontSize = 13.sp,
            color = if (selected) colors.cyan else colors.hudDim,
            letterSpacing = 0.sp
        )
    }
}

@Composable
private fun EventPlaybackDialog(
    event: SavedEvent,
    uploadStatus: AdasViewModel.UploadStatus,
    onUploadClip: ((File) -> Unit)?,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = AdasTheme.colors
    val frames = event.frames
    var currentIndex by remember(event.id) { mutableIntStateOf(0) }
    var isPlaying by remember(event.id) { mutableStateOf(frames.size > 1) }
    var decodedBitmap by remember(event.id) { mutableStateOf<ImageBitmap?>(null) }
    var frameError by remember(event.id) { mutableStateOf<String?>(null) }
    var isDecodingFrame by remember(event.id) { mutableStateOf(frames.isNotEmpty()) }

    // Safely decode only the active frame off the main thread.
    LaunchedEffect(event.id, currentIndex) {
        val frame = frames.getOrNull(currentIndex)
        if (frame == null) {
            decodedBitmap = null
            frameError = "No playable JPEG frames found in this clip."
            isDecodingFrame = false
            return@LaunchedEffect
        }

        isDecodingFrame = true
        when (val result = EventFrameDecoder.decodeFrame(frame, event.directory)) {
            is FrameDecodeResult.Success -> {
                decodedBitmap = result.bitmap.asImageBitmap()
                frameError = null
            }
            is FrameDecodeResult.Error -> {
                decodedBitmap = null
                frameError = result.message
            }
        }
        isDecodingFrame = false
    }

    // Advance through the JPEG sequence according to recorded frame timestamps.
    LaunchedEffect(event.id, isPlaying) {
        if (!isPlaying || frames.size <= 1) {
            if (frames.size <= 1) isPlaying = false
            return@LaunchedEffect
        }
        while (isActive && isPlaying) {
            if (currentIndex >= frames.lastIndex) {
                isPlaying = false
                break
            }
            val delayMs = EventLogRepository.computeFrameDelayMs(
                frames[currentIndex],
                frames[currentIndex + 1]
            )
            delay(delayMs)
            if (!isActive || !isPlaying) break
            if (currentIndex < frames.lastIndex) {
                currentIndex += 1
            } else {
                isPlaying = false
            }
        }
    }

    val totalDurationMs = remember(event.id) {
        if (event.durationMs > 0L) event.durationMs
        else if (frames.isNotEmpty()) EventLogRepository.frameOffsetMs(frames, frames.lastIndex)
        else 0L
    }
    val currentOffsetMs = remember(event.id, currentIndex) {
        EventLogRepository.frameOffsetMs(frames, currentIndex)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background.copy(alpha = 0.94f))
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(14.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.surface)
                    .border(1.dp, colors.glassStroke, RoundedCornerShape(14.dp))
                    .padding(14.dp)
            ) {
                // ── Player Header ────────────────────────────────────────────────
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = event.reason.removePrefix("⚠️").trim(),
                            fontFamily = HudFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = colors.textPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "${EventLogRepository.formatEventTimestamp(event.capturedAtEpochMs)}  ·  ${EventLogRepository.formatDurationMs(totalDurationMs)}  ·  ${event.frameCount} frames",
                            fontFamily = HudFontFamily,
                            fontSize = 13.sp,
                            color = colors.hudDim,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    TextButton(onClick = onDelete) { Text("Delete", color = colors.danger) }
                    RoundAction(Symbol.Close, "Close playback", onDismiss)
                }

                Spacer(modifier = Modifier.height(10.dp))

                // ── JPEG Frame Viewport ──────────────────────────────────────────
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(min = 80.dp, max = 360.dp)
                        .fillMaxSize()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.background)
                        .border(1.dp, colors.hudDim.copy(alpha = 0.2f), RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    val bitmap = decodedBitmap
                    if (bitmap != null && frameError == null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = "Event frame ${currentIndex + 1}",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit
                        )
                    } else if (frameError != null) {
                        Text(
                            text = frameError ?: "Frame unavailable",
                            fontFamily = HudFontFamily,
                            fontSize = 14.sp,
                            color = colors.amber,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(16.dp)
                        )
                    } else if (isDecodingFrame) {
                        CircularProgressIndicator(
                            color = colors.cyan,
                            modifier = Modifier.size(28.dp),
                            strokeWidth = 2.dp
                        )
                    }

                    // Overlay frame badge
                    if (frames.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(8.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(colors.glass)
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "FRAME ${currentIndex + 1}/${frames.size}",
                                fontFamily = HudFontFamily,
                                fontSize = 12.sp,
                                color = colors.cyan
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // ── Timeline & Seek Bar ──────────────────────────────────────────
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = EventLogRepository.formatClipClockMs(currentOffsetMs),
                        fontFamily = HudFontFamily,
                        fontSize = 13.sp,
                        color = colors.hudText
                    )
                    Text(
                        text = "Check for faces",
                        fontFamily = HudFontFamily,
                        fontSize = 12.sp,
                        color = colors.hudDim
                    )
                    Text(
                        text = EventLogRepository.formatClipClockMs(totalDurationMs),
                        fontFamily = HudFontFamily,
                        fontSize = 13.sp,
                        color = colors.hudText
                    )
                }

                if (frames.size > 1) {
                    Slider(
                        value = currentIndex.toFloat(),
                        onValueChange = { pos ->
                            isPlaying = false
                            currentIndex = pos.roundToInt().coerceIn(0, frames.lastIndex)
                        },
                        valueRange = 0f..frames.lastIndex.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = colors.cyan,
                            activeTrackColor = colors.cyan,
                            inactiveTrackColor = colors.hudDim.copy(alpha = 0.3f)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    Spacer(modifier = Modifier.height(10.dp))
                }

                // ── Playback Controls ────────────────────────────────────────────
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PlaybackControlButton(
                        symbol = Symbol.First, label = "First frame",
                        enabled = frames.isNotEmpty() && currentIndex > 0,
                        onClick = {
                            isPlaying = false
                            currentIndex = 0
                        }
                    )
                    PlaybackControlButton(
                        symbol = Symbol.Prev, label = "Previous frame",
                        enabled = frames.isNotEmpty() && currentIndex > 0,
                        onClick = {
                            isPlaying = false
                            currentIndex = (currentIndex - 1).coerceAtLeast(0)
                        }
                    )
                    PlaybackControlButton(
                        symbol = if (isPlaying) Symbol.Pause else Symbol.Play,
                        label = if (isPlaying) "Pause" else "Play",
                        enabled = frames.size > 1,
                        highlighted = true,
                        onClick = {
                            if (isPlaying) {
                                isPlaying = false
                            } else {
                                if (currentIndex >= frames.lastIndex) {
                                    currentIndex = 0
                                }
                                isPlaying = true
                            }
                        }
                    )
                    PlaybackControlButton(
                        symbol = Symbol.Forward, label = "Next frame",
                        enabled = frames.isNotEmpty() && currentIndex < frames.lastIndex,
                        onClick = {
                            isPlaying = false
                            currentIndex = (currentIndex + 1).coerceAtMost(frames.lastIndex)
                        }
                    )
                    PlaybackControlButton(
                        symbol = Symbol.Last, label = "Last frame",
                        enabled = frames.isNotEmpty() && currentIndex < frames.lastIndex,
                        onClick = {
                            isPlaying = false
                            currentIndex = frames.lastIndex
                        }
                    )
                }
                if (onUploadClip != null) {
                    val label = when (uploadStatus) {
                        AdasViewModel.UploadStatus.IDLE -> "Upload"
                        AdasViewModel.UploadStatus.UPLOADING -> "Uploading…"
                        AdasViewModel.UploadStatus.SUCCESS -> "Uploaded"
                        AdasViewModel.UploadStatus.FAILED -> "Retry"
                    }
                    TextButton(
                        onClick = { onUploadClip(event.directory) },
                        enabled = uploadStatus != AdasViewModel.UploadStatus.UPLOADING,
                        modifier = Modifier.align(Alignment.End),
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = colors.cyan,
                            disabledContentColor = colors.hudDim
                        )
                    ) { Text(label) }
                }
            }
        }
    }
}

@Composable
private fun PlaybackControlButton(
    symbol: Symbol,
    label: String,
    enabled: Boolean,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    val colors = AdasTheme.colors
    val fg = when {
        !enabled -> colors.hudDim.copy(alpha = 0.45f)
        highlighted -> colors.cyan
        else -> colors.textPrimary
    }
    val bg = when {
        !enabled -> colors.background.copy(alpha = 0.5f)
        highlighted -> colors.cyan.copy(alpha = 0.16f)
        else -> colors.background
    }
    IconButton(onClick = onClick, enabled = enabled,
        modifier = Modifier.size(48.dp).semantics { contentDescription = label }) {
        Box(Modifier.size(42.dp).background(bg, CircleShape), contentAlignment = Alignment.Center) {
            Glyph(symbol, fg)
        }
    }
}
