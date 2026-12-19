package dev.sstreamer.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Finishing = recording stopped, still waiting for the server's last results. */
enum class Status { Idle, Connecting, Live, Finishing, Error }

/** Where a chunk's audio lives on the server: session id and time range in seconds. */
data class ChunkRef(val session: String?, val start: Double, val end: Double) {
    val seconds: Double get() = end - start
}

/** One utterance (a speech segment). Each selected model fills in its own text. */
data class TranscriptItem(
    val id: Long,
    val timeMillis: Long,
    /** Models that were asked to transcribe this utterance, in display order. */
    val models: List<String>,
    /** Finished texts by model name (blank = the model heard no speech). */
    val texts: Map<String, String> = emptyMap(),
    /** The audio chunk (length and server location), when known. */
    val chunk: ChunkRef? = null,
    /** Seconds each model spent decoding this utterance. */
    val took: Map<String, Double> = emptyMap(),
    /** Models that have not answered yet. */
    val pending: Set<String> = emptySet(),
    /** Models whose result never arrived because the connection ended first (it is saved on the server). */
    val lost: Set<String> = emptySet(),
    val lang: String = "",
)

data class StreamUiState(
    val status: Status = Status.Idle,
    val error: String? = null,
    val items: List<TranscriptItem> = emptyList(),
    val partial: String = "",
    val level: Float = 0f,
    val liveSince: Long = 0L,
    /** Server id of the current (or last) session, once the server has told us. */
    val lastSession: String? = null,
)

/** Process-wide state shared between [StreamService] and the UI. */
object StreamRepository {
    private val _state = MutableStateFlow(StreamUiState())
    val state: StateFlow<StreamUiState> = _state.asStateFlow()

    private var nextId = 0L
    private val segIds = mutableMapOf<Int, Long>()  // server segment number -> item id (this session)
    private var sessionModels: List<String> = listOf("parakeet")

    fun beginSession(models: List<String>) {
        segIds.clear()
        sessionModels = models
        _state.update { it.copy(lastSession = null) }
    }

    fun setStatus(status: Status, error: String? = null) = _state.update {
        it.copy(
            status = status,
            error = error,
            liveSince = when (status) {
                Status.Live -> System.currentTimeMillis()
                Status.Finishing -> it.liveSince
                else -> 0L
            },
            level = if (status == Status.Live) it.level else 0f,
            partial = if (status == Status.Live) it.partial else "",
        )
    }

    fun setPartial(text: String) = _state.update { it.copy(partial = text) }

    /** A speech segment was closed on the server: show its card right away. */
    @Synchronized
    fun addSegment(seg: Int, models: List<String>, chunk: ChunkRef?) = _state.update {
        val id = nextId++
        segIds[seg] = id
        it.copy(
            items = it.items + TranscriptItem(id, System.currentTimeMillis(), models, chunk = chunk, pending = models.toSet()),
            partial = "",
            lastSession = chunk?.session ?: it.lastSession,
        )
    }

    /** A model finished a segment. Cards whose models all returned nothing are dropped. */
    @Synchronized
    fun addFinal(model: String, seg: Int, text: String, lang: String, took: Double, chunk: ChunkRef?) = _state.update { st ->
        var id = segIds[seg]
        var items = st.items
        if (id == null) {  // server did not announce the segment (older server): create the card now
            id = nextId++
            if (seg >= 0) segIds[seg] = id
            items = items + TranscriptItem(id, System.currentTimeMillis(), listOf(model), chunk = chunk, pending = setOf(model))
        }
        val updated = items.map { item ->
            if (item.id != id) item else item.copy(
                texts = item.texts + (model to text),
                took = if (took >= 0) item.took + (model to took) else item.took,
                pending = item.pending - model,
                lang = item.lang.ifBlank { lang },
                chunk = item.chunk ?: chunk,
            )
        }.filterNot { it.id == id && it.pending.isEmpty() && it.texts.values.all(String::isBlank) }
        st.copy(items = updated, partial = if (text.isNotBlank()) "" else st.partial,
            lastSession = chunk?.session ?: st.lastSession)
    }

    /** The connection is gone: results still outstanding will not arrive on this screen any more. */
    @Synchronized
    fun abandonPending() = _state.update { st ->
        if (st.items.none { it.pending.isNotEmpty() }) st
        else st.copy(items = st.items.map { if (it.pending.isEmpty()) it else it.copy(lost = it.lost + it.pending, pending = emptySet()) })
    }

    fun setLevel(level: Float) = _state.update { it.copy(level = level) }

    fun clear() = _state.update { it.copy(items = emptyList(), partial = "") }
}
