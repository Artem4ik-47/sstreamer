package dev.sstreamer.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.sstreamer.app.ChunkRef
import dev.sstreamer.app.MainViewModel
import dev.sstreamer.app.Phase
import dev.sstreamer.app.RecordingsViewModel
import dev.sstreamer.app.SessionDownloads
import dev.sstreamer.app.TranscriptItem
import dev.sstreamer.app.webrtc.SessionChunk
import dev.sstreamer.app.webrtc.SessionDetail
import dev.sstreamer.app.webrtc.SessionSummary
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private val LiveRed = Color(0xFFE5484D)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecordingsScreen(main: MainViewModel, vm: RecordingsViewModel) {
    val ctx = LocalContext.current
    val ui by vm.ui.collectAsStateWithLifecycle()
    val progress by SessionDownloads.progress.collectAsStateWithLifecycle()
    val playback by main.playback.collectAsStateWithLifecycle()
    val downloading by main.downloading.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var confirmDelete by remember { mutableStateOf<List<String>?>(null) }
    var selected by remember { mutableStateOf(setOf<String>()) }

    LaunchedEffect(Unit) { vm.refresh() }
    LaunchedEffect(Unit) { vm.messages.collect { snackbar.showSnackbar(it) } }
    LaunchedEffect(Unit) { SessionDownloads.messages.collect { snackbar.showSnackbar(it) } }
    LaunchedEffect(Unit) { main.messages.collect { snackbar.showSnackbar(it) } }
    // forget selected sessions that no longer exist (deleted, or the list was reloaded)
    LaunchedEffect(ui.sessions) { selected = selected.filter { id -> ui.sessions.any { it.id == id } }.toSet() }
    val selecting = ui.openId == null && selected.isNotEmpty()
    BackHandler(enabled = selecting) { selected = emptySet() }
    BackHandler(enabled = ui.openId != null) { main.stopPlayback(); vm.close() }

    val detail = ui.detail
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            if (selecting) {
                val chosen = ui.sessions.filter { it.id in selected }
                val downloadable = chosen.filter { it.audio }
                val deletable = chosen.filter { !it.live }
                TopAppBar(
                    title = { Text("${selected.size} selected") },
                    navigationIcon = {
                        IconButton(onClick = { selected = emptySet() }) { Icon(Icons.Rounded.Close, contentDescription = "Cancel selection") }
                    },
                    actions = {
                        IconButton(onClick = { selected = ui.sessions.map { it.id }.toSet() }) {
                            Icon(Icons.Rounded.SelectAll, contentDescription = "Select all")
                        }
                        IconButton(
                            enabled = downloadable.isNotEmpty(),
                            onClick = { vm.downloadMany(downloadable.map { it.id }); selected = emptySet() },
                        ) { Icon(Icons.Rounded.Download, contentDescription = "Download selected") }
                        IconButton(enabled = deletable.isNotEmpty(), onClick = { confirmDelete = deletable.map { it.id } }) {
                            Icon(Icons.Rounded.Delete, contentDescription = "Delete selected")
                        }
                    },
                )
            } else if (ui.openId == null) {
                CenterAlignedTopAppBar(
                    title = { Text("Recordings") },
                    actions = {
                        IconButton(onClick = vm::refresh) { Icon(Icons.Rounded.Refresh, contentDescription = "Refresh") }
                    },
                )
            } else {
                TopAppBar(
                    title = { Text(detail?.summary?.let { title(it) } ?: "Recording") },
                    navigationIcon = {
                        IconButton(onClick = { main.stopPlayback(); vm.close() }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                        }
                    },
                    actions = {
                        if (detail != null) {
                            IconButton(onClick = vm::reloadOpen) { Icon(Icons.Rounded.Refresh, contentDescription = "Refresh") }
                            IconButton(
                                enabled = detail.items.isNotEmpty(),
                                onClick = {
                                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("transcript", exportText(toItems(detail))))
                                    scope.launch { snackbar.showSnackbar("Copied") }
                                },
                            ) { Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy text") }
                            if (detail.summary.audio) {
                                DownloadButton(progress[detail.summary.id]) { vm.download(detail.summary.id) }
                            }
                            IconButton(enabled = !detail.summary.live, onClick = { confirmDelete = listOf(detail.summary.id) }) {
                                Icon(Icons.Rounded.Delete, contentDescription = "Delete")
                            }
                        }
                    },
                )
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            if (ui.openId == null) {
                SessionList(
                    ui = ui, progress = progress, selected = selected,
                    onToggle = { id -> selected = if (id in selected) selected - id else selected + id },
                    onRefresh = vm::refresh, onOpen = vm::open,
                    onDownload = vm::download, onDelete = { confirmDelete = listOf(it) },
                )
            } else {
                SessionDetailView(
                    ui.detailLoading, ui.detailError, detail, onRetry = vm::reloadOpen,
                    audioEnabled = ui.serverRecording && detail?.summary?.audio == true,
                    playingId = playback.itemId, phase = playback.phase, downloading = downloading,
                    onPlay = main::togglePlay, onDownload = main::download,
                )
            }
        }
    }

    confirmDelete?.let { sids ->
        val many = sids.size > 1
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(if (many) "Delete ${sids.size} recordings?" else "Delete this recording?") },
            text = {
                Text(
                    (if (many) "Their audio and transcripts are" else "The audio and the transcripts are") +
                        " removed from the server for good."
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmDelete = null; selected = emptySet(); main.stopPlayback(); vm.deleteMany(sids) }) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionList(
    ui: dev.sstreamer.app.RecordingsUi, progress: Map<String, Float>,
    selected: Set<String>, onToggle: (String) -> Unit,
    onRefresh: () -> Unit, onOpen: (String) -> Unit, onDownload: (String) -> Unit, onDelete: (String) -> Unit,
) {
    PullToRefreshBox(isRefreshing = ui.loading, onRefresh = onRefresh, modifier = Modifier.fillMaxSize()) {
        when {
            !ui.configured -> Message("Set the server address and token first (Live tab → ⚙).")
            ui.error != null -> Message(ui.error, retry = onRefresh)
            ui.sessions.isEmpty() && !ui.loading -> Message("No recordings on the server yet.")
            else -> LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(ui.sessions, key = { it.id }) { s ->
                    val selecting = selected.isNotEmpty()
                    SessionCard(
                        s, progress[s.id], selected = s.id in selected, selecting = selecting,
                        onOpen = { if (selecting) onToggle(s.id) else onOpen(s.id) },
                        onSelect = { onToggle(s.id) },
                        onDownload = { onDownload(s.id) }, onDelete = { onDelete(s.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun Message(text: String, retry: (() -> Unit)? = null) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (retry != null) {
            Spacer(Modifier.size(12.dp))
            OutlinedButton(onClick = retry) { Text("Retry") }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SessionCard(
    s: SessionSummary, progress: Float?, selected: Boolean, selecting: Boolean,
    onOpen: () -> Unit, onSelect: () -> Unit, onDownload: () -> Unit, onDelete: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .combinedClickable(onClick = onOpen, onLongClick = onSelect),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selected) {
                    Icon(Icons.Rounded.CheckCircle, contentDescription = "Selected", tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                }
                Text(title(s), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (s.live) {
                    Surface(shape = CircleShape, color = LiveRed) {
                        Text(
                            "LIVE", style = MaterialTheme.typography.labelSmall, color = Color.White,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                }
            }
            Text(
                listOfNotNull(
                    s.duration?.let { duration(it) },
                    s.size.takeIf { it > 0 }?.let { size(it) },
                    "${s.chunks} chunk${if (s.chunks == 1) "" else "s"}",
                    s.models.joinToString(" + ") { modelLabel(it) }.ifBlank { null },
                ).joinToString(" · "),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (s.preview.isNotBlank()) {
                Spacer(Modifier.size(6.dp))
                Text(s.preview, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (selecting) {
                // a progress ring can still be running from an earlier download
                if (progress != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { DownloadButton(progress) {} }
                else Spacer(Modifier.size(8.dp))
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (s.audio) DownloadButton(progress, onDownload)
                    IconButton(enabled = !s.live, onClick = onDelete) {
                        Icon(Icons.Rounded.Delete, contentDescription = "Delete", modifier = Modifier.alpha(if (s.live) 0.4f else 1f))
                    }
                }
            }
        }
    }
}

/** Download icon that turns into a progress ring while the file is being saved. */
@Composable
fun DownloadButton(progress: Float?, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = progress == null) {
        when {
            progress == null -> Icon(Icons.Rounded.Download, contentDescription = "Download whole audio")
            progress < 0f -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            else -> CircularProgressIndicator(progress = { progress }, modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
        }
    }
}

@Composable
private fun SessionDetailView(
    loading: Boolean, error: String?, detail: SessionDetail?, onRetry: () -> Unit,
    audioEnabled: Boolean, playingId: Long?, phase: Phase, downloading: Set<Long>,
    onPlay: (TranscriptItem) -> Unit, onDownload: (TranscriptItem) -> Unit,
) {
    when {
        error != null -> Message(error, retry = onRetry)
        detail == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (loading) CircularProgressIndicator()
        }
        detail.items.isEmpty() -> Message("No text was recognized in this recording.")
        else -> {
            val cards = remember(detail) { toItems(detail) }
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(cards, key = { it.id }) { item ->
                    TranscriptCard(
                        item, audioEnabled && item.chunk != null,
                        if (playingId == item.id) phase else Phase.Idle, item.id in downloading,
                        { onPlay(item) }, { onDownload(item) },
                    )
                }
            }
        }
    }
}

/** Maps the server's chunks to the cards of the Live screen (ids are offset so they never clash with live ones). */
private fun toItems(d: SessionDetail): List<TranscriptItem> = d.items.map { c: SessionChunk ->
    val models = listOf("parakeet", "whisper").filter { it in c.texts } + c.texts.keys.filter { it != "parakeet" && it != "whisper" }
    TranscriptItem(
        id = DETAIL_ID_BASE + c.seg,
        timeMillis = (d.summary.startedTs + (c.start ?: 0.0).toLong()) * 1000,
        models = models,
        texts = c.texts,
        chunk = if (c.start != null && c.end != null && c.end > c.start) ChunkRef(d.summary.id, c.start, c.end) else null,
        took = c.took,
        lang = c.lang,
    )
}

private const val DETAIL_ID_BASE = 1_000_000_000L

/** "Device name · date", or just the date for sessions without a name. */
private fun title(s: SessionSummary): String =
    if (s.name.isBlank()) dateTime(s.startedTs) else "${s.name} · ${dateTime(s.startedTs)}"

private fun dateTime(ts: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ts * 1000))

private fun duration(sec: Double): String {
    val t = sec.toLong()
    return if (t >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", t / 3600, t / 60 % 60, t % 60)
    else String.format(Locale.ROOT, "%d:%02d", t / 60, t % 60)
}

private fun size(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(Locale.ROOT, "%.1f GB", bytes / 1073741824.0)
    bytes >= 1L shl 20 -> String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0)
    else -> "${bytes / 1024 + 1} KB"
}
