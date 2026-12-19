package dev.sstreamer.app.webrtc

import android.content.Context
import dev.sstreamer.app.ChunkSaver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class SessionSummary(
    val id: String,
    /** Device name the phone announced (blank for older sessions). */
    val name: String,
    /** Unix time (seconds) when the session started. */
    val startedTs: Long,
    val duration: Double?,
    val size: Long,
    val audio: Boolean,
    val models: List<String>,
    val chunks: Int,
    val preview: String,
    val live: Boolean,
)

data class SessionChunk(
    val seg: Int,
    val start: Double?,
    val end: Double?,
    val lang: String,
    val texts: Map<String, String>,
    val took: Map<String, Double>,
)

data class SessionDetail(val summary: SessionSummary, val items: List<SessionChunk>)

data class SessionList(val recording: Boolean, val sessions: List<SessionSummary>)

/** The server's recordings API (list, open, delete, download whole audio). Errors are thrown as readable messages. */
object ServerApi {
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun request(baseUrl: String, token: String, path: String) =
        Request.Builder().url(baseUrl.trimEnd('/') + path).header("Authorization", "Bearer $token")

    private fun Response.check(): Response {
        if (isSuccessful) return this
        val text = runCatching { JSONObject(body.string()).optString("error") }.getOrNull().orEmpty()
        close()
        error(
            when {
                code == 401 -> "Wrong token"
                code == 404 && text.isBlank() -> "Not found on the server (is it up to date?)"
                text.isNotBlank() -> text.replaceFirstChar { it.uppercase() }
                else -> "Server error $code"
            }
        )
    }

    private fun summaryOf(j: JSONObject) = SessionSummary(
        id = j.getString("id"),
        name = j.optString("name"),
        startedTs = j.optLong("started_ts"),
        duration = if (j.isNull("duration")) null else j.optDouble("duration"),
        size = j.optLong("size"),
        audio = j.optBoolean("audio", false),
        models = j.optJSONArray("models").strings(),
        chunks = j.optInt("chunks"),
        preview = j.optString("preview"),
        live = j.optBoolean("live", false),
    )

    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }

    private fun JSONObject?.doubles(): Map<String, Double> =
        if (this == null) emptyMap() else keys().asSequence().associateWith { optDouble(it) }

    private fun JSONObject?.strMap(): Map<String, String> =
        if (this == null) emptyMap() else keys().asSequence().associateWith { optString(it) }

    suspend fun sessions(baseUrl: String, token: String): SessionList = withContext(Dispatchers.IO) {
        http.newCall(request(baseUrl, token, "/sessions").build()).execute().check().use { r ->
            val j = JSONObject(r.body.string())
            val arr = j.getJSONArray("sessions")
            SessionList(j.optBoolean("recording", true), (0 until arr.length()).map { summaryOf(arr.getJSONObject(it)) })
        }
    }

    suspend fun session(baseUrl: String, token: String, sid: String): SessionDetail = withContext(Dispatchers.IO) {
        http.newCall(request(baseUrl, token, "/sessions/$sid").build()).execute().check().use { r ->
            val j = JSONObject(r.body.string())
            val arr = j.getJSONArray("items")
            SessionDetail(summaryOf(j), (0 until arr.length()).map {
                val c = arr.getJSONObject(it)
                SessionChunk(
                    c.optInt("seg"),
                    if (c.isNull("start")) null else c.optDouble("start"),
                    if (c.isNull("end")) null else c.optDouble("end"),
                    c.optString("lang"), c.optJSONObject("texts").strMap(), c.optJSONObject("took").doubles(),
                )
            })
        }
    }

    suspend fun delete(baseUrl: String, token: String, sid: String) = withContext(Dispatchers.IO) {
        http.newCall(request(baseUrl, token, "/sessions/$sid").delete().build()).execute().check().close()
    }

    /** Streams the whole session WAV into Downloads. [onProgress] gets 0..1 (or -1 when the size is unknown). */
    suspend fun downloadSession(
        context: Context, baseUrl: String, token: String, sid: String, onProgress: (Float) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        http.newCall(request(baseUrl, token, "/audio/$sid").build()).execute().check().use { r ->
            val name = Regex("filename=\"([^\"]+)\"").find(r.header("Content-Disposition").orEmpty())?.groupValues?.get(1)
                ?: "sstreamer_$sid.wav"
            val total = r.body.contentLength()
            var lastStep = -1
            ChunkSaver.saveStream(context, name, r.body.byteStream()) { written ->
                if (total <= 0) { onProgress(-1f); return@saveStream }
                val step = (written * 100 / total).toInt()
                if (step != lastStep) { lastStep = step; onProgress(written.toFloat() / total) }
            }
        }
    }
}
