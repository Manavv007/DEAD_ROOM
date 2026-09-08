package com.onlyme.call.push

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.onlyme.call.net.Backend
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Receives high-priority data messages and rings the phone.
 *
 * The backend sends data-only messages on purpose. A `notification` payload
 * would be rendered by the OS and never reach this class while the app is
 * backgrounded, so there would be no way to ring with a proper call UI, offer
 * Answer/Decline, or stop ringing when the caller hangs up.
 *
 * Note what the push does NOT contain: no room name, no LiveKit token. Push
 * payloads travel through Google and land in notification history and logs, so
 * they carry only who is calling and which call. Credentials come from an
 * authenticated /call/accept once the user actually answers.
 */
class CallMessagingService : FirebaseMessagingService() {

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        Log.i(TAG, "push received: type=${data["type"]}")

        when (data["type"]) {
            "incoming_call" -> {
                val callId = data["callId"]
                if (callId.isNullOrBlank()) {
                    Log.w(TAG, "incoming_call with no callId, ignoring")
                    return
                }
                IncomingCallNotifier.show(
                    context = this,
                    callId = callId,
                    fromUid = data["fromUid"].orEmpty(),
                    fromName = data["fromName"],
                )
            }

            // The caller gave up. Stop ringing, otherwise the phone rings for a
            // call that no longer exists and answering it just fails.
            "call_cancelled" -> {
                Log.i(TAG, "caller cancelled; stopping the ring")
                IncomingCallNotifier.dismiss(this)
            }

            else -> Log.w(TAG, "unknown push type: ${data["type"]}")
        }
    }

    /**
     * Called when FCM issues a new registration token, which happens on install,
     * app data clear, and occasional rotation. The backend cannot ring a device
     * whose token it does not have, so this must reach the server.
     *
     * If the user is not signed in yet there is nobody to attach it to; the token
     * is re-sent by MainActivity after sign-in instead.
     */
    override fun onNewToken(token: String) {
        Log.i(TAG, "new FCM token")
        if (!Backend.isSignedIn()) {
            Log.i(TAG, "not signed in; MainActivity will register this token later")
            return
        }
        // onNewToken runs on a background thread with a limited window, so block
        // briefly rather than fire-and-forget, which could be killed mid-request.
        runBlocking {
            withTimeoutOrNull(10_000) {
                Backend.clientFor(applicationContext)
                    .register(displayName = null, fcmToken = token)
                    .onSuccess { Log.i(TAG, "device token registered") }
                    .onFailure { Log.w(TAG, "could not register device token: ${it.message}") }
            }
        }
    }

    private companion object {
        const val TAG = "CallMessaging"
    }
}
