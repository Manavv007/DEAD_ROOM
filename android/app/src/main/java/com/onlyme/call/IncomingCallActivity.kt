package com.onlyme.call

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.onlyme.call.auth.GoogleAuth
import com.onlyme.call.call.CallForegroundService
import com.onlyme.call.databinding.ActivityIncomingCallBinding
import com.onlyme.call.net.Backend
import com.onlyme.call.push.IncomingCallNotifier
import com.onlyme.call.ui.Avatars
import kotlinx.coroutines.launch

/**
 * Full-screen ringing UI.
 *
 * Launched either by [IncomingCallNotifier]'s full-screen intent (over the
 * lock screen, from a killed app) or from HomeActivity's in-app banner. Its
 * only two jobs are Accept and Decline; joining the room itself happens in
 * ActiveCallActivity, which this hands off to on Accept.
 */
class IncomingCallActivity : AppCompatActivity() {

    private lateinit var binding: ActivityIncomingCallBinding
    private lateinit var auth: GoogleAuth
    private var callId: String? = null
    private var fromUid: String = ""
    private var fromName: String? = null

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) doAccept() else finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Turns the screen on and shows over the lock screen. showWhenLocked /
        // turnScreenOn on the manifest entry cover most of this on API 27+;
        // these flags are the pre-27 fallback and are otherwise harmless no-ops.
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD,
        )

        binding = ActivityIncomingCallBinding.inflate(layoutInflater)
        setContentView(binding.root)
        auth = GoogleAuth(applicationContext, getString(R.string.default_web_client_id))

        callId = intent.getStringExtra(IncomingCallNotifier.EXTRA_CALL_ID)
        fromUid = intent.getStringExtra(IncomingCallNotifier.EXTRA_FROM_UID).orEmpty()
        fromName = intent.getStringExtra(IncomingCallNotifier.EXTRA_FROM_NAME)

        if (callId.isNullOrBlank()) {
            finish()
            return
        }

        val displayName = fromName?.takeIf { it.isNotBlank() } ?: getString(R.string.unknown_caller)
        binding.tvCallerName.text = displayName
        binding.tvInitials.text = Avatars.initialsFor(fromName, fromUid)
        (binding.avatarFrame.getChildAt(0).background as? android.graphics.drawable.GradientDrawable)
            ?.setColor(ContextCompat.getColor(this, Avatars.colorResFor(fromUid)))

        binding.btnAccept.setOnClickListener { withMicPermission { doAccept() } }
        binding.btnDecline.setOnClickListener { doDecline() }

        if (intent.getBooleanExtra(IncomingCallNotifier.EXTRA_AUTO_ACCEPT, false)) {
            withMicPermission { doAccept() }
        }
    }

    private fun withMicPermission(action: () -> Unit) {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) action() else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun doAccept() {
        val id = callId ?: return
        binding.btnAccept.isEnabled = false
        binding.btnDecline.isEnabled = false
        IncomingCallNotifier.dismiss(this)
        lifecycleScope.launch {
            Backend.clientFor(this@IncomingCallActivity).accept(id).fold(
                onSuccess = { session ->
                    val serviceIntent = Intent(this@IncomingCallActivity, CallForegroundService::class.java).apply {
                        putExtra(CallForegroundService.EXTRA_CALL_ID, session.callId)
                        putExtra(CallForegroundService.EXTRA_ROOM, session.room)
                        putExtra(CallForegroundService.EXTRA_TOKEN, session.token)
                        putExtra(CallForegroundService.EXTRA_URL, session.url)
                        putExtra(CallForegroundService.EXTRA_PEER_UID, fromUid)
                        putExtra(CallForegroundService.EXTRA_PEER_NAME, fromName)
                    }
                    // Start the service FIRST so the call begins connecting
                    // immediately, before ActiveCallActivity has even launched.
                    ContextCompat.startForegroundService(this@IncomingCallActivity, serviceIntent)
                    startActivity(Intent(this@IncomingCallActivity, ActiveCallActivity::class.java))
                    finish()
                },
                onFailure = {
                    // The call is gone (missed/cancelled/already answered elsewhere).
                    finish()
                },
            )
        }
    }

    private fun doDecline() {
        val id = callId ?: return
        binding.btnAccept.isEnabled = false
        binding.btnDecline.isEnabled = false
        IncomingCallNotifier.dismiss(this)
        lifecycleScope.launch {
            Backend.clientFor(this@IncomingCallActivity).decline(id)
            finish()
        }
    }
}
