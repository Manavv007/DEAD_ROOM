package com.onlyme.call.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.onlyme.call.net.Backend
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Handles Decline tapped on the notification.
 *
 * Declining needs no UI, so it is done here rather than by opening the app -
 * tapping Decline should silence the phone immediately, not launch a screen.
 * Answering is the opposite: it needs the mic permission and a visible call
 * screen, so that action opens MainActivity instead.
 */
class CallActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_DECLINE) return
        val callId = intent.getStringExtra(IncomingCallNotifier.EXTRA_CALL_ID)

        // Stop the ringing first: the user asked for silence, and that should not
        // wait on a network round trip that might fail.
        IncomingCallNotifier.dismiss(context)

        if (callId.isNullOrBlank()) return

        // A BroadcastReceiver is killed as soon as onReceive returns, so hold the
        // process open while the decline is delivered.
        val pending = goAsync()
        val appContext = context.applicationContext
        Thread {
            try {
                runBlocking {
                    withTimeoutOrNull(10_000) {
                        Backend.clientFor(appContext).decline(callId)
                            .onSuccess { Log.i(TAG, "declined $callId") }
                            .onFailure { Log.w(TAG, "decline failed: ${it.message}") }
                    }
                }
            } finally {
                pending.finish()
            }
        }.start()
    }

    companion object {
        const val ACTION_DECLINE = "com.onlyme.call.action.DECLINE"
        private const val TAG = "CallActionReceiver"
    }
}
