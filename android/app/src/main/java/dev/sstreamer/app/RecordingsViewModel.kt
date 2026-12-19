package dev.sstreamer.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.sstreamer.app.webrtc.ServerApi
import dev.sstreamer.app.webrtc.SessionDetail
import dev.sstreamer.app.webrtc.SessionSummary
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

data class RecordingsUi(
    val loading: Boolean = false,
    val error: String? = null,
    /** False when no server URL/token is set yet. */
    val configured: Boolean = true,
    val serverRecording: Boolean = true,
    val sessions: List<SessionSummary> = emptyList(),
    /** The session that is open in the detail view, if any. */
    val openId: String? = null,
    val detail: SessionDetail? = null,
    val detailLoading: Boolean = false,
    val detailError: String? = null,
)

/** The Recordings tab: what is stored on the configured server. */
class RecordingsViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = Prefs(app)

    private val _ui = MutableStateFlow(RecordingsUi())
    val ui: StateFlow<RecordingsUi> = _ui

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val messages: SharedFlow<String> = _messages

    fun refresh() {
        viewModelScope.launch {
            _ui.update { it.copy(loading = true, error = null) }
            val s = prefs.flow.first()
            if (!s.isComplete) {
                _ui.update { it.copy(loading = false, configured = false, sessions = emptyList()) }
                return@launch
            }
            runCatching { ServerApi.sessions(s.url, s.token) }
                .onSuccess { l -> _ui.update { it.copy(loading = false, configured = true, sessions = l.sessions, serverRecording = l.recording) } }
                .onFailure { e -> _ui.update { it.copy(loading = false, configured = true, error = e.message ?: e.javaClass.simpleName) } }
        }
    }

    fun open(sid: String) {
        _ui.update { it.copy(openId = sid, detail = null, detailLoading = true, detailError = null) }
        loadDetail(sid)
    }

    fun reloadOpen() = _ui.value.openId?.let {
        _ui.update { u -> u.copy(detailLoading = true, detailError = null) }
        loadDetail(it)
    }

    private fun loadDetail(sid: String) {
        viewModelScope.launch {
            val s = prefs.flow.first()
            runCatching { ServerApi.session(s.url, s.token, sid) }
                .onSuccess { d -> _ui.update { if (it.openId == sid) it.copy(detail = d, detailLoading = false) else it } }
                .onFailure { e -> _ui.update { if (it.openId == sid) it.copy(detailLoading = false, detailError = e.message ?: e.javaClass.simpleName) else it } }
        }
    }

    fun close() {
        _ui.update { it.copy(openId = null, detail = null, detailLoading = false, detailError = null) }
        refresh()
    }

    fun delete(sid: String) {
        viewModelScope.launch {
            val s = prefs.flow.first()
            runCatching { ServerApi.delete(s.url, s.token, sid) }
                .onSuccess {
                    // forget the chunk audio cached on this phone
                    File(getApplication<Application>().cacheDir, "chunks").listFiles { f -> f.name.startsWith("${sid}_") }
                        ?.forEach { it.delete() }
                    _messages.tryEmit("Deleted")
                    if (_ui.value.openId == sid) close() else refresh()
                }
                .onFailure { _messages.tryEmit(it.message ?: "Could not delete") }
        }
    }

    fun downloadMany(sids: List<String>) {
        viewModelScope.launch {
            SessionDownloads.startAll(getApplication(), prefs.flow.first(), sids)
        }
    }

    fun deleteMany(sids: List<String>) {
        if (sids.size == 1) return delete(sids.first())
        viewModelScope.launch {
            val s = prefs.flow.first()
            var ok = 0
            var firstError: String? = null
            for (sid in sids) {
                runCatching { ServerApi.delete(s.url, s.token, sid) }
                    .onSuccess {
                        ok++
                        File(getApplication<Application>().cacheDir, "chunks").listFiles { f -> f.name.startsWith("${sid}_") }
                            ?.forEach { it.delete() }
                    }
                    .onFailure { if (firstError == null) firstError = it.message ?: "Could not delete" }
            }
            _messages.tryEmit(if (ok == sids.size) "Deleted $ok recordings" else "Deleted $ok of ${sids.size}: $firstError")
            refresh()
        }
    }

    fun download(sid: String) {
        viewModelScope.launch {
            SessionDownloads.start(getApplication(), prefs.flow.first(), sid)
        }
    }
}
