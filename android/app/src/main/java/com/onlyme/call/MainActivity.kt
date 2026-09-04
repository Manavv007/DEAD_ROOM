package com.onlyme.call

import android.Manifest
import android.content.Intent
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
import kotlinx.coroutines.delay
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
     * Dev convenience: remembers the last URL/token so that relaunching the app
     * after Android kills the process doesn't force a 300+ character JWT to be
     * typed by hand. The URL is harmless to persist; the token is short-lived
     * (12 h default) so persisting it is acceptable for the dev/testing flow
     * that this single-screen UI is.
     */
    private val prefs by lazy { getSharedPreferences("onlyme-dev", MODE_PRIVATE) }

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

        // Default to the deployed VPS. Empty on first run so the user (or
        // dev script) can fall back to a LAN server by editing the field.
        val defaultUrl = if (prefs.getString(KEY_URL, null).isNullOrEmpty()) DEFAULT_URL else ""
        binding.etUrl.setText(prefs.getString(KEY_URL, defaultUrl).orEmpty())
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
        binding.btnStats.setOnClickListener { dumpStats() }
        updateAiButton()
    }

    /**
     * Reads WebRTC's own stats so latency can be attributed instead of guessed at.
     *
     * The number that matters most is the jitter buffer delay: WebRTC sizes that
     * buffer to survive the worst network jitter it has seen, so on a flaky link
     * it will deliberately hold hundreds of milliseconds of audio. If that value
     * is large, the delay is network-induced. If it is small but the call still
     * feels laggy, the remaining delay is in the device's audio stack (capture +
     * playout), which is common on budget hardware and cannot be fixed from here.
     */
    private fun dumpStats() {
        lifecycleScope.launch {
            val remote = room.remoteParticipants.values.firstNotNullOfOrNull { p ->
                p.getTrackPublication(Track.Source.MICROPHONE)?.track
            }
            if (remote == null) {
                status("No remote audio yet - connect the other phone first.")
                return@launch
            }

            // jitterBufferDelay/EmittedCount are CUMULATIVE totals, so dividing
            // them gives a whole-session average that a bad first few seconds
            // inflates permanently. Sampling twice and diffing gives the delay
            // the buffer is actually running right now.
            status("--- sampling 4s ---")
            val first = sampleInbound(remote)
            delay(4000)
            val second = sampleInbound(remote)

            if (first == null || second == null) {
                status("stats unavailable")
                return@launch
            }

            val emitted = second.emitted - first.emitted
            if (emitted > 0) {
                val nowMs = (second.delay - first.delay) / emitted * 1000.0
                status("JITTER BUFFER NOW: ${nowMs.toInt()} ms  (last 4s)")
            } else {
                status("no audio flowing - is the other side talking?")
            }
            if (second.emitted > 0) {
                status("jitter buffer session avg: ${(second.delay / second.emitted * 1000).toInt()} ms")
            }
            status("network jitter: ${(second.jitter * 1000).toInt()} ms")
            status("packets lost: ${second.lost.toInt()} (+${(second.lost - first.lost).toInt()} in window)")

            report("INBOUND detail", remote)
            room.localParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track?.let {
                report("OUTBOUND detail", it)
            }

            status("RNNoise ~10 ms; frames done: ${denoiser.framesProcessed}")
        }
    }

    private class InboundSample(
        val delay: Double,
        val emitted: Double,
        val jitter: Double,
        val lost: Double,
    )

    private suspend fun sampleInbound(track: Track): InboundSample? {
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

    private suspend fun report(heading: String, track: Track) {
        val report = runCatching { track.getRTCStats() }.getOrNull()
        if (report == null) {
            status("$heading: stats unavailable")
            return
        }

        status(heading)
        runCatching {
            report.statsMap.values.forEach { stats ->
                val m = stats.members
                fun num(key: String): Double? = (m[key] as? Number)?.toDouble()

                when (stats.type) {
                    "inbound-rtp" -> {
                        val delay = num("jitterBufferDelay")
                        val emitted = num("jitterBufferEmittedCount")
                        if (delay != null && emitted != null && emitted > 0) {
                            val ms = delay / emitted * 1000.0
                            status("  jitter buffer: ${ms.toInt()} ms  <-- receiver buffering")
                        }
                        num("jitter")?.let { status("  network jitter: ${(it * 1000).toInt()} ms") }
                        num("packetsLost")?.let { status("  packets lost: ${it.toInt()}") }
                        val concealed = num("concealedSamples")
                        val total = num("totalSamplesReceived")
                        if (concealed != null && total != null && total > 0) {
                            val pct = concealed / total * 100.0
                            status("  concealed (dropout patching): ${"%.2f".format(pct)}%")
                        }
                    }

                    "remote-inbound-rtp" ->
                        num("roundTripTime")?.let {
                            status("  round trip: ${(it * 1000).toInt()} ms")
                        }

                    "candidate-pair" ->
                        num("currentRoundTripTime")?.let {
                            status("  path round trip: ${(it * 1000).toInt()} ms")
                        }
                }
            }
        }.onFailure { status("  (could not parse stats: ${it.message})") }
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

    /**
     * Handles a re-launch via `adb ... am start --es url ... --es token ...`.
     * Without this, when the activity is already running Android routes the new
     * extras here instead of onCreate, so the fields silently keep the old
     * server address - which is easy to mistake for a connection bug.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra("url")?.let {
            binding.etUrl.setText(it)
            status("URL updated from intent: $it")
        }
        intent.getStringExtra("token")?.let {
            binding.etToken.setText(it)
            status("Token updated from intent.")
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

        // Deployed LiveKit SFU behind Caddy on the Azure VPS.
        // See server.yaml on the VM and HANDOFF.md "Phase 3 — VPS deployment".
        const val DEFAULT_URL = "wss://onlyme-manav.duckdns.org"
    }
}
