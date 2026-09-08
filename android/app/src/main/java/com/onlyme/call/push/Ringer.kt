package com.onlyme.call.push

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * Plays a looping ringtone and a repeating vibration for an incoming call.
 *
 * WHY THIS IS NEEDED
 * ------------------
 * A notification's sound plays exactly once, and its vibration pattern fires
 * once, so an incoming call announced purely by a notification feels like a
 * message: one buzz and silence. A phone call has to keep ringing until it is
 * answered, declined, or the caller gives up, and the only way to get that is to
 * drive the ringtone and vibrator directly.
 *
 * The notification channel is therefore deliberately SILENT (see
 * [IncomingCallNotifier]); if it also had a sound, both would play at once.
 *
 * Uses STREAM_RING so it follows the ringer volume and respects silent mode,
 * which is what a user expects: silencing the phone must silence calls too.
 */
object Ringer {

    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null

    @Synchronized
    fun start(context: Context) {
        // Idempotent: a duplicate push, or the poll fallback firing alongside the
        // push, must not start a second overlapping ringtone.
        if (player != null) return

        startTone(context)
        startVibration(context)
    }

    @Synchronized
    fun stop() {
        runCatching {
            player?.apply {
                if (isPlaying) stop()
                release()
            }
        }.onFailure { Log.w(TAG, "stopping ringtone failed: ${it.message}") }
        player = null

        runCatching { vibrator?.cancel() }
        vibrator = null
    }

    private fun startTone(context: Context) {
        val uri = RingtoneManager.getActualDefaultRingtoneUri(context, RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: return

        runCatching {
            player = MediaPlayer().apply {
                setDataSource(context, uri)
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                // The whole point: keep going until told to stop.
                isLooping = true
                prepare()
                start()
            }
        }.onFailure {
            Log.w(TAG, "could not play ringtone: ${it.message}")
            player = null
        }
    }

    private fun startVibration(context: Context) {
        // Respect the ringer mode. In silent the phone must not buzz; in vibrate
        // mode it must, even though the tone will be muted by the stream volume.
        val audio = context.getSystemService(AudioManager::class.java)
        if (audio?.ringerMode == AudioManager.RINGER_MODE_SILENT) return

        val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        } ?: return

        vibrator = vib
        val pattern = longArrayOf(0, 800, 900)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                // repeat index 0 => loop the whole pattern, unlike a notification
                // vibration which plays through once.
                vib.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(pattern, 0)
            }
        }.onFailure { Log.w(TAG, "could not vibrate: ${it.message}") }
    }

    private const val TAG = "Ringer"
}
