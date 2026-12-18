package dev.sstreamer.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.sstreamer.app.webrtc.WebRtcClient
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = Prefs(app)

    val state: StateFlow<StreamUiState> = StreamRepository.state

    /** null until DataStore has produced its first value. */
    val settings: StateFlow<Settings?> =
        prefs.flow.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun save(s: Settings) {
        viewModelScope.launch { prefs.save(s) }
    }

    fun start() = StreamService.start(getApplication())
    fun stop() = StreamService.stop(getApplication())
    fun clear() = StreamRepository.clear()

    /** Returns a short human readable result. */
    suspend fun testConnection(url: String): Result<String> =
        runCatching { WebRtcClient.health(url) }
}
