package com.onlyme.call

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.onlyme.call.audio.RnnoiseDenoiser
import com.onlyme.call.auth.GoogleAuth
import com.onlyme.call.databinding.ActivityMainBinding
import com.onlyme.call.net.BackendClient
import com.onlyme.call.push.IncomingCallNotifier
import com.google.firebase.messaging.FirebaseMessaging
import io.livekit.android.LiveKit
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.Track
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * Single-screen client for authenticated calls.
 *
 * SECURITY SHAPE
 * --------------
 * The app cannot mint LiveKit tokens and cannot choose a room name. It signs in
 * with Google, gets a Firebase ID token, and asks the backend to start or accept
 * a call. The backend verifies that token against Google's public keys, decides
 * who the user is from the verified claims, generates the room name itself, and
 * returns a LiveKit token scoped to that one call. So a modified or decompiled
 * client has nothing extra to ask for.
 *
 * Still deliberately absent: FCM ringing (the callee polls instead),
 * ConnectionService, contacts, and a real dialer UI. Pairing is done by copying
 * the other person's user ID, which is shown on screen.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var room: Room
    private lateinit var auth: GoogleAuth

    /** RNNoise, running on the outgoing mic stream. Toggleable mid-call. */
    private val denoiser = RnnoiseDenoiser()

    /** Only the server URL is persisted; credentials are held by Firebase. */
    private val prefs by lazy { getSharedPreferences("onlyme-dev", MODE_PRIVATE) }

    /** The call currently ringing for us, if any. */
    private var incomingCallId: String? = null

    /** The call we are on, so it can be ended server-side too. */
    private var activeCallId: String? = null

    /** Contacts as last loaded from the server. */
    private var contacts: List<BackendClient.Contact> = emptyList()

    /**
     * An invite code from a deep link that we could not accept yet because the
     * user is not signed in. Held so the link is not silently lost - being sent
     * a link and having nothing happen is the worst possible outcome.
     */
    private var pendingInviteCode: String? = null

    private var pollJob: Job? = null

    /** Watches an outgoing call so a decline or no-answer is reported. */
    private var outgoingWatchJob: Job? = null

    private fun backend(): BackendClient =
        BackendClient(
            baseUrl = BackendClient.httpBaseFrom(serverUrl()),
            tokenProvider = { auth.idToken() },
        )

    private fun serverUrl(): String =
        binding.etUrl.text.toString().trim().ifEmpty { DEFAULT_URL }

    /** Set when the mic permission is granted, so the pending action can resume. */
    private var afterPermission: (() -> Unit)? = null

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                afterPermission?.invoke()
            } else {
                status("Microphone permission denied - cannot place or take a call.")
            }
            afterPermission = null
        }

    /**
     * Android 13+ requires this before any notification can be posted. Without
     * it the push still arrives but nothing rings, which looks exactly like a
     * broken server, so it is asked for up front.
     */
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                status(
                    "Notifications denied - incoming calls will NOT ring. " +
                        "Enable them in Settings to be called.",
                )
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tvStatus.movementMethod = ScrollingMovementMethod()
        binding.etUrl.setText(prefs.getString(KEY_URL, DEFAULT_URL).orEmpty().ifEmpty { DEFAULT_URL })
        intent.getStringExtra("url")?.let { binding.etUrl.setText(it) }

        room = LiveKit.create(applicationContext)
        // default_web_client_id is generated by the google-services plugin from
        // app/google-services.json, so the OAuth client ID is never hardcoded.
        auth = GoogleAuth(applicationContext, getString(R.string.default_web_client_id))

        binding.btnSignIn.setOnClickListener { signIn() }
        binding.btnSignOut.setOnClickListener { signOut() }
        binding.btnInvite.setOnClickListener { createAndShareInvite() }
        binding.btnRefreshContacts.setOnClickListener { loadContacts() }
        binding.btnAccept.setOnClickListener { withMic { acceptCall() } }
        binding.btnDecline.setOnClickListener { declineCall() }
        binding.btnHangUp.setOnClickListener { hangUp() }
        binding.btnToggleAi.setOnClickListener { toggleAi() }
        binding.btnStats.setOnClickListener { dumpStats() }

        updateAiButton()
        refreshAccountUi()

        IncomingCallNotifier.ensureChannel(this)
        requestNotificationPermissionIfNeeded()

        lifecycleScope.launch {
            room.events.collect { event -> onRoomEvent(event) }
        }

        if (auth.isSignedIn) {
            status("Already signed in as ${auth.currentUid}")
            registerAndStartPolling()
        } else {
            status("Sign in with Google to begin.")
        }

        // If we were launched by tapping the incoming-call notification.
        handleCallIntent(intent)
        // Or by tapping an invite link someone sent.
        handleInviteIntent(intent)
    }

    // --- Invites and contacts ---------------------------------------------

    /**
     * Picks an invite code out of a deep link.
     *
     * Android verifies the link against /.well-known/assetlinks.json, so a tap in
     * WhatsApp lands here directly rather than in a browser.
     */
    private fun handleInviteIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (intent.action != Intent.ACTION_VIEW) return
        val segments = data.pathSegments
        // Expect /i/<code>
        if (segments.size < 2 || segments[0] != "i") return
        val code = segments[1].takeIf { it.isNotBlank() } ?: return

        if (!auth.isSignedIn) {
            // Don't drop it: accept as soon as sign-in completes.
            pendingInviteCode = code
            status("Invite received. Sign in to accept it.")
            return
        }
        acceptInvite(code)
    }

    private fun acceptInvite(code: String) {
        status("Accepting invite ...")
        lifecycleScope.launch {
            backend().acceptInvite(code).fold(
                onSuccess = { contact ->
                    status(
                        if (contact.alias != null || contact.displayName != null) {
                            "You and ${contact.label} are now contacts."
                        } else {
                            "Contact added."
                        },
                    )
                    loadContacts()
                },
                onFailure = { e -> status("Could not accept the invite: ${e.message}") },
            )
        }
    }

    /**
     * Creates a single-use link and hands it to the system share sheet, so it can
     * go out over WhatsApp, Instagram, SMS - anything that carries text.
     */
    private fun createAndShareInvite() {
        binding.btnInvite.isEnabled = false
        status("Creating an invite link ...")
        lifecycleScope.launch {
            backend().createInvite().fold(
                onSuccess = { invite ->
                    val who = invite.inviterName ?: "A friend"
                    val message =
                        "$who is inviting you to OnlyMe, a calling app that removes " +
                            "background noise on your phone before it is sent.\n\n" +
                            "Tap to connect: ${invite.url}\n\n" +
                            "(This link works once.)"
                    status("Invite link ready: ${invite.url}")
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
                onFailure = { e ->
                    status("Could not create an invite: ${e.message}")
                    binding.btnInvite.isEnabled = true
                },
            )
        }
    }

    private fun loadContacts() {
        lifecycleScope.launch {
            backend().contacts().fold(
                onSuccess = { list ->
                    contacts = list
                    renderContacts()
                },
                onFailure = { e -> status("Could not load contacts: ${e.message}") },
            )
        }
    }

    /** Rebuilds the contact rows. Small lists, so a plain LinearLayout is enough. */
    private fun renderContacts() {
        val container = binding.contactsContainer
        container.removeAllViews()
        binding.tvContactsEmpty.visibility =
            if (contacts.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE

        for (contact in contacts) {
            val row = layoutInflater.inflate(R.layout.item_contact, container, false)
            val name = row.findViewById<android.widget.TextView>(R.id.tvContactName)
            val sub = row.findViewById<android.widget.TextView>(R.id.tvContactSub)
            val callBtn = row.findViewById<android.widget.Button>(R.id.btnContactCall)
            val renameBtn = row.findViewById<android.widget.Button>(R.id.btnContactRename)

            name.text = contact.label
            // Being explicit beats a silent failure when someone cannot be rung.
            sub.text = if (contact.reachable) {
                "Can be reached"
            } else {
                "Their phone will not ring (app not open recently)"
            }
            callBtn.setOnClickListener { withMic { placeCall(contact) } }
            renameBtn.setOnClickListener { promptRename(contact) }
            container.addView(row)
        }
    }

    private fun promptRename(contact: BackendClient.Contact) {
        val input = android.widget.EditText(this).apply {
            setText(contact.alias ?: contact.displayName ?: "")
            hint = contact.displayName ?: contact.uid.take(8)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.rename_title)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val alias = input.text.toString().trim().ifEmpty { null }
                lifecycleScope.launch {
                    backend().renameContact(contact.uid, alias).fold(
                        onSuccess = {
                            status("Renamed.")
                            loadContacts()
                        },
                        onFailure = { e -> status("Could not rename: ${e.message}") },
                    )
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    /**
     * Picks up a call from the notification. `autoAccept` is set by the Answer
     * action so the user does not have to tap twice.
     */
    private fun handleCallIntent(intent: Intent?) {
        val callId = intent?.getStringExtra(IncomingCallNotifier.EXTRA_CALL_ID) ?: return
        val fromName = intent.getStringExtra(IncomingCallNotifier.EXTRA_FROM_NAME)
        val autoAccept = intent.getBooleanExtra(IncomingCallNotifier.EXTRA_AUTO_ACCEPT, false)

        incomingCallId = callId
        binding.tvIncoming.text = "Incoming call from ${fromName ?: "unknown"}"
        binding.btnAccept.isEnabled = true
        binding.btnDecline.isEnabled = true
        status("Opened from notification: call from ${fromName ?: "unknown"}")

        if (autoAccept) {
            status("Answering ...")
            withMic { acceptCall() }
        }
    }

    // --- Auth --------------------------------------------------------------

    private fun signIn() {
        binding.btnSignIn.isEnabled = false
        status("Opening Google sign-in ...")
        lifecycleScope.launch {
            auth.signIn(this@MainActivity).fold(
                onSuccess = { uid ->
                    status("Signed in. Your user ID: $uid")
                    refreshAccountUi()
                    registerAndStartPolling()
                },
                onFailure = { e ->
                    status("Sign-in failed: ${e.message}")
                    binding.btnSignIn.isEnabled = true
                },
            )
        }
    }

    private fun signOut() {
        pollJob?.cancel()
        pollJob = null
        auth.signOut()
        incomingCallId = null
        activeCallId = null
        status("Signed out.")
        refreshAccountUi()
    }

    /**
     * Tells the backend this user exists so others can call them, then starts
     * watching for incoming calls.
     *
     * The FCM device token goes up in the same request: the server cannot ring a
     * device whose token it does not hold, so a user who registers without one
     * is reachable only while the app is open and polling.
     */
    private fun registerAndStartPolling() {
        lifecycleScope.launch {
            prefs.edit().putString(KEY_URL, serverUrl()).apply()

            val deviceToken = fetchFcmToken()
            if (deviceToken == null) {
                status("WARNING: no push token - incoming calls will not ring.")
            }

            backend().register(auth.currentName, deviceToken).fold(
                onSuccess = {
                    status(
                        if (deviceToken != null) {
                            "Registered. You can be called, and your phone will ring."
                        } else {
                            "Registered, but without push. Keep the app open to receive calls."
                        },
                    )
                    // Registration must exist before an invite can be accepted or
                    // contacts loaded, so both happen here rather than earlier.
                    pendingInviteCode?.let { code ->
                        pendingInviteCode = null
                        acceptInvite(code)
                    }
                    loadContacts()
                },
                onFailure = { e -> status("Could not register: ${e.message}") },
            )
            startPolling()
        }
    }

    /** Current FCM registration token, or null if Play Services cannot supply one. */
    private suspend fun fetchFcmToken(): String? =
        runCatching { FirebaseMessaging.getInstance().token.await() }
            .onFailure { status("Could not get a push token: ${it.message}") }
            .getOrNull()

    private fun refreshAccountUi() {
        val signedIn = auth.isSignedIn
        binding.tvAccount.text = if (signedIn) {
            buildString {
                append(auth.currentName ?: auth.currentEmail ?: "signed in")
                append("\n\nYour user ID:\n")
                append(auth.currentUid)
                append("\n\n(Use \"Invite a friend\" rather than sharing this ID.)")
            }
        } else {
            getString(R.string.not_signed_in)
        }
        binding.btnSignIn.isEnabled = !signedIn
        binding.btnSignOut.isEnabled = signedIn
        binding.btnInvite.isEnabled = signedIn
        binding.btnRefreshContacts.isEnabled = signedIn
    }

    // --- Incoming call polling --------------------------------------------

    /**
     * Polls for incoming calls.
     *
     * A stand-in for push: FCM will deliver the same information without the
     * battery cost, at which point this stays only as a fallback. Note the
     * server returns no room name or token here - accepting is what produces
     * those - so polling cannot be used to harvest call credentials.
     */
    private fun startPolling() {
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            val client = backend()
            while (isActive) {
                client.pending().onSuccess { calls ->
                    val first = calls.firstOrNull()
                    if (first != null && first.callId != incomingCallId) {
                        incomingCallId = first.callId
                        val who = first.fromName ?: first.fromUid
                        runOnUiThread {
                            binding.tvIncoming.text = "Incoming call from $who"
                            binding.btnAccept.isEnabled = true
                            binding.btnDecline.isEnabled = true
                        }
                        status("Incoming call from $who")
                        // Ring here too. If the push failed or the device has no
                        // token, this is the only thing that makes a noise. Same
                        // notification ID, so a push-shown ring is just updated.
                        IncomingCallNotifier.show(
                            context = this@MainActivity,
                            callId = first.callId,
                            fromUid = first.fromUid,
                            fromName = first.fromName,
                        )
                    } else if (calls.isEmpty() && incomingCallId != null) {
                        // Caller gave up, or it timed out into missed.
                        incomingCallId = null
                        IncomingCallNotifier.dismiss(this@MainActivity)
                        runOnUiThread {
                            binding.tvIncoming.setText(R.string.no_incoming)
                            binding.btnAccept.isEnabled = false
                            binding.btnDecline.isEnabled = false
                        }
                    }
                }
                delay(3000)
            }
        }
    }

    // --- Call control -----------------------------------------------------

    private fun withMic(action: () -> Unit) {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            action()
        } else {
            afterPermission = action
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun placeCall(contact: BackendClient.Contact) {
        binding.btnHangUp.isEnabled = false
        status("Calling ${contact.label} ...")
        lifecycleScope.launch {
            backend().initiate(contact.uid).fold(
                onSuccess = { session ->
                    activeCallId = session.callId
                    if (session.pushed) {
                        status("Ringing ${contact.label}'s phone.")
                    } else {
                        status(
                            "Call created, but their phone could not be rung " +
                                "(${session.pushReason ?: "unknown"}). They will only see " +
                                "it if the app is open.",
                        )
                    }
                    joinRoom(session)
                    // Watch for decline / no answer, so the caller is not left
                    // staring at a connected room with nobody in it.
                    watchOutgoingCall(session.callId)
                },
                onFailure = { e ->
                    status("Could not start the call: ${e.message}")
                    resetCallUi()
                },
            )
        }
    }

    /**
     * Polls the state of an outgoing call until it stops ringing.
     *
     * Without this the caller gets no feedback when the callee declines: the room
     * stays connected with nobody in it and the Call button stays disabled, which
     * looks like the app has hung. FCM tells the callee about the caller; this is
     * the other direction.
     */
    private fun watchOutgoingCall(callId: String) {
        outgoingWatchJob?.cancel()
        outgoingWatchJob = lifecycleScope.launch {
            val client = backend()
            while (isActive) {
                delay(2000)
                val state = client.status(callId).getOrNull() ?: continue
                when (state) {
                    "ringing" -> Unit // keep waiting
                    "active" -> return@launch // they answered; nothing to report
                    "declined" -> {
                        status("They declined the call.")
                        endLocalCall()
                        return@launch
                    }
                    "missed" -> {
                        status("No answer.")
                        endLocalCall()
                        return@launch
                    }
                    "ended" -> {
                        status("Call ended.")
                        endLocalCall()
                        return@launch
                    }
                    else -> return@launch
                }
            }
        }
    }

    /** Leaves the room and puts the UI back into a callable state. */
    private fun endLocalCall() {
        activeCallId = null
        room.disconnect()
        resetCallUi()
    }

    private fun resetCallUi() {
        runOnUiThread {
            binding.btnHangUp.isEnabled = false
            // Contact rows carry the Call buttons now, so re-enable them wholesale.
            renderContacts()
        }
    }

    private fun acceptCall() {
        val callId = incomingCallId ?: run {
            status("No incoming call.")
            return
        }
        binding.btnAccept.isEnabled = false
        binding.btnDecline.isEnabled = false
        IncomingCallNotifier.dismiss(this)
        status("Accepting ...")
        lifecycleScope.launch {
            backend().accept(callId).fold(
                onSuccess = { session ->
                    activeCallId = session.callId
                    incomingCallId = null
                    binding.tvIncoming.setText(R.string.no_incoming)
                    joinRoom(session)
                },
                onFailure = { e -> status("Could not accept: ${e.message}") },
            )
        }
    }

    private fun declineCall() {
        val callId = incomingCallId ?: return
        binding.btnAccept.isEnabled = false
        binding.btnDecline.isEnabled = false
        incomingCallId = null
        binding.tvIncoming.setText(R.string.no_incoming)
        IncomingCallNotifier.dismiss(this)
        lifecycleScope.launch {
            backend().decline(callId).fold(
                onSuccess = { status("Declined.") },
                onFailure = { e -> status("Could not decline: ${e.message}") },
            )
        }
    }

    private fun hangUp() {
        val callId = activeCallId
        activeCallId = null
        outgoingWatchJob?.cancel()
        room.disconnect()
        IncomingCallNotifier.dismiss(this)
        resetCallUi()
        status("Hung up.")
        if (callId != null) {
            lifecycleScope.launch { backend().end(callId) }
        }
    }

    /** Joins the LiveKit room for a call the server has authorised us for. */
    private suspend fun joinRoom(session: BackendClient.CallSession) {
        val url = session.url.ifEmpty { serverUrl() }
        status("Joining call (room ${session.room.take(12)}..., ${session.ttlSeconds}s token)")
        try {
            room.connect(url, session.token)
            room.localParticipant.setMicrophoneEnabled(true)
            status("Microphone published.")
            attachDenoiser()
        } catch (e: Exception) {
            status("Could not join the call: ${e.message}")
            resetCallUi()
        }
    }

    // --- RNNoise -----------------------------------------------------------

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
     * after enabling the mic and on TrackPublished, since the publication may
     * not exist yet at the moment the mic is switched on.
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

    // --- Stats -------------------------------------------------------------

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
                status("No remote audio yet - is the other side connected?")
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

    // --- Room events -------------------------------------------------------

    private fun onRoomEvent(event: RoomEvent) {
        when (event) {
            is RoomEvent.Connected -> {
                status("CONNECTED to room '${room.name}'")
                setInCallUi(true)
            }

            is RoomEvent.Disconnected -> {
                status("DISCONNECTED")
                setInCallUi(false)
            }

            is RoomEvent.ParticipantConnected ->
                status("They joined the call: ${event.participant.identity?.value}")

            is RoomEvent.ParticipantDisconnected -> {
                status("They hung up.")
                // Otherwise the call sits "connected" to an empty room.
                endLocalCall()
            }

            is RoomEvent.TrackSubscribed ->
                status("Receiving audio from ${event.participant.identity?.value}")

            is RoomEvent.TrackPublished -> {
                // Safety net: attachDenoiser() is also called right after the
                // mic is enabled, but the publication may not exist yet then.
                attachDenoiser()
            }

            else -> Unit
        }
    }

    private fun setInCallUi(inCall: Boolean) {
        binding.btnHangUp.isEnabled = inCall
    }

    private fun status(message: String) {
        runOnUiThread { binding.tvStatus.append("\n$message") }
    }

    /** Allows `adb ... am start --es url ...` to repoint a running app. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra("url")?.let {
            binding.etUrl.setText(it)
            status("URL updated from intent: $it")
        }
        // The notification uses singleTask + CLEAR_TOP, so when the app is
        // already open the call arrives here rather than in onCreate.
        handleCallIntent(intent)
        // Same for an invite link tapped while the app is already running.
        handleInviteIntent(intent)
    }

    override fun onDestroy() {
        pollJob?.cancel()
        outgoingWatchJob?.cancel()
        IncomingCallNotifier.dismiss(this)
        room.disconnect()
        denoiser.release()
        super.onDestroy()
    }

    private companion object {
        const val KEY_URL = "url"

        // Deployed LiveKit SFU + backend behind Caddy on the Azure VM.
        const val DEFAULT_URL = "wss://onlyme-manav.duckdns.org"
    }
}
