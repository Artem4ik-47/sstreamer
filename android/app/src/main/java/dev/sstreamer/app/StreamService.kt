package dev.sstreamer.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.sstreamer.app.webrtc.WebRtcClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.webrtc.PeerConnection

/** Foreground service that owns the WebRTC connection so streaming survives screen-off. */
class StreamService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var client: WebRtcClient? = null
    private var job: Job? = null
    private var stopping = false
    private var finishing = false
    private var finishJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopRequested()
            else -> startStreaming()
        }
        return START_NOT_STICKY
    }

    private fun startStreaming() {
        if (job?.isActive == true) return
        stopping = false
        finishing = false
        createChannel()
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, notification("Connecting…"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
        )
        StreamRepository.setStatus(Status.Connecting)
        job = scope.launch {
            try {
                val settings = Prefs(applicationContext).flow.first()
                StreamRepository.beginSession(settings.model.models)
                val c = WebRtcClient(
                    context = applicationContext,
                    baseUrl = settings.url,
                    token = settings.token,
                    voiceProcessing = settings.voiceProcessing,
                    models = settings.model.models,
                    deviceName = settings.deviceName.ifBlank { android.os.Build.MODEL },
                    onMessage = ::onMessage,
                    onLevel = StreamRepository::setLevel,
                    onConnectionState = ::onConnectionState,
                )
                client = c
                c.connect()
            } catch (e: Exception) {
                stopStreaming(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** Stop pressed: wait for the results still being decoded, unless already waiting (then stop for real). */
    private fun stopRequested() {
        val c = client
        if (finishing || c == null || StreamRepository.state.value.status != Status.Live) {
            stopStreaming(null)
            return
        }
        finishing = true
        c.requestStop()
        StreamRepository.setStatus(Status.Finishing)
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification("Finishing transcription…"))
        finishJob = scope.launch {
            delay(FINISH_TIMEOUT_MS)  // the server never said "done" (older server, or a stuck decode)
            stopStreaming(null)
        }
    }

    private fun onMessage(j: org.json.JSONObject) {
        // callbacks arrive on WebRTC threads
        scope.launch {
            when (j.optString("type")) {
                "done" -> if (finishing) stopStreaming(null)
                "partial" -> StreamRepository.setPartial(j.optString("text"))
                "segment" -> {
                    val arr = j.optJSONArray("models")
                    val models = if (arr != null) (0 until arr.length()).map { arr.getString(it) } else listOf("parakeet")
                    StreamRepository.addSegment(j.optInt("seg", -1), models, chunkOf(j))
                }
                "final" -> StreamRepository.addFinal(
                    j.optString("model", "parakeet"), j.optInt("seg", -1), j.optString("text"), j.optString("lang"),
                    j.optDouble("took", -1.0), chunkOf(j),
                )
            }
        }
    }

    /** Chunk location from the message (session id + start/end seconds), or null if absent. */
    private fun chunkOf(j: org.json.JSONObject): ChunkRef? =
        if (j.has("start") && j.has("end") && j.optDouble("end") > j.optDouble("start")) {
            ChunkRef(j.optString("session").ifBlank { null }, j.optDouble("start"), j.optDouble("end"))
        } else null

    private fun onConnectionState(s: PeerConnection.PeerConnectionState) {
        scope.launch {
            if (stopping) return@launch
            when (s) {
                PeerConnection.PeerConnectionState.CONNECTED -> if (!finishing) {
                    StreamRepository.setStatus(Status.Live)
                    getSystemService(NotificationManager::class.java)
                        .notify(NOTIFICATION_ID, notification("Streaming to server"))
                }
                PeerConnection.PeerConnectionState.FAILED,
                PeerConnection.PeerConnectionState.CLOSED,
                PeerConnection.PeerConnectionState.DISCONNECTED -> stopStreaming(if (finishing) null else "Connection lost")
                else -> {}
            }
        }
    }

    private fun stopStreaming(error: String?) {
        if (stopping) return
        stopping = true
        finishJob?.cancel()
        job?.cancel()
        client?.close()
        client = null
        StreamRepository.abandonPending()
        if (error != null) StreamRepository.setStatus(Status.Error, error) else StreamRepository.setStatus(Status.Idle)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (!stopping) {
            client?.close()
            StreamRepository.setStatus(Status.Idle)
        }
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        val ch = NotificationChannel(CHANNEL_ID, "Streaming", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, StreamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("sstreamer")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "stream"
        private const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "dev.sstreamer.app.STOP"
        private const val FINISH_TIMEOUT_MS = 180_000L

        fun start(context: Context) =
            ContextCompat.startForegroundService(context, Intent(context, StreamService::class.java))

        fun stop(context: Context) =
            context.startService(Intent(context, StreamService::class.java).setAction(ACTION_STOP))
    }
}
