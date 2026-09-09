package com.onlyme.call

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.onlyme.call.auth.GoogleAuth
import com.onlyme.call.databinding.ActivityDevToolsBinding
import com.onlyme.call.net.Backend

/**
 * Debug/advanced screen: server URL override, account info, sign-out.
 *
 * Only reachable via the gear icon on Home - never part of any primary flow -
 * so this is where the old single-screen build's debug plumbing lives now
 * instead of being visible on every screen.
 *
 * Per-call WebRTC stats moved to ActiveCallActivity's own diagnostics panel,
 * since they only mean anything during a live call; this screen keeps the
 * server URL override, which is meaningful even with no call in progress.
 */
class DevToolsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDevToolsBinding
    private lateinit var auth: GoogleAuth

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDevToolsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        auth = GoogleAuth(applicationContext, getString(R.string.default_web_client_id))
        binding.tvAccountDebug.text = buildString {
            append(auth.currentName ?: auth.currentEmail ?: "signed in")
            append("\nuid: ")
            append(auth.currentUid)
        }

        binding.etUrl.setText(Backend.serverUrl(this))

        binding.btnSignOut.setOnClickListener {
            auth.signOut()
            startActivity(
                Intent(this, SignInActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                },
            )
        }

        binding.btnStats.setOnClickListener {
            status("Stats are shown per-call now: open a call and tap 'Show call diagnostics'.")
        }
    }

    override fun onPause() {
        super.onPause()
        val url = binding.etUrl.text.toString().trim()
        if (url.isNotEmpty()) {
            getSharedPreferences("onlyme-dev", MODE_PRIVATE).edit().putString("url", url).apply()
        }
    }

    private fun status(message: String) {
        binding.tvStatus.append("\n$message")
    }
}
