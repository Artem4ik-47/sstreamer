package dev.sstreamer.app.webrtc

import android.content.Context
import android.media.MediaRecorder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.sqrt

/**
 * Streams the microphone to the server over WebRTC and receives transcripts on a data channel.
 *
 * Signaling is a single HTTP POST /offer {sdp, type, token} -> {sdp, type}.
 */
class WebRtcClient(
    private val context: Context,
    private val baseUrl: String,
    private val token: String,
    private val voiceProcessing: Boolean,
    private val models: List<String>,
    private val deviceName: String,
    private val onMessage: (JSONObject) -> Unit,
    private val onLevel: (Float) -> Unit,
    private val onConnectionState: (PeerConnection.PeerConnectionState) -> Unit,
) {
    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    private var pc: PeerConnection? = null
    private var channel: DataChannel? = null
    private var track: AudioTrack? = null

    suspend fun connect() {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .createInitializationOptions()
        )
        val adm = JavaAudioDeviceModule.builder(context.applicationContext)
            // VOICE_COMMUNICATION applies the system echo canceller; plain MIC does not.
            .setAudioSource(
                if (voiceProcessing) MediaRecorder.AudioSource.VOICE_COMMUNICATION
                else MediaRecorder.AudioSource.MIC
            )
            .setUseHardwareAcousticEchoCanceler(voiceProcessing)
            .setUseHardwareNoiseSuppressor(voiceProcessing)
            .setSamplesReadyCallback { onLevel(rms(it.data)) }
            .createAudioDeviceModule()
        this.adm = adm
        val factory = PeerConnectionFactory.builder().setAudioDeviceModule(adm).createPeerConnectionFactory()
        this.factory = factory

        val constraints = MediaConstraints().apply {
            val voice = voiceProcessing.toString()
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", voice))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", voice))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", voice))
            // Gain control stays on: it lifts quiet sources (e.g. a phone speaker at low volume).
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
        }
        val source = factory.createAudioSource(constraints)
        val track = factory.createAudioTrack("mic", source)
        this.track = track

        val gathered = CompletableDeferred<Unit>()
        val config = PeerConnection.RTCConfiguration(
            listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        ).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }

        val observer = object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {
                if (s == PeerConnection.IceGatheringState.COMPLETE) gathered.complete(Unit)
            }
            override fun onIceCandidate(c: IceCandidate) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
            override fun onAddStream(s: MediaStream) {}
            override fun onRemoveStream(s: MediaStream) {}
            override fun onDataChannel(c: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) = onConnectionState(s)
        }
        val pc = factory.createPeerConnection(config, observer) ?: error("Could not create peer connection")
        this.pc = pc

        pc.addTrack(track, listOf("sstreamer"))

        val ch = pc.createDataChannel("transcript", DataChannel.Init())
        channel = ch
        ch.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previous: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                runCatching { JSONObject(String(bytes, StandardCharsets.UTF_8)) }
                    .onSuccess(onMessage)
            }
        })

        val offer = pc.createOfferAwait(MediaConstraints())
        pc.setLocalAwait(offer)
        // Wait for ICE gathering so the SDP carries all candidates (no trickle ICE needed).
        withTimeoutOrNull(4000) { gathered.await() }

        val local = pc.localDescription
        val answer = postOffer(local.description, "offer")
        pc.setRemoteAwait(SessionDescription(SessionDescription.Type.ANSWER, answer))
    }

    /**
     * Graceful stop: tell the server we are done, stop sending audio (this also releases the microphone)
     * and keep the connection open so results that are still being decoded can arrive.
     * The server answers with a "done" message when everything has been sent.
     */
    fun requestStop() {
        runCatching {
            val msg = "{\"type\":\"stop\"}".toByteArray(StandardCharsets.UTF_8)
            channel?.send(DataChannel.Buffer(java.nio.ByteBuffer.wrap(msg), false))
        }
        runCatching { pc?.senders?.forEach { it.setTrack(null, false) } }
    }

    fun close() {
        runCatching { channel?.close() }
        runCatching { channel?.dispose() }
        runCatching { pc?.close() }
        runCatching { pc?.dispose() }
        runCatching { track?.dispose() }
        runCatching { factory?.dispose() }
        runCatching { adm?.release() }
        channel = null; pc = null; track = null; factory = null; adm = null
    }

    private suspend fun postOffer(sdp: String, type: String): String = withContext(Dispatchers.IO) {
        val body = JSONObject().put("sdp", sdp).put("type", type).put("token", token)
            .put("models", JSONArray(models)).put("name", deviceName).toString()
        val req = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/offer")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body.string()
            when {
                resp.code == 401 -> error("Wrong token")
                resp.code == 400 -> error(runCatching { JSONObject(text).getString("error") }.getOrDefault("Bad request"))
                !resp.isSuccessful -> error("Server error ${resp.code}")
                else -> JSONObject(text).getString("sdp")
            }
        }
    }

    private fun rms(pcm: ByteArray): Float {
        var sum = 0.0
        var n = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            sum += s.toDouble() * s
            n++
            i += 2
        }
        if (n == 0) return 0f
        val r = sqrt(sum / n) / 32768.0
        // perceptual-ish scaling into 0..1
        return (r * 6).coerceIn(0.0, 1.0).toFloat()
    }

    companion object {
        private val http = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()

        /** What /health reports: the models the server has loaded. */
        data class Health(val models: Set<String>, val recording: Boolean, val summary: String)

        suspend fun health(baseUrl: String): Health = withContext(Dispatchers.IO) {
            val req = Request.Builder().url(baseUrl.trimEnd('/') + "/health").build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val j = JSONObject(resp.body.string())
                val arr = j.optJSONArray("models")
                val models = if (arr != null) (0 until arr.length()).map { arr.getString(it) }.toSet()
                else setOf("parakeet")  // older server without the field
                Health(models, j.optBoolean("recording", false), "${models.joinToString(" + ")} · ${j.optInt("sessions")} active")
            }
        }
    }
}

private class Sdp(private val onOk: (SessionDescription?) -> Unit, private val onFail: (String) -> Unit) : SdpObserver {
    override fun onCreateSuccess(d: SessionDescription) = onOk(d)
    override fun onSetSuccess() = onOk(null)
    override fun onCreateFailure(e: String) = onFail(e)
    override fun onSetFailure(e: String) = onFail(e)
}

private suspend fun PeerConnection.createOfferAwait(c: MediaConstraints): SessionDescription =
    suspendCancellableCoroutine { k ->
        createOffer(Sdp({ k.resume(it!!) }, { k.resumeWithException(IllegalStateException(it)) }), c)
    }

private suspend fun PeerConnection.setLocalAwait(d: SessionDescription) =
    suspendCancellableCoroutine<Unit> { k ->
        setLocalDescription(Sdp({ k.resume(Unit) }, { k.resumeWithException(IllegalStateException(it)) }), d)
    }

private suspend fun PeerConnection.setRemoteAwait(d: SessionDescription) =
    suspendCancellableCoroutine<Unit> { k ->
        setRemoteDescription(Sdp({ k.resume(Unit) }, { k.resumeWithException(IllegalStateException(it)) }), d)
    }
