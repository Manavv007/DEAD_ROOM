package com.onlyme.call.net

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Client for the OnlyMe call-signalling backend.
 *
 * Every request carries `Authorization: Bearer <firebase-id-token>`. The backend
 * derives the user's identity from that verified token, so this client never
 * sends an identity of its own - there is deliberately no "who am I" parameter
 * to tamper with.
 *
 * Note what is absent: there is no way to ask for a token for a named room. Room
 * names are generated server-side and only ever returned for a call the signed-in
 * user is actually part of. That is what stops a modified client from joining
 * someone else's call.
 *
 * HttpURLConnection + org.json, both in the platform, to avoid pulling in
 * OkHttp/Retrofit for a handful of small requests.
 */
class BackendClient(
    private val baseUrl: String,
    private val tokenProvider: suspend () -> Result<String>,
) {

    /** Everything needed to join a LiveKit room for one call. */
    data class CallSession(
        val callId: String,
        val state: String,
        val room: String,
        val token: String,
        val url: String,
        val ttlSeconds: Int,
        /** True when the server managed to ring the callee's device. */
        val pushed: Boolean = false,
        /** Why ringing failed, when [pushed] is false. */
        val pushReason: String? = null,
    )

    data class PendingCall(
        val callId: String,
        val fromUid: String,
        val fromName: String?,
        val createdAt: Long,
    )

    data class Me(
        val uid: String,
        val registered: Boolean,
        val displayName: String?,
        val email: String?,
    )

    /** One entry in the user's contact list. */
    data class Contact(
        val uid: String,
        /** Name the owner chose for this contact, if any. */
        val alias: String?,
        /** Name the contact calls themselves. */
        val displayName: String?,
        /** False when they have no push token, so they cannot be rung. */
        val reachable: Boolean,
    ) {
        /** What to show in a list: the owner's name for them wins. */
        val label: String
            get() = alias?.takeIf { it.isNotBlank() }
                ?: displayName?.takeIf { it.isNotBlank() }
                ?: uid.take(8)
    }

    data class Invite(
        val code: String,
        val url: String,
        val expiresAt: Long,
        val inviterName: String?,
    )

    /** Creates a shareable invite link. */
    suspend fun createInvite(): Result<Invite> =
        request("POST", "/invite", JSONObject()).mapCatching { json ->
            Invite(
                code = json.getString("code"),
                url = json.getString("url"),
                expiresAt = json.optLong("expiresAt", 0L),
                inviterName = json.optStringOrNull("inviterName"),
            )
        }

    /**
     * Consumes an invite code, making the inviter and this user mutual contacts.
     * Returns the contact that was added.
     */
    suspend fun acceptInvite(code: String): Result<Contact> =
        request("POST", "/invite/accept", JSONObject().put("code", code))
            .mapCatching { json ->
                val c = json.getJSONObject("contact")
                Contact(
                    uid = c.getString("uid"),
                    alias = c.optStringOrNull("alias"),
                    displayName = c.optStringOrNull("displayName"),
                    reachable = true,
                )
            }

    suspend fun contacts(): Result<List<Contact>> =
        request("GET", "/contacts", null).mapCatching { json ->
            val arr = json.getJSONArray("contacts")
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Contact(
                    uid = o.getString("uid"),
                    alias = o.optStringOrNull("alias"),
                    displayName = o.optStringOrNull("displayName"),
                    reachable = o.optBoolean("reachable", false),
                )
            }
        }

    suspend fun renameContact(uid: String, alias: String?): Result<Unit> =
        request("POST", "/contacts/rename", JSONObject().apply {
            put("uid", uid)
            put("alias", alias ?: JSONObject.NULL)
        }).map { }

    suspend fun removeContact(uid: String): Result<Unit> =
        request("POST", "/contacts/remove", JSONObject().put("uid", uid)).map { }

    /**
     * Registers or updates this user server-side.
     *
     * Fields left null are not sent, and the server keeps the previous value, so
     * updating a display name cannot accidentally wipe the device token (which
     * would silently stop incoming calls from ringing).
     */
    suspend fun register(displayName: String? = null, fcmToken: String? = null): Result<Unit> =
        request("POST", "/register", JSONObject().apply {
            if (displayName != null) put("displayName", displayName)
            if (fcmToken != null) put("fcmToken", fcmToken)
        }).map { }

    suspend fun me(): Result<Me> =
        request("GET", "/me", null).mapCatching { json ->
            Me(
                uid = json.getString("uid"),
                registered = json.optBoolean("registered", false),
                displayName = json.optJSONObject("user")?.optStringOrNull("displayName"),
                email = json.optStringOrNull("email"),
            )
        }

    /** Asks the server to create a call. The server picks the room name. */
    suspend fun initiate(toUid: String): Result<CallSession> =
        request("POST", "/call/initiate", JSONObject().put("toUid", toUid))
            .mapCatching { it.toCallSession() }

    /**
     * Incoming calls for the signed-in user. Deliberately carries no room name
     * or token - accepting is what produces those.
     */
    suspend fun pending(): Result<List<PendingCall>> =
        request("GET", "/call/pending", null).mapCatching { json ->
            val arr = json.getJSONArray("calls")
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val from = o.optJSONObject("from")
                PendingCall(
                    callId = o.getString("callId"),
                    fromUid = from?.optString("uid").orEmpty(),
                    fromName = from?.optStringOrNull("displayName"),
                    createdAt = o.optLong("createdAt", 0L),
                )
            }
        }

    suspend fun accept(callId: String): Result<CallSession> =
        request("POST", "/call/accept", JSONObject().put("callId", callId))
            .mapCatching { it.toCallSession() }

    suspend fun decline(callId: String): Result<String> =
        request("POST", "/call/decline", JSONObject().put("callId", callId))
            .mapCatching { it.getString("state") }

    suspend fun end(callId: String): Result<String> =
        request("POST", "/call/end", JSONObject().put("callId", callId))
            .mapCatching { it.getString("state") }

    suspend fun status(callId: String): Result<String> =
        request("GET", "/call/status?callId=$callId", null)
            .mapCatching { it.getString("state") }

    // ---------------------------------------------------------------------

    private fun JSONObject.toCallSession() = CallSession(
        callId = getString("callId"),
        state = optString("state", "unknown"),
        room = getString("room"),
        token = getString("token"),
        url = optString("url", ""),
        ttlSeconds = optInt("ttlSeconds", 0),
        pushed = optBoolean("pushed", false),
        pushReason = optStringOrNull("reason"),
    )

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (isNull(key)) null else optString(key).ifEmpty { null }

    private suspend fun request(
        method: String,
        path: String,
        body: JSONObject?,
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        // A fresh ID token per request: they expire after ~1 hour and the SDK
        // refreshes transparently, so this avoids handling expiry ourselves.
        val token = tokenProvider().getOrElse { return@withContext Result.failure(it) }

        var conn: HttpURLConnection? = null
        try {
            conn = (URL("${baseUrl.trimEnd('/')}$path").openConnection() as HttpURLConnection)
                .apply {
                    requestMethod = method
                    connectTimeout = 15_000
                    readTimeout = 15_000
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Accept", "application/json")
                    if (body != null) {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    }
                }
            body?.let { b ->
                conn.outputStream.use { it.write(b.toString().toByteArray(Charsets.UTF_8)) }
            }

            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }
                .orEmpty()

            if (code !in 200..299) {
                Result.failure(IOException(explain(code, text)))
            } else {
                Result.success(if (text.isBlank()) JSONObject() else JSONObject(text))
            }
        } catch (e: Exception) {
            Log.w(TAG, "$method $path failed", e)
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    /** Turns HTTP failures into something a user can act on. */
    private fun explain(code: Int, body: String): String {
        val error = runCatching { JSONObject(body).optString("error") }.getOrNull().orEmpty()
        return when {
            code == 401 -> "Sign-in expired or rejected. Sign in again."
            error == "callee_unavailable" ->
                "You can only call people in your contacts. Share an invite link first."
            error == "no_such_call" -> "That call no longer exists, or it is not yours."
            error == "invalid_code" -> "That invite link is not valid."
            error == "invite_expired" -> "That invite link has expired. Ask for a new one."
            error == "invite_already_used" ->
                "That invite link has already been used by someone else."
            error == "cannot_accept_own_invite" -> "That is your own invite link."
            error == "not_registered" -> "Sign in finished but registration did not. Retry."
            error == "not_a_contact" -> "They are not in your contacts."
            code == 409 -> "That call was already answered or is no longer ringing."
            code == 429 -> "Too many requests. Wait a minute and try again."
            code == 400 -> "Server rejected the request: $body"
            else -> "Request failed (HTTP $code): $body"
        }
    }

    companion object {
        private const val TAG = "BackendClient"

        /**
         * Derives the HTTPS API base from the LiveKit websocket URL, so one
         * setting drives both (`wss://host` -> `https://host`).
         */
        fun httpBaseFrom(wsUrl: String): String {
            val t = wsUrl.trim().trimEnd('/')
            return when {
                t.startsWith("wss://", true) -> "https://" + t.substring(6)
                t.startsWith("ws://", true) -> "http://" + t.substring(5)
                t.startsWith("http://", true) || t.startsWith("https://", true) -> t
                else -> "https://$t"
            }
        }
    }
}
