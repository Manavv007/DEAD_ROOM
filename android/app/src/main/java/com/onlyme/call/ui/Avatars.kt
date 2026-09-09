package com.onlyme.call.ui

import android.graphics.drawable.GradientDrawable
import androidx.core.content.ContextCompat
import com.onlyme.call.R

/**
 * Deterministic per-contact identity: initials + a colour picked from a small
 * fixed palette, keyed off the uid so the same person always gets the same
 * colour on every screen and every device, without needing a server-side
 * "avatar colour" field.
 */
object Avatars {

    /** Copper-family + a couple of muted neutrals, kept within one hue family
     *  so the app doesn't turn into a rainbow of contact colours. */
    private val palette = intArrayOf(
        R.color.copper_600,
        R.color.copper_500,
        R.color.signal_600,
        R.color.signal_500,
        R.color.copper_700,
    )

    fun initialsFor(name: String?, fallback: String): String {
        val source = name?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
        val parts = source.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return when {
            parts.size >= 2 -> "${parts[0].first()}${parts[1].first()}".uppercase()
            parts.size == 1 -> parts[0].take(2).uppercase()
            else -> "?"
        }
    }

    fun colorResFor(uid: String): Int {
        // Simple deterministic hash -> stable across app restarts and devices.
        val bucket = uid.fold(0) { acc, c -> (acc * 31 + c.code) }.let { Math.abs(it) }
        return palette[bucket % palette.size]
    }

    /** Tints a copy of bg_avatar's shape for a specific uid. */
    fun tintedAvatarDrawable(context: android.content.Context, uid: String): GradientDrawable {
        val drawable = GradientDrawable()
        drawable.shape = GradientDrawable.OVAL
        drawable.setColor(ContextCompat.getColor(context, colorResFor(uid)))
        return drawable
    }
}
