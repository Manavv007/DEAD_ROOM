package com.onlyme.call

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.onlyme.call.call.CallForegroundService
import com.onlyme.call.databinding.ActivityActiveCallBinding
import com.onlyme.call.push.IncomingCallNotifier
import com.onlyme.call.ui.Avatars
import io.livekit.android.room.track.Track
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * The live call screen.
 *
 * UI ONLY. The LiveKit Room and RNNoise denoiser live in [CallForegroundService],
 * not here - this Activity binds to that service and reflects its state, and
 * forwards user actions (mute/speaker/AI toggle/end call) to it. That split is
 * what lets a call survive this Activity being destroyed by the OS: as long as
 * the foreground service is alive, the call is alive, and this screen is free
 * to be recreated, backgrounded, or killed and rebuilt without affecting it.
 *
 * If launched without a service already running (defensive: every real entry
 * point starts the service first), this Activity starts one itself so it never
 * silently does nothing.
 */
class ActiveCallActivity : AppCompatActivity() {

    private lateinit var binding: ActivityActiveCallBinding
    private var service: CallForegroundService? = null
    private var bound = false
    private var speakerOn = true
    private var timerJob: Job? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as? CallForegroundService.LocalBinder)?.service() ?: return
            service = svc
            observeService(svc)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityActiveCallBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnMute.setOnClickListener { toggleMute() }
        binding.btnSpeaker.setOnClickListener { toggleSpeaker() }
        binding.btnEndCall.setOnClickListener { service?.endCall() }
        binding.switchAi.setOnCheckedChangeListener { _, checked -> service?.setAiEnabled(checked) }
        binding.btnToggleDebug.setOnClickListener { toggleDebugPanel() }
        updateSpeakerUi()

        // Extras are only present when this Activity is what actually starts the
        // call (e.g. a future direct-launch path); the normal path is
        // HomeActivity/IncomingCallActivity starting the service themselves
        // before launching this screen, in which case these are absent and we
        // just bind to the already-running service below.
        val callId = intent.getStringExtra(CallForegroundService.EXTRA_CALL_ID)
        if (callId != null) {
            startCallService(intent)
        }
    }

    override fun onStart() {
        super.onStart()
        bindService(
            Intent(this, CallForegroundService::class.java),
            connection,
            Context.BIND_AUTO_CREATE,
        )
        bound = true
    }

    override fun onStop() {
        super.onStop()
        // Unbinding does NOT stop the service - it was started with
        // startService()/startForeground(), so it keeps running (and the call
        // stays connected) for as long as it needs to, independent of whether
        // any Activity is currently bound to observe it.
        if (bound) {
            unbindService(connection)
            bound = false
        }
        timerJob?.cancel()
    }

    private fun startCallService(source: Intent) {
        val serviceIntent = Intent(this, CallForegroundService::class.java).apply {
            putExtras(source)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun observeService(svc: CallForegroundService) {
        val peerUid = svc.state.value.peerUid
        binding.tvInitials.text = Avatars.initialsFor(svc.state.value.peerName, peerUid)
        (binding.avatarFrame.getChildAt(0).background as? android.graphics.drawable.GradientDrawable)
            ?.setColor(ContextCompat.getColor(this, Avatars.colorResFor(peerUid)))

        lifecycleScope.launch {
            svc.state.collect { state ->
                binding.tvCallerName.text = state.peerName?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.unknown_caller)

                updateMuteUi(state.muted)
                setAiUiState(state.aiEnabled)
                binding.tvDebugLog.text = state.debugLog.trim()

                if (state.connected && timerJob == null) {
                    startTimer(state.callStartedAtMs)
                }
                if (state.ended) {
                    returnToHome()
                }
            }
        }
    }

    // --- AI status ---------------------------------------------------------

    private fun setAiUiState(enabled: Boolean) {
        binding.tvAiStatus.setText(if (enabled) R.string.ai_status_on else R.string.ai_status_off)
        binding.aiDot.setBackgroundResource(
            if (enabled) R.drawable.bg_dot_success else R.drawable.bg_dot_muted,
        )
        if (binding.switchAi.isChecked != enabled) binding.switchAi.isChecked = enabled
    }

    // --- Controls --------------------------------------------------------

    private fun toggleMute() {
        val next = !(service?.state?.value?.muted ?: false)
        service?.setMuted(next)
    }

    private fun updateMuteUi(muted: Boolean) {
        binding.btnMute.setImageResource(if (muted) R.drawable.ic_mic_off else R.drawable.ic_mic)
        binding.btnMute.setBackgroundResource(
            if (muted) R.drawable.bg_circle_toggle_on else R.drawable.bg_circle_toggle_off,
        )
    }

    /**
     * Toggles between earpiece and loudspeaker via AudioManager. LiveKit routes
     * audio through the standard Android audio session, so this is a plain
     * AudioManager call rather than anything LiveKit-specific. Kept in the
     * Activity (not the service) since it is a local device-output setting with
     * no bearing on whether the call itself survives backgrounding.
     */
    private fun toggleSpeaker() {
        speakerOn = !speakerOn
        val audioManager = getSystemService(android.media.AudioManager::class.java)
        audioManager?.isSpeakerphoneOn = speakerOn
        updateSpeakerUi()
    }

    private fun updateSpeakerUi() {
        binding.btnSpeaker.setImageResource(
            if (speakerOn) R.drawable.ic_speaker else R.drawable.ic_speaker_off,
        )
        binding.btnSpeaker.setBackgroundResource(
            if (speakerOn) R.drawable.bg_circle_toggle_on else R.drawable.bg_circle_toggle_off,
        )
    }

    private fun startTimer(startedAtMs: Long) {
        if (startedAtMs <= 0) return
        timerJob?.cancel()
        timerJob = lifecycleScope.launch {
            while (isActive) {
                val elapsed = (SystemClock.elapsedRealtime() - startedAtMs) / 1000
                binding.tvCallTimer.text = String.format(
                    Locale.US,
                    "%02d:%02d",
                    elapsed / 60,
                    elapsed % 60,
                )
                delay(1000)
            }
        }
    }

    /**
     * Whatever got us here - HomeActivity's contact list, or
     * IncomingCallActivity's accept flow - once the call is over the user
     * should always land back on Home, with nothing stale left in the stack. A
     * plain finish() only pops this screen, which can leave IncomingCallActivity
     * sitting underneath when we arrived via that path.
     */
    private fun returnToHome() {
        IncomingCallNotifier.dismiss(this)
        startActivity(
            Intent(this, HomeActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            },
        )
        finish()
    }

    // --- Debug panel -----------------------------------------------------

    private fun toggleDebugPanel() {
        val showing = binding.debugScroll.visibility == android.view.View.VISIBLE
        binding.debugScroll.visibility =
            if (showing) android.view.View.GONE else android.view.View.VISIBLE
        binding.btnToggleDebug.setText(
            if (showing) R.string.show_call_diagnostics else R.string.hide_call_diagnostics,
        )
        if (!showing) dumpStats()
    }

    /**
     * Reads WebRTC's own stats so latency can be attributed instead of guessed
     * at. jitterBufferDelay is cumulative, so it is sampled twice 4s apart and
     * diffed to see what the buffer is doing right now rather than a
     * whole-session average.
     */
    private fun dumpStats() {
        val svc = service ?: return
        lifecycleScope.launch {
            val remote = svc.room().remoteParticipants.values.firstNotNullOfOrNull { p ->
                p.getTrackPublication(Track.Source.MICROPHONE)?.track
            }
            if (remote == null) {
                svc.debugLog("No remote audio yet.")
                return@launch
            }
            val first = svc.sampleInbound(remote)
            delay(4000)
            val second = svc.sampleInbound(remote)
            if (first == null || second == null) {
                svc.debugLog("stats unavailable")
                return@launch
            }
            val emitted = second.emitted - first.emitted
            if (emitted > 0) {
                val ms = (second.delay - first.delay) / emitted * 1000.0
                svc.debugLog("Jitter buffer now: ${ms.toInt()} ms")
            }
            svc.debugLog("Network jitter: ${(second.jitter * 1000).toInt()} ms")
            svc.debugLog("Packets lost: ${second.lost.toInt()}")
            svc.debugLog("RNNoise frames processed: ${svc.currentDenoiser.framesProcessed}")
        }
    }
}
