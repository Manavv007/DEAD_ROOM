package com.onlyme.call

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.onlyme.call.audio.RnnoiseDenoiser
import com.onlyme.call.databinding.ActivityMainBinding
import io.livekit.android.LiveKit
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.Track
import kotlinx.coroutines.launch

/**
 * Phase 0.5 — the thinnest possible proof that two phones can join one LiveKit
 * room and hear each other.
 *
 * Deliberately absent: AI enhancement, ConnectionService, push/ringing, contacts,
 * any UI polish. Those are Phases 2, 3 and 4. The only question this screen
 * answers is "does audio get from this phone to another phone at all".
 *
 * URL and token can be typed in, or injected without typing via:
 *   adb shell am start -n com.onlyme.call/.MainActivity \
 *       --es url "ws://<LAN-IP>:7880" --es token "<JWT>"
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var room: Room

    /** RNNoise, running on the outgoing mic stream. Toggleable mid-call. */
    private val denoiser = RnnoiseDenoiser()

    /**
     * Dev-only convenience: remembers the last URL/token so that relaunching the
     * app from the launcher (after the phone is unplugged, or after Android kills
     * the process) doesn't force a 300+ character JWT to be typed by hand.
     * A real build would never persist a credential this way.
     */
    private val prefs by lazy { getSharedPreferences("phase05", MODE_PRIVATE) }

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                connect()
            } else {
                status("Microphone permission denied — cannot place a call.")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tvStatus.movementMethod = ScrollingMovementMethod()

        // Restore whatever was used last, then let adb extras override it.
        binding.etUrl.setText(prefs.getString(KEY_URL, "").orEmpty())
        binding.etToken.setText(prefs.getString(KEY_TOKEN, "").orEmpty())

        // Allow adb to prefill these so a long JWT never has to be typed on a phone.
        intent.getStringExtra("url")?.let { binding.etUrl.setText(it) }
        intent.getStringExtra("token")?.let { binding.etToken.setText(it) }

        room = LiveKit.create(applicationContext)

        binding.btnConnect.setOnClickListener { ensurePermissionThenConnect() }
        binding.btnDisconnect.setOnClickListener {
            room.disconnect()
            status("Disconnect requested.")
        }

        binding.btnToggleAi.setOnClickListener { toggleAi() }
        updateAiButton()
    }

    private fun toggleAi() {
        denoiser.enabled = !denoiser.enabled
        updateAiButton()
        status(
            if (denoiser.enabled) {
                "AI noise removal ON  (frames processed so far: ${denoiser.framesProcessed})"
            } else {
                "AI noise removal OFF - sending raw mic audio"
            },
        )
        denoiser.bypassReason?.let { status("WARNING: audio is passing through unprocessed - $it") }
    }

    private fun updateAiButton() {
        binding.btnToggleAi.setText(if (denoiser.enabled) R.string.ai_on else R.string.ai_off)
    }

    /**
     * Attaches RNNoise to the published microphone track. Called both right
     * after enabling the mic and on LocalTrackPublished, since the publication
     * may not exist yet at the moment the mic is switched on.
     */
    private fun attachDenoiser() {
        val track = room.localParticipant
            .getTrackPublication(Track.Source.MICROPHONE)
            ?.track as? LocalAudioTrack

        if (track == null) {
            status("Mic track not available yet - RNNoise not attached.")
            return
        }

        track.setAudioBufferCallback(denoiser)
        status("RNNoise attached to outgoing mic audio.")

        // Turn OFF WebRTC's own noise suppressor. Every NS model assumes raw
        // input, so running WebRTC's on top of RNNoise's output degrades both
        // and muddies the A/B comparison. AEC and AGC stay on - they solve
        // different problems and RNNoise does not replace them.
        track.applyOptions(
            LocalAudioTrackOptions(
                noiseSuppression = false,
                echoCancellation = true,
                autoGainControl = true,
                highPassFilter = true,
                typingNoiseDetection = true,
            ),
        ).onSuccess {
            status("WebRTC noise suppression disabled (avoids double-suppression).")
        }.onFailure {
            status("WARNING: could not disable WebRTC NS: ${it.message}")
        }

        denoiser.bypassReason?.let { status("WARNING: $it") }
    }

    private fun ensurePermissionThenConnect() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED

        if (granted) connect() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun connect() {
        val url = binding.etUrl.text.toString().trim()
        val token = binding.etToken.text.toString().trim()

        if (url.isEmpty() || token.isEmpty()) {
            status("Need both a server URL and a token.")
            return
        }

        prefs.edit().putString(KEY_URL, url).putString(KEY_TOKEN, token).apply()

        binding.btnConnect.isEnabled = false
        status("Connecting to $url ...")

        lifecycleScope.launch {
            launch {
                room.events.collect { event -> onRoomEvent(event) }
            }

            try {
                room.connect(url, token)
                // Publish the mic, then hook RNNoise onto the raw capture path.
                room.localParticipant.setMicrophoneEnabled(true)
                status("Microphone published.")
                attachDenoiser()
            } catch (e: Exception) {
                status("Connect failed: ${e.message}")
                binding.btnConnect.isEnabled = true
            }
        }
    }

    private fun onRoomEvent(event: RoomEvent) {
        when (event) {
            is RoomEvent.Connected -> {
                status("CONNECTED to room '${room.name}'")
                setConnectedUi(true)
            }

            is RoomEvent.Disconnected -> {
                status("DISCONNECTED")
                setConnectedUi(false)
            }

            is RoomEvent.ParticipantConnected ->
                status("Participant joined: ${event.participant.identity?.value}")

            is RoomEvent.ParticipantDisconnected ->
                status("Participant left: ${event.participant.identity?.value}")

            is RoomEvent.TrackSubscribed ->
                status("Subscribed to remote audio from ${event.participant.identity?.value}")

            is RoomEvent.TrackPublished -> {
                status("Track published by ${event.participant.identity?.value}")
                // Safety net: attachDenoiser() is also called right after the
                // mic is enabled, but the publication may not exist yet then.
                attachDenoiser()
            }

            else -> status(event::class.simpleName ?: "unknown event")
        }
    }

    private fun setConnectedUi(connected: Boolean) {
        binding.btnConnect.isEnabled = !connected
        binding.btnDisconnect.isEnabled = connected
    }

    private fun status(message: String) {
        runOnUiThread {
            binding.tvStatus.append("\n$message")
        }
    }

    override fun onDestroy() {
        room.disconnect()
        denoiser.release()
        super.onDestroy()
    }

    private companion object {
        const val KEY_URL = "url"
        const val KEY_TOKEN = "token"
    }
}
