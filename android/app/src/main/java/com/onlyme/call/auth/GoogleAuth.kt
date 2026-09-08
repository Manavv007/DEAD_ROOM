package com.onlyme.call.auth

import android.content.Context
import android.util.Log
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import com.google.android.libraries.identity.googleid.GetGoogleIdOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import kotlinx.coroutines.tasks.await

/**
 * Google sign-in, turned into a Firebase session.
 *
 * WHY THIS EXISTS
 * ---------------
 * The backend must be able to trust who is calling it. Previously it could not:
 * the app sent an identity string in the request body, guarded only by a key
 * baked into the APK, so anyone who decompiled the app could claim to be any
 * user. Now the app proves identity with a Firebase ID token - a short-lived
 * RS256 JWT that only Google can mint, and only after a real sign-in. The
 * backend verifies it against Google's public keys and reads the user's uid
 * from the verified claims.
 *
 * Uses Credential Manager rather than the old GoogleSignInClient API, which is
 * deprecated.
 *
 * Requires the app's signing-certificate SHA-1 to be registered on the Firebase
 * project. Without it, sign-in fails at runtime even though everything compiles.
 */
class GoogleAuth(private val context: Context, private val webClientId: String) {

    private val auth: FirebaseAuth = FirebaseAuth.getInstance()
    private val credentialManager = CredentialManager.create(context)

    val currentUid: String? get() = auth.currentUser?.uid
    val currentName: String? get() = auth.currentUser?.displayName
    val currentEmail: String? get() = auth.currentUser?.email
    val isSignedIn: Boolean get() = auth.currentUser != null

    /**
     * Shows the system account picker and signs in to Firebase.
     *
     * Must be called with an Activity context - Credential Manager needs one to
     * present UI.
     */
    suspend fun signIn(activityContext: Context): Result<String> {
        val option = GetGoogleIdOption.Builder()
            // false => offer any Google account on the device, not only ones
            // already authorised for this app. Otherwise a first-time user is
            // shown an empty picker and thinks sign-in is broken.
            .setFilterByAuthorizedAccounts(false)
            .setServerClientId(webClientId)
            .build()

        val request = GetCredentialRequest.Builder()
            .addCredentialOption(option)
            .build()

        return try {
            val result = credentialManager.getCredential(activityContext, request)
            val credential = result.credential

            if (credential !is CustomCredential ||
                credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL
            ) {
                return Result.failure(
                    IllegalStateException("Unexpected credential type: ${credential.type}"),
                )
            }

            val googleCredential = GoogleIdTokenCredential.createFrom(credential.data)
            val firebaseCredential =
                GoogleAuthProvider.getCredential(googleCredential.idToken, null)
            val authResult = auth.signInWithCredential(firebaseCredential).await()

            val uid = authResult.user?.uid
                ?: return Result.failure(IllegalStateException("Firebase returned no user"))
            Log.i(TAG, "signed in as $uid")
            Result.success(uid)
        } catch (e: GetCredentialCancellationException) {
            Result.failure(IllegalStateException("Sign-in cancelled."))
        } catch (e: NoCredentialException) {
            // Usually means no Google account on the device, or Play Services is
            // missing/outdated.
            Result.failure(
                IllegalStateException(
                    "No Google account available on this device. Add one in Settings, " +
                        "then try again.",
                ),
            )
        } catch (e: GetCredentialException) {
            Log.w(TAG, "credential error", e)
            Result.failure(IllegalStateException(explainCredentialError(e)))
        } catch (e: Exception) {
            Log.w(TAG, "sign-in failed", e)
            Result.failure(e)
        }
    }

    /**
     * Returns a currently-valid Firebase ID token, refreshing it if it has
     * expired. These last about an hour, so this is called before each request
     * rather than cached by us.
     */
    suspend fun idToken(): Result<String> {
        val user = auth.currentUser
            ?: return Result.failure(IllegalStateException("Not signed in."))
        return try {
            val token = user.getIdToken(false).await().token
                ?: return Result.failure(IllegalStateException("Firebase returned no ID token"))
            Result.success(token)
        } catch (e: Exception) {
            Log.w(TAG, "could not get ID token", e)
            Result.failure(e)
        }
    }

    fun signOut() {
        auth.signOut()
    }

    /** Credential Manager errors are opaque; map the common ones to advice. */
    private fun explainCredentialError(e: GetCredentialException): String {
        val msg = e.message ?: e.type
        return when {
            msg.contains("10:", ignoreCase = true) ||
                msg.contains("DEVELOPER_ERROR", ignoreCase = true) ->
                "Sign-in rejected by Google (developer error). The app's SHA-1 " +
                    "fingerprint is probably not registered on the Firebase project."
            msg.contains("network", ignoreCase = true) ->
                "Network error during sign-in. Check the connection."
            else -> "Sign-in failed: $msg"
        }
    }

    private companion object {
        const val TAG = "GoogleAuth"
    }
}
