package com.onlyme.call.push

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.onlyme.call.IncomingCallActivity

/**
 * Builds and shows the incoming-call notification.
 *
 * The aim is for an incoming call to behave like a phone call rather than a
 * chat message: ring aloud, appear over the lock screen, and keep ringing until
 * answered, declined, or the caller gives up.
 *
 * Three things are needed for that, and missing any one makes it feel wrong:
 *   - a channel with IMPORTANCE_HIGH and a ringtone sound (channel settings are
 *     fixed at creation time, so changing them later needs a new channel ID)
 *   - CATEGORY_CALL and a full-screen intent, which is what allows takeover of
 *     the lock screen
 *   - ongoing + no timeout, so it does not quietly disappear
 */
object IncomingCallNotifier {

    // Channel settings are immutable once created, so changing the sound needs a
    // new ID. v1 had its own ringtone; v2 is SILENT because Ringer now plays a
    // looping tone instead - a channel sound would play once and overlap it.
    const val CHANNEL_ID = "onlyme_incoming_calls_v2"
    const val NOTIFICATION_ID = 1001

    const val EXTRA_CALL_ID = "callId"
    const val EXTRA_FROM_NAME = "fromName"
    const val EXTRA_FROM_UID = "fromUid"
    const val EXTRA_AUTO_ACCEPT = "autoAccept"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            "Incoming calls",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Rings when someone calls you"
            // Silent on purpose: Ringer drives the looping ringtone and vibration.
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(true)
            setBypassDnd(false)
        }
        manager.createNotificationChannel(channel)

        // Tidy up the old noisy channel so its settings can't interfere.
        runCatching { manager.deleteNotificationChannel("onlyme_incoming_calls_v1") }
    }

    fun show(context: Context, callId: String, fromUid: String, fromName: String?) {
        ensureChannel(context)

        val who = fromName?.takeIf { it.isNotBlank() } ?: "Unknown caller"

        // Start the actual ringing. The notification is the visual half; this is
        // the audible half, and it keeps going until stopped.
        Ringer.start(context)

        // Tapping (or the lock-screen takeover) opens the app on this call.
        val openIntent = Intent(context, IncomingCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_CALL_ID, callId)
            putExtra(EXTRA_FROM_UID, fromUid)
            putExtra(EXTRA_FROM_NAME, who)
        }
        val openPending = PendingIntent.getActivity(
            context,
            callId.hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        // Answering needs the mic permission and a foreground UI, so "Answer"
        // opens the app rather than trying to join from the notification.
        val answerIntent = Intent(context, IncomingCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_CALL_ID, callId)
            putExtra(EXTRA_FROM_UID, fromUid)
            putExtra(EXTRA_FROM_NAME, who)
            putExtra(EXTRA_AUTO_ACCEPT, true)
        }
        val answerPending = PendingIntent.getActivity(
            context,
            callId.hashCode() + 1,
            answerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        // Declining needs no UI, so it can be done straight from the shade.
        val declinePending = PendingIntent.getBroadcast(
            context,
            callId.hashCode() + 2,
            Intent(context, CallActionReceiver::class.java).apply {
                action = CallActionReceiver.ACTION_DECLINE
                putExtra(EXTRA_CALL_ID, callId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle("Incoming call")
            .setContentText(who)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            // Ongoing + no auto-cancel: a ringing call should not be swipeable
            // away by accident, and should not vanish on its own.
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(openPending)
            // The full-screen intent is what turns this from a banner into a
            // call screen when the phone is locked.
            .setFullScreenIntent(openPending, true)
            .addAction(android.R.drawable.sym_call_incoming, "Answer", answerPending)
            .addAction(android.R.drawable.sym_call_missed, "Decline", declinePending)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()

        // POST_NOTIFICATIONS may be denied on Android 13+; notify() then throws
        // rather than failing silently, so it is caught here.
        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }
    }

    /** Stops both halves: the visible notification and the ringing. */
    fun dismiss(context: Context) {
        Ringer.stop()
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }
}
