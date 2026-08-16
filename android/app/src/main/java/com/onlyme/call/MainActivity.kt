package com.onlyme.call

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.onlyme.call.databinding.ActivityMainBinding
import io.livekit.android.LiveKit
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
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
                // Publish the mic. In Phase 2 the RNNoise model gets injected
                // upstream of this, via AudioProcessingController.capturePostProcessor.
                room.localParticipant.setMicrophoneEnabled(true)
                status("Microphone published.")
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
        super.onDestroy()
    }

    private companion object {
        const val KEY_URL = "url"
        const val KEY_TOKEN = "token"
    }
}
