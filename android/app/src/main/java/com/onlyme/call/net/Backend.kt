package com.onlyme.call.net

import android.content.Context
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.tasks.await

/**
 * Builds a [BackendClient] from outside an Activity.
 *
 * The push service and the notification action receiver both need to talk to the
 * backend, and neither has a [com.onlyme.call.auth.GoogleAuth] instance. Signing
 * in needs an Activity for UI, but simply reading the current ID token does not,
 * so that part is factored out here.
 */
object Backend {

    const val DEFAULT_URL = "wss://onlyme-manav.duckdns.org"
    private const val PREFS = "onlyme-dev"
    private const val KEY_URL = "url"

    fun serverUrl(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_URL, null)
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_URL

    fun clientFor(context: Context): BackendClient =
        BackendClient(
            baseUrl = BackendClient.httpBaseFrom(serverUrl(context)),
            tokenProvider = { idToken() },
        )

    /** Current Firebase ID token, refreshed if expired. */
    suspend fun idToken(): Result<String> {
        val user = FirebaseAuth.getInstance().currentUser
            ?: return Result.failure(IllegalStateException("Not signed in."))
        return try {
            val token = user.getIdToken(false).await().token
                ?: return Result.failure(IllegalStateException("No ID token"))
            Result.success(token)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun isSignedIn(): Boolean = FirebaseAuth.getInstance().currentUser != null
}
