package dev.sstreamer.app

import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

enum class Phase { Idle, Loading, Playing }

/** Which chunk (item id) is loading or playing right now. */
data class PlaybackState(val itemId: Long? = null, val phase: Phase = Phase.Idle)

/** Plays one downloaded chunk at a time. */
class ChunkPlayer {
    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state.asStateFlow()
    private var player: MediaPlayer? = null

    fun setLoading(itemId: Long) {
        stop()
        _state.value = PlaybackState(itemId, Phase.Loading)
    }

    /** Starts playback if [itemId] is still the chunk the user asked for. Returns false on failure. */
    fun play(itemId: Long, file: File): Boolean {
        if (_state.value != PlaybackState(itemId, Phase.Loading)) return true  // user switched or stopped
        return runCatching {
            val mp = MediaPlayer()
            player = mp
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(file.path)
            mp.setOnCompletionListener { stop() }
            mp.setOnErrorListener { _, _, _ -> stop(); true }
            mp.prepare()
            mp.start()
            _state.value = PlaybackState(itemId, Phase.Playing)
        }.onFailure { stop() }.isSuccess
    }

    fun stop() {
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
        _state.value = PlaybackState()
    }
}
