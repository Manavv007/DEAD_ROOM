package com.onlyme.call.call

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.onlyme.call.ActiveCallActivity
import com.onlyme.call.R
import com.onlyme.call.audio.RnnoiseDenoiser
import com.onlyme.call.net.Backend
import io.livekit.android.LiveKit
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Owns the LiveKit Room and RNNoise denoiser for the lifetime of one call.
 *
 * WHY THIS EXISTS
 * ----------------
 * Before this, ActiveCallActivity owned the Room directly. That works while the
 * screen is in front of the user, but the instant the app is backgrounded,
 * MIUI/ColorOS (and stock Android under memory pressure) can kill the whole
 * process with no onDestroy() and no chance to disconnect gracefully - the call
 * just drops from the other side's perspective. A foreground service is the
 * only mechanism Android provides that keeps a process alive while backgrounded,
 * so the Room now lives here instead.
 *
 * FOREGROUND SERVICE TYPE: "microphone", not "phoneCall"
 * -------------------------------------------------------
 * "phoneCall" requires MANAGE_OWN_CALLS (a real android.telecom.ConnectionService
 * integration) or being the default dialer (ROLE_DIALER) - see
 * https://developer.android.com/develop/background-work/services/fgs/service-types.
 * We have neither, and building ConnectionService integration is a materially
 * bigger project than "keep the call alive in the background". "microphone" is
 * the correct type for what we actually do: continue capturing/streaming the
 * mic from the background. Its only runtime prerequisite is holding
 * RECORD_AUDIO, which the user has already granted before a call can start.
 * This is the same approach most VoIP apps without dialer-role integration use
 * (WhatsApp, Signal, Discord).
 *
 * ACTIVITY RELATIONSHIP
 * ----------------------
 * ActiveCallActivity is now UI-only: it binds to this service, reflects
 * [state] and forwards user actions (mute/speaker/AI toggle/end call). The
 * service is started (so it outlives the binding Activity) AND bound (so the
 * Activity can talk to it directly without IPC overhead - this is a same-process
 * bind, not cross-process).
 */
class CallForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun service(): CallForegroundService = this@CallForegroundService
    }

    /** Everything the UI needs to render, as one snapshot. */
    data class CallUiState(
        val connected: Boolean = false,
        val peerUid: String = "",
        val peerName: String? = null,
        val callStartedAtMs: Long = 0L,
        val muted: Boolean = false,
        val aiEnabled: Boolean = true,
        val debugLog: String = "",
        val ended: Boolean = false,
    )

    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob())

    private lateinit var room: Room
    private val denoiser = RnnoiseDenoiser()
    private var callId: String? = null
    private var watchJob: Job? = null
    private var notifTickerJob: Job? = null

    private val _state = MutableStateFlow(CallUiState())
    val state: StateFlow<CallUiState> = _state

    val currentDenoiser: RnnoiseDenoiser get() = denoiser

    override fun onCreate() {
        super.onCreate()
        room = LiveKit.create(applicationContext)
        scope.launch { room.events.collect { onRoomEvent(it) } }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_END_CALL) {
            endCall()
            return START_NOT_STICKY
        }

        // Idempotent: HomeActivity/IncomingCallActivity may call startService()
        // again if the user retries before the first attempt resolves.
        if (intent != null && callId == null) {
            val peerUid = intent.getStringExtra(EXTRA_PEER_UID).orEmpty()
            val peerName = intent.getStringExtra(EXTRA_PEER_NAME)
            callId = intent.getStringExtra(EXTRA_CALL_ID)
            val room0 = intent.getStringExtra(EXTRA_ROOM).orEmpty()
            val token = intent.getStringExtra(EXTRA_TOKEN).orEmpty()
            val url = intent.getStringExtra(EXTRA_URL).orEmpty()

            _state.update { it.copy(peerUid = peerUid, peerName = peerName) }

            // Must call startForeground() within Android 14's ~5s window from
            // service start, before anything that could plausibly be slow
            // (network connect, etc). The notification is built fresh each
            // time so it can show the peer name immediately.
            startForeground(NOTIFICATION_ID, buildNotification(peerName, connected = false))

            if (token.isEmpty() || url.isEmpty() || room0.isEmpty()) {
                debugLog("Missing call credentials.")
                endCall()
            } else {
                joinRoom(url, token)
                watchOutgoingCallIfCaller()
            }
        }
        // Not START_STICKY: if the system kills this service under extreme
        // memory pressure, restarting it with no call context to reconnect to
        // would be worse than just ending the call. START_STICKY is for work
        // that can resume from nothing; a live call cannot.
        return START_NOT_STICKY
    }

    // --- Room lifecycle ------------------------------------------------

    private fun joinRoom(url: String, token: String) {
        scope.launch {
            try {
                room.connect(url, token)
                room.localParticipant.setMicrophoneEnabled(true)
                debugLog("Microphone published.")
                attachDenoiser()
            } catch (e: Exception) {
                debugLog("Could not join the call: ${e.message}")
                endCall()
            }
        }
    }

    /**
     * If we are the caller, the callee might decline, never answer, or the
     * disconnect might happen in a way that never fires a clean LiveKit room
     * event on this device. Polling call state is the backstop for all of
     * those, so a caller is never left connected to an empty room forever.
     */
    private fun watchOutgoingCallIfCaller() {
        val id = callId ?: return
        watchJob?.cancel()
        watchJob = scope.launch {
            val client = Backend.clientFor(this@CallForegroundService)
            while (isActive && !_state.value.ended) {
                delay(2000)
                val callState = client.status(id).getOrNull() ?: continue
                when (callState) {
                    "ringing", "active" -> Unit
                    else -> {
                        endCall()
                        return@launch
                    }
                }
            }
        }
    }

    private fun onRoomEvent(event: RoomEvent) {
        when (event) {
            is RoomEvent.Connected -> {
                _state.update { it.copy(connected = true, callStartedAtMs = SystemClock.elapsedRealtime()) }
                startNotificationTicker()
            }
            is RoomEvent.Disconnected -> endCall()
            is RoomEvent.ParticipantDisconnected -> endCall()
            is RoomEvent.TrackPublished -> attachDenoiser()
            else -> Unit
        }
    }

    // --- RNNoise ---------------------------------------------------------

    private fun attachDenoiser() {
        val track = room.localParticipant
            .getTrackPublication(Track.Source.MICROPHONE)
            ?.track as? LocalAudioTrack ?: return

        track.setAudioBufferCallback(denoiser)
        debugLog("RNNoise attached to outgoing mic audio.")

        // Turn OFF WebRTC's own noise suppressor. Every NS model assumes raw
        // input, so running WebRTC's on top of RNNoise's output degrades both.
        // AEC and AGC stay on - they solve different problems.
        track.applyOptions(
            LocalAudioTrackOptions(
                noiseSuppression = false,
                echoCancellation = true,
                autoGainControl = true,
                highPassFilter = true,
                typingNoiseDetection = true,
            ),
        ).onFailure { debugLog("WARNING: could not disable WebRTC NS: ${it.message}") }

        denoiser.bypassReason?.let { debugLog("WARNING: $it") }
        _state.update { it.copy(aiEnabled = denoiser.enabled) }
    }

    fun setAiEnabled(enabled: Boolean) {
        denoiser.enabled = enabled
        _state.update { it.copy(aiEnabled = enabled) }
        debugLog(
            if (enabled) {
                "AI noise removal ON (frames: ${denoiser.framesProcessed})"
            } else {
                "AI noise removal OFF - sending raw mic audio"
            },
        )
    }

    // --- Controls ----------------------------------------------------------

    fun setMuted(muted: Boolean) {
        scope.launch { room.localParticipant.setMicrophoneEnabled(!muted) }
        _state.update { it.copy(muted = muted) }
    }

    fun endCall() {
        if (_state.value.ended) return
        _state.update { it.copy(ended = true) }
        watchJob?.cancel()
        notifTickerJob?.cancel()
        val id = callId
        room.disconnect()
        if (id != null) {
            scope.launch { Backend.clientFor(this@CallForegroundService).end(id) }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    fun room(): Room = room

    // --- Debug / diagnostics (read by ActiveCallActivity's panel) --------

    fun debugLog(message: String) {
        _state.update { it.copy(debugLog = it.debugLog + "\n" + message) }
    }

    suspend fun sampleInbound(track: Track): InboundSample? {
        val report = runCatching { track.getRTCStats() }.getOrNull() ?: return null
        var sample: InboundSample? = null
        runCatching {
            report.statsMap.values.forEach { stats ->
                if (stats.type == "inbound-rtp") {
                    val m = stats.members
                    fun num(key: String): Double? = (m[key] as? Number)?.toDouble()
                    val d = num("jitterBufferDelay")
                    val e = num("jitterBufferEmittedCount")
                    if (d != null && e != null) {
                        sample = InboundSample(d, e, num("jitter") ?: 0.0, num("packetsLost") ?: 0.0)
                    }
                }
            }
        }
        return sample
    }

    class InboundSample(val delay: Double, val emitted: Double, val jitter: Double, val lost: Double)

    // --- Notification --------------------------------------------------

    private fun startNotificationTicker() {
        notifTickerJob?.cancel()
        notifTickerJob = scope.launch {
            while (isActive && !_state.value.ended) {
                updateNotification()
                delay(1000)
            }
        }
    }

    private fun updateNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(_state.value.peerName, connected = _state.value.connected))
    }

    private fun buildNotification(peerName: String?, connected: Boolean): Notification {
        ensureChannel()
        val who = peerName?.takeIf { it.isNotBlank() } ?: getString(R.string.unknown_caller)

        val elapsed = if (connected && _state.value.callStartedAtMs > 0) {
            val secs = (SystemClock.elapsedRealtime() - _state.value.callStartedAtMs) / 1000
            String.format("%02d:%02d", secs / 60, secs % 60)
        } else {
            getString(R.string.call_notification_connecting)
        }

        val openIntent = Intent(this, ActiveCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val endIntent = Intent(this, CallForegroundService::class.java).apply {
            action = ACTION_END_CALL
        }
        val endPending = PendingIntent.getService(
            this,
            0,
            endIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle(who)
            .setContentText(elapsed)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.sym_call_missed, getString(R.string.hang_up), endPending)
            .build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Ongoing call",
            NotificationManager.IMPORTANCE_LOW, // distinct from the ringing channel: silent, just persistent info
        ).apply {
            description = "Shown while a call is in progress"
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        watchJob?.cancel()
        notifTickerJob?.cancel()
        room.disconnect()
        denoiser.release()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_CALL_ID = "callId"
        const val EXTRA_ROOM = "room"
        const val EXTRA_TOKEN = "token"
        const val EXTRA_URL = "url"
        const val EXTRA_PEER_UID = "peerUid"
        const val EXTRA_PEER_NAME = "peerName"
        const val ACTION_END_CALL = "com.onlyme.call.action.END_CALL_FROM_NOTIFICATION"

        private const val CHANNEL_ID = "onlyme_ongoing_call"
        private const val NOTIFICATION_ID = 2001
    }
}
