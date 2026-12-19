package dev.sstreamer.app

import android.content.Context
import dev.sstreamer.app.webrtc.ServerApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Downloads of whole sessions. Process-wide, so a download keeps going when the screen is rotated
 * or the tab is switched, and the Live icon and the Recordings list show the same progress.
 */
object SessionDownloads {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _progress = MutableStateFlow<Map<String, Float>>(emptyMap())
    /** session id -> 0..1 while downloading (negative = size unknown). */
    val progress: StateFlow<Map<String, Float>> = _progress

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    /** "Saved to …" / error texts for the snackbar. */
    val messages: SharedFlow<String> = _messages

    /** Several sessions, one after another; every id shows as queued (ring at 0) until its turn. One summary message. */
    fun startAll(context: Context, settings: Settings, sids: List<String>) {
        val todo = sids.filter { it !in _progress.value }
        if (todo.isEmpty()) return
        _progress.update { m -> m + todo.associateWith { 0f } }
        val app = context.applicationContext
        scope.launch {
            var ok = 0
            var firstError: String? = null
            for (sid in todo) {
                try {
                    ServerApi.downloadSession(app, settings.url, settings.token, sid) { p ->
                        _progress.update { if (sid in it) it + (sid to p) else it }
                    }
                    ok++
                } catch (e: Exception) {
                    if (firstError == null) firstError = e.message ?: "Download failed"
                } finally {
                    _progress.update { it - sid }
                }
            }
            val failed = todo.size - ok
            _messages.tryEmit(
                if (failed == 0) "Saved $ok recording${if (ok == 1) "" else "s"} to Downloads/sstreamer"
                else "Saved $ok of ${todo.size}; $failed failed: $firstError"
            )
        }
    }

    fun start(context: Context, settings: Settings, sid: String) {
        if (sid in _progress.value) return  // already running
        _progress.update { it + (sid to 0f) }
        val app = context.applicationContext
        scope.launch {
            try {
                val saved = ServerApi.downloadSession(app, settings.url, settings.token, sid) { p ->
                    _progress.update { if (sid in it) it + (sid to p) else it }
                }
                _messages.tryEmit(saved)
            } catch (e: Exception) {
                _messages.tryEmit(e.message ?: "Download failed")
            } finally {
                _progress.update { it - sid }
            }
        }
    }
}
