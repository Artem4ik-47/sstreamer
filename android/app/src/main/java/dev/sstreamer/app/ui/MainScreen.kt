package dev.sstreamer.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LargeFloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sstreamer.app.MainViewModel
import dev.sstreamer.app.Phase
import dev.sstreamer.app.SessionDownloads
import dev.sstreamer.app.PlaybackState
import dev.sstreamer.app.Settings
import dev.sstreamer.app.Status
import dev.sstreamer.app.StreamUiState
import dev.sstreamer.app.TranscriptItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(vm: MainViewModel) {
    val ctx = LocalContext.current
    val state by vm.state.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val available by vm.availableModels.collectAsStateWithLifecycle()
    val recordingAvailable by vm.recordingAvailable.collectAsStateWithLifecycle()
    val playback by vm.playback.collectAsStateWithLifecycle()
    val sessionProgress by SessionDownloads.progress.collectAsStateWithLifecycle()
    val downloading by vm.downloading.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showSettings by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }

    // Open the settings sheet on first run (once DataStore has loaded).
    LaunchedEffect(settings) {
        val s = settings
        if (s != null && !s.isComplete) showSettings = true
    }
    LaunchedEffect(settings?.url) { settings?.url?.let { vm.refreshModels(it) } }
    LaunchedEffect(Unit) { vm.messages.collect { snackbar.showSnackbar(it) } }
    LaunchedEffect(Unit) { SessionDownloads.messages.collect { snackbar.showSnackbar(it) } }
    LaunchedEffect(state.error) {
        state.error?.let { snackbar.showSnackbar(it) }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) {
            vm.start()
        } else {
            scope.launch { snackbar.showSnackbar("Microphone permission is required") }
        }
    }

    fun onMicClick() {
        if (state.status != Status.Idle && state.status != Status.Error) {
            vm.stop()
            return
        }
        if (settings?.isComplete != true) {
            showSettings = true
            return
        }
        val needed = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) vm.start() else permissionLauncher.launch(needed.toTypedArray())
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),  // the bottom bar of AppScreen takes care of the insets
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text("sstreamer") },
                actions = {
                    state.lastSession?.takeIf { recordingAvailable != false }?.let { sid ->
                        DownloadButton(sessionProgress[sid]) { vm.downloadSession(sid) }
                    }
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Settings")
                    }
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Rounded.MoreVert, contentDescription = "More")
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("Copy all") },
                                leadingIcon = { Icon(Icons.Rounded.ContentCopy, null) },
                                enabled = state.items.any { it.texts.values.any(String::isNotBlank) },
                                onClick = {
                                    menuOpen = false
                                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("transcript", exportText(state.items)))
                                    scope.launch { snackbar.showSnackbar("Copied") }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Clear") },
                                leadingIcon = { Icon(Icons.Rounded.DeleteSweep, null) },
                                enabled = state.items.isNotEmpty(),
                                onClick = { menuOpen = false; vm.clear() },
                            )
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = { MicButton(state, onClick = ::onMicClick) },
        floatingActionButtonPosition = androidx.compose.material3.FabPosition.Center,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            StatusRow(state)
            TranscriptList(
                state, Modifier.weight(1f),
                audioEnabled = recordingAvailable != false,
                playback = playback, downloading = downloading,
                onPlay = vm::togglePlay, onDownload = vm::download,
            )
        }
    }

    if (showSettings) {
        SettingsSheet(
            initial = settings ?: Settings(),
            available = available,
            onDismiss = { showSettings = false },
            onSave = { vm.save(it); showSettings = false },
            onTest = { url ->
                scope.launch {
                    val r = vm.testConnection(url)
                    snackbar.showSnackbar(
                        r.fold({ "Connected: $it" }, { "Failed: ${it.message ?: it.javaClass.simpleName}" })
                    )
                }
            },
        )
    }
}

@Composable
private fun StatusRow(state: StreamUiState) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.status) {
        while (state.status == Status.Live) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    val pulse = rememberInfiniteTransition(label = "pulse")
    val dotAlpha by pulse.animateFloat(
        initialValue = 1f, targetValue = 0.25f,
        animationSpec = infiniteRepeatable(tween(800), RepeatMode.Reverse), label = "dot",
    )
    val (label, dot) = when (state.status) {
        Status.Idle -> "Ready" to MaterialTheme.colorScheme.outline
        Status.Connecting -> "Connecting…" to MaterialTheme.colorScheme.tertiary
        Status.Live -> {
            val sec = ((now - state.liveSince) / 1000).coerceAtLeast(0)
            "Live · %02d:%02d".format(sec / 60, sec % 60) to Color(0xFFE5484D)
        }
        Status.Finishing -> "Finishing… tap ■ to stop now" to MaterialTheme.colorScheme.tertiary
        Status.Error -> "Disconnected" to MaterialTheme.colorScheme.error
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.Center) {
        SuggestionChip(
            onClick = {},
            label = { Text(label) },
            icon = {
                Box(
                    Modifier
                        .size(10.dp)
                        .alpha(if (state.status == Status.Live || state.status == Status.Connecting || state.status == Status.Finishing) dotAlpha else 1f)
                        .background(dot, CircleShape)
                )
            },
        )
    }
}

@Composable
private fun TranscriptList(
    state: StreamUiState, modifier: Modifier,
    audioEnabled: Boolean, playback: PlaybackState, downloading: Set<Long>,
    onPlay: (TranscriptItem) -> Unit, onDownload: (TranscriptItem) -> Unit,
) {
    val listState = rememberLazyListState()
    val count = state.items.size + if (state.partial.isNotEmpty()) 1 else 0
    LaunchedEffect(count, state.partial) {
        if (count > 0) listState.animateScrollToItem(count - 1)
    }
    if (count == 0) {
        EmptyState(state.status, modifier)
        return
    }
    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 140.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(state.items, key = { it.id }) {
            TranscriptCard(
                it, audioEnabled && it.chunk?.session != null,
                playback.takeIf { p -> p.itemId == it.id }?.phase ?: Phase.Idle, it.id in downloading,
                { onPlay(it) }, { onDownload(it) },
            )
        }
        if (state.partial.isNotEmpty()) {
            item(key = "partial") {
                Text(
                    state.partial,
                    style = MaterialTheme.typography.bodyLarge,
                    fontStyle = FontStyle.Italic,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}

internal fun modelLabel(model: String) = when (model) {
    "parakeet" -> "Parakeet"
    "whisper" -> "Whisper"
    else -> model.replaceFirstChar { it.uppercase() }
}

private fun tookLabel(seconds: Double?) = seconds?.let { "%.1f s".format(it) }

internal fun exportText(items: List<TranscriptItem>): String = items.joinToString("\n\n") { item ->
    val rows = item.models.mapNotNull { m -> item.texts[m]?.takeIf(String::isNotBlank)?.let { m to it } }
    if (item.models.size > 1) rows.joinToString("\n") { (m, t) -> "[${modelLabel(m)}] $t" }
    else rows.joinToString("\n") { it.second }
}.trim()

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun TranscriptCard(
    item: TranscriptItem, showAudio: Boolean, phase: Phase, downloading: Boolean,
    onPlay: () -> Unit, onDownload: () -> Unit,
) {
    val multi = item.models.size > 1
    ElevatedCard(
        colors = CardDefaults.elevatedCardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item.models.forEach { m ->
                val text = item.texts[m]
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (multi) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                modelLabel(m),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            tookLabel(item.took[m])?.let {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "took $it",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    when {
                        m in item.pending -> {
                            Text(
                                "Transcribing…",
                                style = MaterialTheme.typography.bodyMedium,
                                fontStyle = FontStyle.Italic,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 2.dp))
                        }
                        m in item.lost -> Text(
                            "Stopped before this finished - it is saved on the server (Recordings tab)",
                            style = MaterialTheme.typography.bodyMedium,
                            fontStyle = FontStyle.Italic,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        text.isNullOrBlank() -> Text(
                            "No speech recognised",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> Text(text, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                FlowRow(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.Center,
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        DateFormat.getTimeInstance(DateFormat.MEDIUM).format(Date(item.timeMillis)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    tookLabel(item.chunk?.seconds)?.let {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "· $it chunk",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!multi) {
                        tookLabel(item.took[item.models.first()])?.let {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "· took $it",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (item.lang.isNotBlank()) {
                        Spacer(Modifier.width(8.dp))
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.secondaryContainer,
                        ) {
                            Text(
                                item.lang.uppercase(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }

                if (showAudio) {
                    ChunkButton(onPlay, loading = phase == Phase.Loading) {
                        Icon(
                            if (phase == Phase.Playing) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                            contentDescription = if (phase == Phase.Playing) "Stop" else "Play",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    ChunkButton(onDownload, loading = downloading) {
                        Icon(Icons.Rounded.Download, contentDescription = "Download", modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyState(status: Status, modifier: Modifier) {
    Column(
        modifier.fillMaxWidth().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(96.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    Icons.Rounded.Mic, null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(44.dp),
                )
            }
        }
        Spacer(Modifier.size(20.dp))
        Text(
            if (status == Status.Live) "Listening…" else "Tap the mic to start",
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(Modifier.size(6.dp))
        Text(
            "Your speech is streamed to the server and transcribed there.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun MicButton(state: StreamUiState, onClick: () -> Unit) {
    val active = state.status == Status.Live || state.status == Status.Connecting || state.status == Status.Finishing
    val container by animateColorAsState(
        if (active) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
        label = "fab",
    )
    val ring by animateFloatAsState(
        if (state.status == Status.Live) 1f + state.level * 0.45f else 1f,
        animationSpec = tween(120), label = "ring",
    )
    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(bottom = 8.dp)) {
        if (active) {
            Box(
                Modifier
                    .size(96.dp)
                    .scale(ring)
                    .alpha(0.35f)
                    .background(MaterialTheme.colorScheme.error, CircleShape)
            )
        }
        LargeFloatingActionButton(
            onClick = onClick,
            containerColor = container,
            contentColor = if (active) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer,
        ) {
            Icon(
                if (active) Icons.Rounded.Stop else Icons.Rounded.Mic,
                contentDescription = if (active) "Stop" else "Start",
                modifier = Modifier.size(36.dp),
            )
        }
    }
}

@Composable
private fun ChunkButton(onClick: () -> Unit, loading: Boolean, icon: @Composable () -> Unit) {
    FilledTonalIconButton(
        onClick = onClick,
        modifier = Modifier.size(36.dp),
        colors = IconButtonDefaults.filledTonalIconButtonColors(),
    ) {
        if (loading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else icon()
    }
}
