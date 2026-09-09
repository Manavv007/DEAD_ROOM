package com.onlyme.call

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.widget.EditText
import android.widget.ImageButton
import android.widget.PopupMenu
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.firebase.messaging.FirebaseMessaging
import com.onlyme.call.auth.GoogleAuth
import com.onlyme.call.call.CallForegroundService
import com.onlyme.call.databinding.ActivityHomeBinding
import com.onlyme.call.net.Backend
import com.onlyme.call.net.BackendClient
import com.onlyme.call.push.IncomingCallNotifier
import com.onlyme.call.ui.Avatars
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * The signed-in root screen: identity, contacts, invite. Everything about
 * placing or answering a specific call lives in IncomingCallActivity /
 * ActiveCallActivity - this screen's only call-related job is starting one and
 * showing that one is ringing in.
 */
class HomeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHomeBinding
    private lateinit var auth: GoogleAuth

    private var contacts: List<BackendClient.Contact> = emptyList()
    private var incomingCallId: String? = null
    private var pendingInviteCode: String? = null
    private var pollJob: Job? = null

    private var afterMicPermission: (() -> Unit)? = null
    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) afterMicPermission?.invoke()
            afterMicPermission = null
        }
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        auth = GoogleAuth(applicationContext, getString(R.string.default_web_client_id))
        if (!auth.isSignedIn) {
            startActivity(Intent(this, SignInActivity::class.java))
            finish()
            return
        }

        binding.tvAccountName.text = firstNameOf(auth.currentName) ?: auth.currentEmail ?: "there"
        binding.btnInvite.setOnClickListener { createAndShareInvite() }
        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, DevToolsActivity::class.java))
        }
        binding.btnAccept.setOnClickListener { withMic { openIncoming(autoAccept = true) } }
        binding.btnDecline.setOnClickListener { declineFromBanner() }

        IncomingCallNotifier.ensureChannel(this)
        requestNotificationPermissionIfNeeded()

        registerAndStartPolling()
        handleInviteIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInviteIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (auth.isSignedIn) loadContacts()
    }

    private fun firstNameOf(displayName: String?): String? =
        displayName?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.takeIf { it.isNotEmpty() }

    // --- Registration + push token ----------------------------------------

    private fun registerAndStartPolling() {
        lifecycleScope.launch {
            val deviceToken = runCatching { FirebaseMessaging.getInstance().token.await() }.getOrNull()
            Backend.clientFor(this@HomeActivity).register(auth.currentName, deviceToken).fold(
                onSuccess = {
                    pendingInviteCode?.let { code ->
                        pendingInviteCode = null
                        acceptInvite(code)
                    }
                    loadContacts()
                },
                onFailure = { /* transient - contacts refresh will surface it */ },
            )
            startPolling()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // --- Invites -----------------------------------------------------------

    private fun handleInviteIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (intent.action != Intent.ACTION_VIEW) return
        val segments = data.pathSegments
        if (segments.size < 2 || segments[0] != "i") return
        val code = segments[1].takeIf { it.isNotBlank() } ?: return
        pendingInviteCode = code
        // registerAndStartPolling() (already run in onCreate) will consume this
        // once registration completes; if it already has, consume it now.
        if (pendingInviteCode != null) {
            lifecycleScope.launch {
                val stillPending = pendingInviteCode
                if (stillPending == code) {
                    pendingInviteCode = null
                    acceptInvite(code)
                }
            }
        }
    }

    private fun acceptInvite(code: String) {
        lifecycleScope.launch {
            Backend.clientFor(this@HomeActivity).acceptInvite(code).fold(
                onSuccess = { loadContacts() },
                onFailure = { /* invalid/expired/self - silently ignored on Home;
                                the invite screen itself would show detail if we
                                had one, but a failed accept is a no-op here */ },
            )
        }
    }

    private fun createAndShareInvite() {
        binding.btnInvite.isEnabled = false
        lifecycleScope.launch {
            Backend.clientFor(this@HomeActivity).createInvite().fold(
                onSuccess = { invite ->
                    val who = invite.inviterName ?: "A friend"
                    val message = getString(R.string.invite_message_template, who, invite.url)
                    startActivity(
                        Intent.createChooser(
                            Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.invite_share_subject))
                                putExtra(Intent.EXTRA_TEXT, message)
                            },
                            getString(R.string.invite_friend),
                        ),
                    )
                    binding.btnInvite.isEnabled = true
                },
                onFailure = { binding.btnInvite.isEnabled = true },
            )
        }
    }

    // --- Contacts ------------------------------------------------------

    private fun loadContacts() {
        lifecycleScope.launch {
            Backend.clientFor(this@HomeActivity).contacts().fold(
                onSuccess = { list -> contacts = list; renderContacts() },
                onFailure = { /* keep showing the last known list */ },
            )
        }
    }

    private fun renderContacts() {
        val container = binding.contactsContainer
        container.removeAllViews()
        binding.emptyState.visibility =
            if (contacts.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        binding.labelContacts.visibility =
            if (contacts.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE

        for ((index, contact) in contacts.withIndex()) {
            val row = layoutInflater.inflate(R.layout.item_contact, container, false)
            bindContactRow(row, contact)
            if (index > 0) {
                (row as? android.view.ViewGroup)?.let {
                    val params = it.layoutParams as android.view.ViewGroup.MarginLayoutParams
                    params.topMargin = resources.getDimensionPixelSize(R.dimen.space_8)
                    it.layoutParams = params
                }
            }
            container.addView(row)
        }
    }

    private fun bindContactRow(row: android.view.View, contact: BackendClient.Contact) {
        row.findViewById<TextView>(R.id.tvContactName).text = contact.label
        row.findViewById<TextView>(R.id.tvInitials).text =
            Avatars.initialsFor(contact.label, contact.uid)
        (row.findViewById<android.view.View>(R.id.avatarBg).background as? GradientDrawable)
            ?.setColor(ContextCompat.getColor(this, Avatars.colorResFor(contact.uid)))

        val sub = row.findViewById<TextView>(R.id.tvContactSub)
        val dot = row.findViewById<android.view.View>(R.id.statusDot)
        if (contact.reachable) {
            sub.setText(R.string.reachable_yes)
            dot.setBackgroundResource(R.drawable.bg_dot_success)
        } else {
            sub.setText(R.string.reachable_no)
            dot.setBackgroundResource(R.drawable.bg_dot_muted)
        }

        row.findViewById<ImageButton>(R.id.btnContactCall).setOnClickListener {
            withMic { placeCall(contact) }
        }
        row.findViewById<ImageButton>(R.id.btnContactMore).setOnClickListener { anchor ->
            showContactMenu(anchor, contact)
        }
    }

    private fun showContactMenu(anchor: android.view.View, contact: BackendClient.Contact) {
        PopupMenu(this, anchor).apply {
            menu.add(getString(R.string.rename_action))
            menu.add(getString(R.string.remove_action))
            setOnMenuItemClickListener { item ->
                when (item.title) {
                    getString(R.string.rename_action) -> promptRename(contact)
                    getString(R.string.remove_action) -> removeContact(contact)
                }
                true
            }
        }.show()
    }

    private fun promptRename(contact: BackendClient.Contact) {
        val input = EditText(this).apply {
            setText(contact.alias ?: contact.displayName ?: "")
            hint = contact.displayName ?: contact.uid.take(8)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename_title)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val alias = input.text.toString().trim().ifEmpty { null }
                lifecycleScope.launch {
                    Backend.clientFor(this@HomeActivity).renameContact(contact.uid, alias)
                        .onSuccess { loadContacts() }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun removeContact(contact: BackendClient.Contact) {
        lifecycleScope.launch {
            Backend.clientFor(this@HomeActivity).removeContact(contact.uid)
                .onSuccess { loadContacts() }
        }
    }

    // --- Calling -----------------------------------------------------------

    private fun withMic(action: () -> Unit) {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) action() else { afterMicPermission = action; micPermission.launch(Manifest.permission.RECORD_AUDIO) }
    }

    private fun placeCall(contact: BackendClient.Contact) {
        lifecycleScope.launch {
            Backend.clientFor(this@HomeActivity).initiate(contact.uid).fold(
                onSuccess = { session ->
                    val serviceIntent = Intent(this@HomeActivity, CallForegroundService::class.java).apply {
                        putExtra(CallForegroundService.EXTRA_CALL_ID, session.callId)
                        putExtra(CallForegroundService.EXTRA_ROOM, session.room)
                        putExtra(CallForegroundService.EXTRA_TOKEN, session.token)
                        putExtra(CallForegroundService.EXTRA_URL, session.url)
                        putExtra(CallForegroundService.EXTRA_PEER_UID, contact.uid)
                        putExtra(CallForegroundService.EXTRA_PEER_NAME, contact.label)
                    }
                    // Start the service FIRST: the call begins connecting
                    // immediately, independent of whether ActiveCallActivity
                    // launches promptly or is briefly delayed by the OS.
                    ContextCompat.startForegroundService(this@HomeActivity, serviceIntent)
                    startActivity(Intent(this@HomeActivity, ActiveCallActivity::class.java))
                },
                onFailure = { /* BackendClient's explain() already gives a
                                specific reason; a toast/snackbar would surface
                                it - omitted here for brevity, see DevTools log
                                for the same information during testing */ },
            )
        }
    }

    // --- Incoming call banner (in-app fallback to the push notification) ---

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            val client = Backend.clientFor(this@HomeActivity)
            while (isActive) {
                client.pending().onSuccess { calls ->
                    val first = calls.firstOrNull()
                    if (first != null && first.callId != incomingCallId) {
                        incomingCallId = first.callId
                        val who = first.fromName ?: first.fromUid
                        showIncomingBanner(who)
                        IncomingCallNotifier.show(this@HomeActivity, first.callId, first.fromUid, first.fromName)
                    } else if (calls.isEmpty() && incomingCallId != null) {
                        incomingCallId = null
                        hideIncomingBanner()
                        IncomingCallNotifier.dismiss(this@HomeActivity)
                    }
                }
                delay(3000)
            }
        }
    }

    private fun showIncomingBanner(who: String) {
        binding.tvIncoming.text = getString(R.string.incoming_call_from, who)
        binding.incomingBanner.visibility = android.view.View.VISIBLE
    }

    private fun hideIncomingBanner() {
        binding.incomingBanner.visibility = android.view.View.GONE
    }

    private fun openIncoming(autoAccept: Boolean) {
        val id = incomingCallId ?: return
        hideIncomingBanner()
        startActivity(
            Intent(this, IncomingCallActivity::class.java).apply {
                putExtra(IncomingCallNotifier.EXTRA_CALL_ID, id)
                putExtra(IncomingCallNotifier.EXTRA_AUTO_ACCEPT, autoAccept)
            },
        )
    }

    private fun declineFromBanner() {
        val id = incomingCallId ?: return
        incomingCallId = null
        hideIncomingBanner()
        IncomingCallNotifier.dismiss(this)
        lifecycleScope.launch { Backend.clientFor(this@HomeActivity).decline(id) }
    }

    override fun onDestroy() {
        pollJob?.cancel()
        super.onDestroy()
    }
}
