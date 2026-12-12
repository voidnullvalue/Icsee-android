package com.voidnullvalue.icseelocal.recordings

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlin.math.roundToLong

/** Shared by live's Recordings tab and the full browser. */
@UnstableApi
@Composable
fun RecordingBrowser(
    cameraId: String,
    channelIndex: Int,
    viewModel: RecordingViewModel,
    compact: Boolean = false,
) {
    var browserChannel by
        rememberSaveable(cameraId, channelIndex) { mutableIntStateOf(channelIndex) }
    var channelMenu by remember { mutableStateOf(false) }
    val catalog by viewModel.state.collectAsState()
    val playback by viewModel.playback.state.collectAsState()
    val engine by viewModel.playback.player.collectAsState()
    val audio by viewModel.playback.audio.collectAsState()
    val activity =
        generateSequence(LocalContext.current) {
                (it as? android.content.ContextWrapper)?.baseContext
            }
            .filterIsInstance<android.app.Activity>()
            .firstOrNull()
    DisposableEffect(cameraId, browserChannel) {
        viewModel.enter(cameraId, browserChannel)
        onDispose { if (activity?.isChangingConfigurations != true) viewModel.leave() }
    }
    var date by remember(catalog.day) { mutableStateOf(catalog.day?.toString().orEmpty()) }
    var jump by remember { mutableStateOf("12:00:00") }
    var formError by remember { mutableStateOf<String?>(null) }
    var fullscreen by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var exportDialog by remember { mutableStateOf(false) }
    val selected =
        playback.actual
            ?: playback.requested
            ?: catalog.timeline.segments.lastOrNull()?.identity?.begin
    fun togglePlayback() {
        if (
            playback.phase in
                setOf(
                    PlaybackPhase.Playing,
                    PlaybackPhase.Buffering,
                    PlaybackPhase.Seeking,
                    PlaybackPhase.Connecting,
                )
        )
            viewModel.playback.pause()
        else if (playback.phase == PlaybackPhase.Idle) viewModel.latest()
        else viewModel.playback.resume()
    }
    @Composable
    fun Surface(modifier: Modifier) {
        Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
            key(catalog.cameraId, catalog.channel) {
                AndroidView(
                    factory = { ctx ->
                        PlayerView(ctx).apply {
                            useController = false
                            keepScreenOn = true
                            setKeepContentOnPlayerReset(true)
                        }
                    },
                    update = { it.player = engine },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (
                playback.phase in
                    setOf(
                        PlaybackPhase.Connecting,
                        PlaybackPhase.Buffering,
                        PlaybackPhase.Seeking,
                        PlaybackPhase.Reconnecting,
                    )
            )
                CircularProgressIndicator()
            if (
                engine == null ||
                    playback.phase in setOf(PlaybackPhase.Error, PlaybackPhase.NoFootage)
            )
                Text(
                    playback.error ?: playback.phase.name,
                    color = Color.White,
                    modifier = Modifier.padding(16.dp),
                )
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${catalog.cameraName} · Channel ${catalog.channel+1}",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
            )
            if (catalog.channelCount > 1)
                Box {
                    TextButton(onClick = { channelMenu = true }) { Text("Channel…") }
                    DropdownMenu(
                        expanded = channelMenu,
                        onDismissRequest = { channelMenu = false },
                    ) {
                        repeat(catalog.channelCount) { index ->
                            DropdownMenuItem(
                                text = { Text("Channel ${index+1}") },
                                onClick = {
                                    channelMenu = false
                                    browserChannel = index
                                },
                            )
                        }
                    }
                }
        }
        Text("Camera-local recording time", style = MaterialTheme.typography.labelSmall)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = date,
                onValueChange = { date = it },
                label = { Text("Date (YYYY-MM-DD)") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    val parsed = runCatching { LocalDate.parse(date) }.getOrNull()
                    if (parsed != null) {
                        formError = null
                        viewModel.selectDay(parsed)
                    } else formError = "Enter a valid date"
                }
            ) {
                Text("Open")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { catalog.day?.let { viewModel.selectDay(it.minusDays(1)) } }) {
                Text("Previous day")
            }
            TextButton(onClick = { catalog.day?.let { viewModel.selectDay(it.plusDays(1)) } }) {
                Text("Next day")
            }
            TextButton(onClick = { catalog.day?.let { viewModel.selectDay(it, true) } }) {
                Text("Refresh")
            }
        }
        catalog.bounds?.let {
            Text(
                "Storage span: ${it.first} – ${it.second}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (catalog.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        catalog.message?.let {
            Text(
                it,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (!fullscreen) Surface(Modifier.fillMaxWidth().height(if (compact) 180.dp else 240.dp))
        Text(
            selected?.wireTime() ?: "Select recorded time",
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            "${playback.phase} · ${playback.confidence.name.lowercase().replace('_',' ')} · $audio",
            style = MaterialTheme.typography.bodySmall,
        )
        playback.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = { viewModel.playback.jump(-10) }) { Text("−10s") }
            Button(onClick = { togglePlayback() }) {
                Text(
                    if (
                        playback.phase == PlaybackPhase.Playing ||
                            playback.phase == PlaybackPhase.Buffering
                    )
                        "Pause"
                    else "Play"
                )
            }
            TextButton(onClick = { viewModel.playback.jump(10) }) { Text("+10s") }
            TextButton(onClick = { fullscreen = true }) { Text("Fullscreen") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { viewModel.latest() }) { Text("Latest") }
            TextButton(onClick = { viewModel.playback.retry() }) { Text("Retry") }
            TextButton(onClick = { viewModel.reconnect() }) { Text("Reconnect") }
        }
        if (playback.phase == PlaybackPhase.Error)
            TextButton(onClick = { viewModel.playback.useDownloadTransport() }) {
                Text("Try compatibility playback")
            }
        if (playback.phase == PlaybackPhase.NoFootage)
            Button(onClick = { viewModel.playback.nextFootage() }) {
                Text("Next available footage")
            }
        var speed by remember { mutableFloatStateOf(1f) }
        var volume by remember { mutableFloatStateOf(1f) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = {
                    speed =
                        when (speed) {
                            .5f -> 1f
                            1f -> 2f
                            2f -> 4f
                            else -> .5f
                        }
                    viewModel.playback.setSpeed(speed)
                }
            ) {
                Text("${speed}×")
            }
            TextButton(
                onClick = {
                    volume = if (volume > 0) 0f else 1f
                    viewModel.playback.setVolume(volume)
                }
            ) {
                Text(if (volume == 0f) "Unmute" else "Mute")
            }
            Slider(
                value = volume,
                onValueChange = {
                    volume = it
                    viewModel.playback.setVolume(it)
                },
                modifier = Modifier.weight(1f),
            )
        }
        catalog.day?.let { day ->
            RecordingTimelineView(day, catalog.timeline, selected, viewModel::seek)
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = jump,
                    onValueChange = { jump = it },
                    label = { Text("Jump (HH:mm:ss)") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        val time = runCatching { LocalTime.parse(jump) }.getOrNull()
                        if (time != null) {
                            formError = null
                            viewModel.seek(day.atTime(time))
                        } else formError = "Enter a valid recording time"
                    }
                ) {
                    Text("Go")
                }
            }
        }
        formError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (catalog.timeline.events.isEmpty())
            Text(
                "Detailed activity indexing unavailable. Bars show known recording intervals.",
                style = MaterialTheme.typography.bodySmall,
            )
        else {
            Row {
                TextButton(
                    onClick = {
                        selected?.let { t ->
                            catalog.timeline.events
                                .lastOrNull { it.begin < t }
                                ?.let { viewModel.seek(it.begin) }
                        }
                    }
                ) {
                    Text("Previous activity")
                }
                TextButton(
                    onClick = {
                        selected?.let { t ->
                            catalog.timeline.events
                                .firstOrNull { it.begin > t }
                                ?.let { viewModel.seek(it.begin) }
                        }
                    }
                ) {
                    Text("Next activity")
                }
            }
        }
        Button(
            onClick = { exportDialog = true },
            enabled = selected != null && !catalog.exportRunning,
        ) {
            Text("Export…")
        }
        if (catalog.exportRunning) {
            Text("Export: ${catalog.exportBytes/1024} KiB received")
            OutlinedButton(onClick = viewModel::cancelExport) { Text("Cancel export") }
        }
        catalog.exportMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        TextButton(onClick = { showDiagnostics = !showDiagnostics }) {
            Text("Recording diagnostics")
        }
        if (showDiagnostics)
            Text(
                "Profile: ${viewModel.playback.profile} · ${viewModel.playback.transport}\n" +
                    "Requested: ${playback.requested} · actual: ${playback.actual}\n" +
                    "Source: ${playback.requested?.let { catalog.timeline.at(it) }?.let { "${it.identity.begin} – ${it.identity.end} · ${it.bytes ?: "unknown"} bytes" }}\n" +
                    "${playback.codec} ${playback.width}×${playback.height} · $audio\n" +
                    "${playback.bytes} bytes · ${playback.bufferedDurationMs}ms buffered · Media3 ${playback.allocatorBytes} bytes\n" +
                    "Pictures received ${playback.receivedPictures} · rendered ${playback.renderedFrames} · decoder errors ${playback.decoderErrors}\n" +
                    "First frame / seek: ${playback.firstFrameMs}ms · seeks ${playback.seekCount} · cancellations ${playback.cancellationCount} · reconnects ${playback.reconnectCount}",
                style = MaterialTheme.typography.labelSmall,
            )
    }
    if (fullscreen)
        Dialog(
            onDismissRequest = { fullscreen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                Surface(Modifier.fillMaxSize())
                Column(
                    Modifier.align(Alignment.BottomCenter)
                        .background(Color.Black.copy(alpha = .7f))
                        .padding(12.dp)
                ) {
                    Text(selected?.wireTime() ?: playback.phase.name, color = Color.White)
                    Row {
                        TextButton(onClick = { viewModel.playback.jump(-10) }) { Text("−10s") }
                        Button(onClick = { togglePlayback() }) {
                            Text(
                                if (
                                    playback.phase in
                                        setOf(PlaybackPhase.Playing, PlaybackPhase.Buffering)
                                )
                                    "Pause"
                                else "Play"
                            )
                        }
                        TextButton(onClick = { viewModel.playback.jump(10) }) { Text("+10s") }
                        TextButton(onClick = { viewModel.playback.retry() }) { Text("Retry") }
                    }
                }
                Button(
                    onClick = { fullscreen = false },
                    modifier = Modifier.align(Alignment.TopEnd).padding(12.dp),
                ) {
                    Text("Close fullscreen")
                }
            }
        }
    if (exportDialog && selected != null)
        RecordingExportDialog(
            selected!!,
            catalog.timeline,
            onDismiss = { exportDialog = false },
            onExport = { a, b ->
                exportDialog = false
                viewModel.export(a, b)
            },
        )
}

@Composable
fun RecordingTimelineView(
    day: LocalDate,
    timeline: RecordingTimeline,
    position: LocalDateTime?,
    onSeek: (LocalDateTime) -> Unit,
) {
    var span by remember(day) { mutableFloatStateOf(86400f) }
    var center by remember(day) { mutableFloatStateOf(43200f) }
    var scrub by remember(day) { mutableStateOf<LocalDateTime?>(null) }
    val midnight = day.atStartOfDay()
    fun seconds(time: LocalDateTime) = Duration.between(midnight, time).toMillis() / 1000f
    fun time(value: Float) = midnight.plusSeconds(value.coerceIn(0f, 86399f).roundToLong())
    val shown = scrub ?: position
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Recorded availability", modifier = Modifier.weight(1f))
            TextButton(
                onClick = {
                    span = 86400f
                    center = 43200f
                }
            ) {
                Text("24h")
            }
            TextButton(
                onClick = {
                    center = shown?.let(::seconds) ?: center
                    span = (span / 4).coerceAtLeast(30f)
                }
            ) {
                Text("Zoom +")
            }
            TextButton(onClick = { span = (span * 4).coerceAtMost(86400f) }) { Text("Zoom −") }
        }
        Text(
            "${time(center-span/2).toLocalTime()} — ${time(center+span/2).toLocalTime()} · tap or drag to seek",
            style = MaterialTheme.typography.bodySmall,
        )
        Canvas(
            Modifier.fillMaxWidth()
                .height(64.dp)
                .background(Color(0xFF222222))
                .semantics { contentDescription = "Recording timeline" }
                .pointerInput(day) {
                    // A single recognizer owns taps, one-finger scrubbing and pinch
                    // zoom so competing detectors cannot consume each other's drags.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var dragging = false
                        var pinched = false
                        var vertical = false
                        var pressed = true
                        while (pressed) {
                            val event = awaitPointerEvent()
                            val count = event.changes.count { it.pressed }
                            if (count >= 2) {
                                pinched = true
                                val centroid = event.calculateCentroid()
                                val zoom = event.calculateZoom()
                                val pan = event.calculatePan()
                                val anchor = center - span / 2 + centroid.x / size.width * span
                                val next = (span / zoom).coerceIn(30f, 86400f)
                                center =
                                    (anchor + (0.5f - centroid.x / size.width) * next -
                                            pan.x / size.width * next)
                                        .coerceIn(next / 2, 86400f - next / 2)
                                span = next
                                event.changes.forEach { it.consume() }
                            } else if (!pinched) {
                                val change = event.changes.firstOrNull { it.id == down.id }
                                if (change != null) {
                                    val distance = change.position - down.position
                                    if (
                                        !dragging &&
                                            kotlin.math.abs(distance.y) >
                                                viewConfiguration.touchSlop &&
                                            kotlin.math.abs(distance.y) >
                                                kotlin.math.abs(distance.x)
                                    )
                                        vertical = true
                                    if (
                                        !vertical &&
                                            kotlin.math.abs(distance.x) >
                                                viewConfiguration.touchSlop
                                    )
                                        dragging = true
                                    if (dragging) {
                                        if (span >= 86400f)
                                            scrub = time(change.position.x / size.width * span)
                                        else {
                                            val delta =
                                                change.position.x - change.previousPosition.x
                                            center =
                                                (center - delta / size.width * span).coerceIn(
                                                    span / 2,
                                                    86400f - span / 2,
                                                )
                                            scrub = time(center)
                                        }
                                        change.consume()
                                    }
                                    if (count == 0 && !vertical) {
                                        val target =
                                            if (dragging) scrub
                                            else
                                                time(
                                                    center - span / 2 +
                                                        down.position.x / size.width * span
                                                )
                                        scrub = null
                                        target?.let(onSeek)
                                    }
                                }
                            }
                            pressed = event.changes.any { it.pressed }
                        }
                        scrub = null
                    }
                }
        ) {
            fun x(t: LocalDateTime) = (seconds(t) - center + span / 2) / span * size.width
            for (segment in timeline.segments) {
                val left = x(segment.identity.begin).coerceIn(0f, size.width)
                val right = x(segment.identity.end).coerceIn(0f, size.width)
                if (right > left)
                    drawRect(
                        Color(0xFF38BDF8),
                        Offset(left, 16f),
                        Size(right - left, size.height - 32f),
                    )
            }
            for (event in timeline.events) {
                val left = x(event.begin).coerceIn(0f, size.width)
                val right = x(event.end).coerceIn(0f, size.width)
                if (right > left)
                    drawRect(
                        Color(0xFF22C55E),
                        Offset(left, 16f),
                        Size(right - left, size.height - 32f),
                    )
            }
            shown?.let {
                drawLine(
                    if (scrub != null) Color.Yellow else Color.White,
                    Offset(x(it), 0f),
                    Offset(x(it), size.height),
                    3f,
                )
            }
        }
        scrub?.let { Text("Selected ${it.wireTime()}", style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun RecordingExportDialog(
    selected: LocalDateTime,
    timeline: RecordingTimeline,
    onDismiss: () -> Unit,
    onExport: (LocalDateTime, LocalDateTime) -> Unit,
) {
    var beginText by remember { mutableStateOf(selected.wireTime()) }
    var endText by remember { mutableStateOf(selected.plusSeconds(30).wireTime()) }
    val begin = cameraTime(beginText)
    val end = cameraTime(endText)
    val seconds = if (begin != null && end != null) Duration.between(begin, end).seconds else -1L
    val estimate =
        if (begin != null && end != null && begin < end)
            timeline.exportWindows(begin, end).let { windows ->
                if (windows.isNotEmpty() && windows.all { it.segment.bytes != null })
                    windows
                        .sumOf { window ->
                            window.segment.bytes!!.toDouble() *
                                Duration.between(window.begin, window.end).seconds /
                                Duration.between(
                                        window.segment.identity.begin,
                                        window.segment.identity.end,
                                    )
                                    .seconds
                        }
                        .toLong()
                else null
            }
        else null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Export recording interval") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Camera-local time; keyframe alignment may add or omit up to 5 seconds. Recording boundaries produce separate MP4 files."
                )
                OutlinedTextField(
                    value = beginText,
                    onValueChange = { beginText = it },
                    label = { Text("Begin YYYY-MM-DD HH:mm:ss") },
                )
                OutlinedTextField(
                    value = endText,
                    onValueChange = { endText = it },
                    label = { Text("End YYYY-MM-DD HH:mm:ss") },
                )
                Text("Duration: ${if(seconds>0) "${seconds}s" else "invalid"}")
                estimate?.let {
                    Text(
                        "Estimated transfer: ${it/1024/1024} MiB (variable bitrate; not a known size)"
                    )
                }
                TextButton(
                    onClick = {
                        timeline.at(selected)?.let {
                            beginText = it.identity.begin.wireTime()
                            endText = it.identity.end.wireTime()
                        }
                    }
                ) {
                    Text("Entire physical segment")
                }
                timeline.events
                    .firstOrNull { selected >= it.begin && selected < it.end }
                    ?.let { event ->
                        TextButton(
                            onClick = {
                                beginText = event.begin.wireTime()
                                endText = event.end.wireTime()
                            }
                        ) {
                            Text("Selected activity event")
                        }
                    }
            }
        },
        confirmButton = {
            Button(onClick = { onExport(begin!!, end!!) }, enabled = seconds > 0) { Text("Export") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
