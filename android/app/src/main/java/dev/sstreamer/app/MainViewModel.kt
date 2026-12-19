package dev.sstreamer.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.sstreamer.app.webrtc.ChunkAudio
import dev.sstreamer.app.webrtc.WebRtcClient
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Locale

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = Prefs(app)

    val state: StateFlow<StreamUiState> = StreamRepository.state

    /** null until DataStore has produced its first value. */
    val settings: StateFlow<Settings?> =
        prefs.flow.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun save(s: Settings) {
        viewModelScope.launch { prefs.save(s) }
    }

    // ---- chunk audio: play / download --------------------------------------------------
    private val player = ChunkPlayer()
    val playback: StateFlow<PlaybackState> = player.state
    private val _downloading = MutableStateFlow<Set<Long>>(emptySet())
    val downloading: StateFlow<Set<Long>> = _downloading

    /** One-off messages for the UI (shown in the snackbar). */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val messages: SharedFlow<String> = _messages

    private suspend fun fetch(item: TranscriptItem) = settings.value.let { s ->
        val c = item.chunk
        if (s == null || c?.session == null) error("This chunk has no audio on the server")
        ChunkAudio.fetch(getApplication(), s.url, s.token, c.session, c.start, c.end)
    }

    fun togglePlay(item: TranscriptItem) {
        val st = player.state.value
        if (st.itemId == item.id && st.phase != Phase.Idle) { player.stop(); return }
        player.setLoading(item.id)
        viewModelScope.launch {
            try {
                val file = fetch(item)
                if (!player.play(item.id, file)) _messages.tryEmit("Could not play this audio")
            } catch (e: Exception) {
                if (player.state.value.itemId == item.id) player.stop()
                _messages.tryEmit(e.message ?: "Could not load the audio")
            }
        }
    }

    fun download(item: TranscriptItem) {
        if (item.id in _downloading.value) return
        _downloading.value += item.id
        viewModelScope.launch {
            try {
                val file = fetch(item)
                val c = item.chunk!!
                val sec = c.start.toInt()
                val name = String.format(Locale.ROOT, "sstreamer_%s_%02d-%04.1f.wav", c.session, sec / 60, c.start - (sec / 60) * 60)
                _messages.tryEmit(ChunkSaver.save(getApplication(), file, name))
            } catch (e: Exception) {
                _messages.tryEmit(e.message ?: "Download failed")
            } finally {
                _downloading.value -= item.id
            }
        }
    }

    override fun onCleared() {
        player.stop()
    }

    fun start() = StreamService.start(getApplication())
    fun stop() = StreamService.stop(getApplication())
    fun clear() = StreamRepository.clear()

    /** Models the server reports as loaded; null = unknown (not checked yet or unreachable). */
    private val _available = MutableStateFlow<Set<String>?>(null)
    val availableModels: StateFlow<Set<String>?> = _available

    /** False only when the server says it does not record audio (then Play/Download are hidden). */
    private val _recording = MutableStateFlow<Boolean?>(null)
    val recordingAvailable: StateFlow<Boolean?> = _recording

    /** True while the server is still loading/warming its models. */
    private val _warming = MutableStateFlow(false)
    val warmingUp: StateFlow<Boolean> = _warming

    /** Polls /health: every 1.5 s while the server is warming up, every 8 s otherwise. */
    suspend fun refreshModels(url: String) {
        if (url.isBlank()) return
        while (true) {  // runs until the caller's coroutine is cancelled (screen closed / url or status changed)
            val h = runCatching { WebRtcClient.health(url) }.getOrNull()
            _available.value = h?.models
            _recording.value = h?.recording
            _warming.value = h?.warming == true
            kotlinx.coroutines.delay(if (h?.warming == true) 1500 else 8000)
        }
    }

    /** Returns a short human readable result. */
    suspend fun testConnection(url: String): Result<String> =
        runCatching { WebRtcClient.health(url) }.onSuccess { _available.value = it.models; _recording.value = it.recording; _warming.value = it.warming }.map { it.summary }
}
