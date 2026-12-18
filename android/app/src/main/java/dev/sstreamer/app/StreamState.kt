package dev.sstreamer.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class Status { Idle, Connecting, Live, Error }

data class TranscriptItem(
    val id: Long,
    val text: String,
    val lang: String,
    val timeMillis: Long,
)

data class StreamUiState(
    val status: Status = Status.Idle,
    val error: String? = null,
    val items: List<TranscriptItem> = emptyList(),
    val partial: String = "",
    val level: Float = 0f,
    val liveSince: Long = 0L,
)

/** Process-wide state shared between [StreamService] and the UI. */
object StreamRepository {
    private val _state = MutableStateFlow(StreamUiState())
    val state: StateFlow<StreamUiState> = _state.asStateFlow()

    private var nextId = 0L

    fun setStatus(status: Status, error: String? = null) = _state.update {
        it.copy(
            status = status,
            error = error,
            liveSince = if (status == Status.Live) System.currentTimeMillis() else 0L,
            level = if (status == Status.Live) it.level else 0f,
            partial = if (status == Status.Live) it.partial else "",
        )
    }

    fun setPartial(text: String) = _state.update { it.copy(partial = text) }

    fun addFinal(text: String, lang: String) = _state.update {
        it.copy(
            items = it.items + TranscriptItem(nextId++, text, lang, System.currentTimeMillis()),
            partial = "",
        )
    }

    fun setLevel(level: Float) = _state.update { it.copy(level = level) }

    fun clear() = _state.update { it.copy(items = emptyList(), partial = "") }
}
