// Request routing and call-signalling logic.
//
// Separated from server.mjs so the auth boundary can be tested with an injected
// verifier. server.mjs is only env wiring + listen().
//
// ---------------------------------------------------------------------------
// SECURITY MODEL
// ---------------------------------------------------------------------------
// Every endpoint except /healthz requires a Firebase Auth ID token in
// `Authorization: Bearer <idToken>`. The token is verified against Google's
// public keys and the caller's identity is taken from the verified `sub` claim.
// The request body is NEVER trusted for identity.
//
// Two properties do the heavy lifting:
//
//   1. Clients cannot name rooms. Room names are 128 bits of server-generated
//      randomness, created only by /call/initiate. No endpoint mints a token for
//      an arbitrary room, so an attacker has nothing to ask for even with a
//      valid account.
//
//   2. Tokens are scoped to one call and one participant. The callee's token is
//      issued only by /call/accept, and only when the verified uid matches the
//      call's calleeUid. You cannot accept someone else's call.
//
// This replaces a design where a shared key baked into the APK guarded a /token
// endpoint that minted a token for any room a client named. That key was
// extractable by decompiling the app, and a LiveKit token IS authorization, so
// it allowed silently joining a call in progress.
//
// Remaining known gap: revocation. Firebase ID tokens live ~1 hour and are not
// checked against Google's revocation list, so a disabled account keeps access
// for at most that long.
// ---------------------------------------------------------------------------

import { mintToken, isValidName } from "./mint-token.mjs";
import { TokenError } from "./verify-firebase.mjs";
import { UnregisteredDeviceError } from "./fcm.mjs";
import { CallState, sanitiseName } from "./store.mjs";

const RATE_WINDOW_MS = 60_000;

/** Invite codes are base64url, 22 chars for 16 random bytes. */
const INVITE_CODE_PATTERN = /^[A-Za-z0-9_-]{16,64}$/;

export function createApp({
  verifier,
  users,
  calls,
  invites,
  apiKey,
  apiSecret,
  wsUrl,
  publicBaseUrl = "https://onlyme-manav.duckdns.org",
  androidPackage = "com.onlyme.call",
  androidCertFingerprints = [],
  fcm = null,
  tokenTtlSeconds = 900,
  rateMax = 30,
  logger = console,
  now = () => Date.now(),
}) {
  if (!verifier) throw new Error("verifier is required");
  if (!users || !calls) throw new Error("users and calls stores are required");
  if (!apiKey || !apiSecret) throw new Error("apiKey and apiSecret are required");

  const startedAt = now();
  const hits = new Map();

  function rateLimited(key) {
    const t = now();
    const e = hits.get(key);
    if (!e || t - e.windowStart >= RATE_WINDOW_MS) {
      hits.set(key, { count: 1, windowStart: t });
      return false;
    }
    e.count += 1;
    return e.count > rateMax;
  }

  function sweep() {
    const t = now();
    for (const [k, e] of hits) {
      if (t - e.windowStart >= RATE_WINDOW_MS) hits.delete(k);
    }
    calls.sweep();
  }

  function clientIp(req) {
    const xff = req.headers["x-forwarded-for"];
    if (typeof xff === "string" && xff.length > 0) return xff.split(",")[0].trim();
    return req.socket?.remoteAddress || "unknown";
  }

  function sendJson(res, status, body) {
    const payload = JSON.stringify(body);
    res.writeHead(status, {
      "content-type": "application/json; charset=utf-8",
      "content-length": Buffer.byteLength(payload),
      "cache-control": "no-store",
    });
    res.end(payload);
  }

  function readBody(req, limitBytes = 8192) {
    return new Promise((resolve, reject) => {
      let size = 0;
      const chunks = [];
      req.on("data", (c) => {
        size += c.length;
        if (size > limitBytes) {
          reject(new Error("body too large"));
          req.destroy();
          return;
        }
        chunks.push(c);
      });
      req.on("end", () => resolve(Buffer.concat(chunks).toString("utf8")));
      req.on("error", reject);
    });
  }

  async function jsonBody(req) {
    const raw = await readBody(req);
    if (raw.trim() === "") return {};
    return JSON.parse(raw);
  }

  /**
   * Verifies the bearer token. Returns {uid, claims}, or null after having sent
   * a 401. Reasons are logged but never returned, so probing cannot map out
   * what the verifier dislikes.
   */
  async function authenticate(req, res, ip) {
    const m = /^Bearer\s+(.+)$/i.exec(req.headers.authorization || "");
    if (!m) {
      sendJson(res, 401, { error: "unauthorized", detail: "missing bearer token" });
      return null;
    }
    try {
      return await verifier.verify(m[1]);
    } catch (e) {
      if (e instanceof TokenError) {
        logger.warn(`auth rejected ip=${ip}: ${e.message}`);
        sendJson(res, 401, { error: "unauthorized" });
      } else {
        logger.error(`auth error ip=${ip}: ${e.message}`);
        sendJson(res, 503, { error: "auth_unavailable" });
      }
      return null;
    }
  }

  /** Issues a LiveKit token for one participant of one call. */
  function tokenForCall(call, uid) {
    if (!isValidName(call.room)) {
      // Server-generated, so this is impossible unless create() changed.
      throw new Error(`generated room name is invalid: ${call.room}`);
    }
    return mintToken({
      apiKey,
      apiSecret,
      room: call.room,
      identity: uid,
      ttlSeconds: tokenTtlSeconds,
    });
  }

  const publicUser = (rec) =>
    rec ? { uid: rec.uid, displayName: rec.displayName } : null;

  /**
   * Rings the callee's device.
   *
   * Deliberately carries NO room name and NO LiveKit token: a push payload ends
   * up in logs, notification history, and Google's infrastructure, and anything
   * in it is available to whatever can read those. The callee still has to call
   * /call/accept, authenticated, to receive credentials. The push is a doorbell,
   * not a key.
   *
   * Failure here must never fail the call: the caller is already connected and
   * /call/pending polling still works, so a dead push is a degraded ring rather
   * than a broken call.
   */
  async function ringCallee(call, callerRec) {
    if (!fcm) {
      logger.warn(`call ${call.callId}: FCM not configured, callee must poll`);
      return { pushed: false, reason: "fcm_not_configured" };
    }
    const callee = users.get(call.calleeUid);
    if (!callee?.fcmToken) {
      logger.warn(`call ${call.callId}: callee has no device token, must poll`);
      return { pushed: false, reason: "no_device_token" };
    }

    try {
      await fcm.send(callee.fcmToken, {
        type: "incoming_call",
        callId: call.callId,
        fromUid: call.callerUid,
        fromName: callerRec?.displayName ?? "",
      });
      logger.log(`call ${call.callId}: pushed to ${call.calleeUid}`);
      return { pushed: true };
    } catch (e) {
      if (e instanceof UnregisteredDeviceError) {
        // The device is gone. Keep the user but drop the dead token so we stop
        // trying, and so /call/initiate can report honestly next time.
        logger.warn(`call ${call.callId}: stale device token for ${call.calleeUid}, clearing`);
        await users.upsert(call.calleeUid, { fcmToken: null, clearFcmToken: true });
        return { pushed: false, reason: "device_unregistered" };
      }
      logger.error(`call ${call.callId}: push failed: ${e.message}`);
      return { pushed: false, reason: "push_failed" };
    }
  }

  const callPayload = (call, uid) => {
    const { token, ttlSeconds } = tokenForCall(call, uid);
    return {
      callId: call.callId,
      state: call.state,
      room: call.room,
      token,
      url: wsUrl,
      ttlSeconds,
    };
  };

  /** Tells the callee's device to stop ringing. Best-effort. */
  async function pushCancel(call) {
    if (!fcm) return;
    const callee = users.get(call.calleeUid);
    if (!callee?.fcmToken) return;
    try {
      await fcm.send(callee.fcmToken, {
        type: "call_cancelled",
        callId: call.callId,
      });
      logger.log(`call ${call.callId}: cancel pushed to ${call.calleeUid}`);
    } catch (e) {
      // Nothing to do: the ring will time out on its own.
      logger.warn(`call ${call.callId}: cancel push failed: ${e.message}`);
    }
  }

  function sendHtml(res, status, html) {
    res.writeHead(status, {
      "content-type": "text/html; charset=utf-8",
      "content-length": Buffer.byteLength(html),
      "cache-control": "no-store",
    });
    res.end(html);
  }

  const escapeHtml = (s) =>
    String(s).replace(/[&<>"']/g, (c) => ({
      "&": "&amp;",
      "<": "&lt;",
      ">": "&gt;",
      '"': "&quot;",
      "'": "&#39;",
    })[c]);

  /**
   * Landing page for an invite link opened in a browser.
   *
   * On a phone with the app installed and the link verified, Android opens the
   * app directly and this is never seen. It exists for everyone else: desktop
   * browsers, and phones without the app.
   *
   * Deliberately minimal about the inviter - it names them (that is the point of
   * an invite) but exposes no uid, so a scraped code reveals nothing reusable.
   */
  function inviteLandingPage(code) {
    const invite = invites?.get(code) ?? null;
    let state = "valid";
    let inviterName = null;

    if (!invite) {
      state = "unknown";
    } else if (invites.isExpired(invite)) {
      state = "expired";
    } else if (invite.acceptedBy) {
      state = "used";
    } else {
      inviterName = users.get(invite.inviterUid)?.displayName ?? null;
    }

    const heading = {
      valid: inviterName
        ? `${escapeHtml(inviterName)} invited you to OnlyMe`
        : "You have been invited to OnlyMe",
      unknown: "This invite link is not valid",
      expired: "This invite link has expired",
      used: "This invite link has already been used",
    }[state];

    const body = {
      valid:
        "OnlyMe is a voice calling app that removes background noise on your " +
        "device before it is ever sent. Open this link on an Android phone with " +
        "OnlyMe installed to accept.",
      unknown: "Ask whoever sent it to share a new one.",
      expired: "Invite links last 7 days. Ask for a fresh one.",
      used: "Each link works once. Ask for a new one.",
    }[state];

    return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>OnlyMe invite</title>
<style>
  :root { color-scheme: light dark; }
  body { margin:0; min-height:100vh; display:grid; place-items:center;
         background:#0B0F19; color:#f9f9ff;
         font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif; }
  main { max-width:26rem; padding:2rem; text-align:center; }
  .dot { width:56px; height:56px; margin:0 auto 1.5rem; border-radius:50%;
         background:#6366f1; box-shadow:0 0 24px rgba(99,102,241,.45); }
  h1 { font-size:1.5rem; line-height:1.3; margin:0 0 .75rem; }
  p { color:#c7c4d7; line-height:1.6; margin:0 0 1.5rem; }
  code { background:rgba(255,255,255,.07); padding:.2rem .45rem; border-radius:6px;
         font-size:.85rem; color:#9ca3af; }
</style>
</head>
<body>
<main>
  <div class="dot"></div>
  <h1>${heading}</h1>
  <p>${body}</p>
  ${state === "valid" ? `<p><code>${escapeHtml(code)}</code></p>` : ""}
</main>
</body>
</html>`;
  }

  /**
   * Digital Asset Links, served at /.well-known/assetlinks.json.
   *
   * This is what lets Android VERIFY the invite link belongs to this app, so
   * tapping it opens OnlyMe directly instead of showing a "open with" chooser or
   * a browser. Without a matching signing-certificate fingerprint here,
   * autoVerify silently fails and links fall back to the browser.
   */
  function assetLinks() {
    return [
      {
        relation: ["delegate_permission/common.handle_all_urls"],
        target: {
          namespace: "android_app",
          package_name: androidPackage,
          sha256_cert_fingerprints: androidCertFingerprints,
        },
      },
    ];
  }

  const routes = {
    // --- Invites ----------------------------------------------------------
    // Creates a shareable link. The code is the credential: whoever opens it
    // becomes a mutual contact of the inviter, so it is 128 bits of randomness,
    // expires, and is single-use.
    "POST /invite": async (req, res, auth) => {
      if (!invites) return sendJson(res, 501, { error: "invites_unavailable" });
      if (!users.has(auth.uid)) {
        return sendJson(res, 409, {
          error: "not_registered",
          detail: "call /register first",
        });
      }
      const invite = await invites.create({ inviterUid: auth.uid });
      const inviter = users.get(auth.uid);
      logger.log(`invite ${invite.code.slice(0, 6)}... created by ${auth.uid}`);
      return sendJson(res, 200, {
        code: invite.code,
        url: `${publicBaseUrl}/i/${invite.code}`,
        expiresAt: invite.expiresAt,
        // Handy for prefilling the share message.
        inviterName: inviter?.displayName ?? null,
      });
    },

    // Consumes an invite and links both users as contacts.
    "POST /invite/accept": async (req, res, auth) => {
      if (!invites) return sendJson(res, 501, { error: "invites_unavailable" });
      let body;
      try {
        body = await jsonBody(req);
      } catch {
        return sendJson(res, 400, { error: "invalid_json" });
      }
      const code = typeof body.code === "string" ? body.code.trim() : "";
      if (!INVITE_CODE_PATTERN.test(code)) {
        return sendJson(res, 400, { error: "invalid_code" });
      }
      if (!users.has(auth.uid)) {
        return sendJson(res, 409, {
          error: "not_registered",
          detail: "call /register first",
        });
      }

      const invite = invites.get(code);
      // Same response for "no such code" and a malformed one, so codes cannot be
      // probed for existence.
      if (!invite) {
        logger.warn(`invite accept failed uid=${auth.uid}: unknown code`);
        return sendJson(res, 404, { error: "invalid_code" });
      }
      if (invites.isExpired(invite)) {
        return sendJson(res, 410, { error: "invite_expired" });
      }
      if (invite.inviterUid === auth.uid) {
        return sendJson(res, 400, { error: "cannot_accept_own_invite" });
      }
      // Single-use, but idempotent for the person who already used it: tapping
      // the same link twice should not look like an error.
      if (invite.acceptedBy && invite.acceptedBy !== auth.uid) {
        logger.warn(`invite ${code.slice(0, 6)}... reuse attempt by ${auth.uid}`);
        return sendJson(res, 409, { error: "invite_already_used" });
      }
      if (!users.has(invite.inviterUid)) {
        return sendJson(res, 410, { error: "inviter_unavailable" });
      }

      const { created } = await users.linkMutual(auth.uid, invite.inviterUid);
      if (!invite.acceptedBy) await invites.markAccepted(code, auth.uid);

      const inviter = users.get(invite.inviterUid);
      logger.log(
        `invite ${code.slice(0, 6)}... accepted by ${auth.uid} -> linked with ` +
          `${invite.inviterUid} (new=${created})`,
      );
      return sendJson(res, 200, {
        created,
        contact: {
          uid: inviter.uid,
          displayName: inviter.displayName ?? null,
          alias: users.get(auth.uid)?.contacts?.[inviter.uid]?.alias ?? null,
        },
      });
    },

    // --- Contacts ---------------------------------------------------------
    "GET /contacts": async (req, res, auth) =>
      sendJson(res, 200, { contacts: users.listContacts(auth.uid) }),

    // Renames one of your own contacts. Never touches the other person's list.
    "POST /contacts/rename": async (req, res, auth) => {
      let body;
      try {
        body = await jsonBody(req);
      } catch {
        return sendJson(res, 400, { error: "invalid_json" });
      }
      const uid = typeof body.uid === "string" ? body.uid.trim() : "";
      const alias = sanitiseName(body.alias);
      if (!uid) return sendJson(res, 400, { error: "invalid_request" });
      if (!users.isContact(auth.uid, uid)) {
        return sendJson(res, 404, { error: "not_a_contact" });
      }
      await users.setAlias(auth.uid, uid, alias);
      return sendJson(res, 200, { uid, alias });
    },

    // One-sided on purpose: removing someone should not delete you from theirs.
    "POST /contacts/remove": async (req, res, auth) => {
      let body;
      try {
        body = await jsonBody(req);
      } catch {
        return sendJson(res, 400, { error: "invalid_json" });
      }
      const uid = typeof body.uid === "string" ? body.uid.trim() : "";
      const removed = await users.removeContact(auth.uid, uid);
      if (!removed) return sendJson(res, 404, { error: "not_a_contact" });
      return sendJson(res, 200, { removed: true, uid });
    },

    // Records the signed-in user so they can be called, and stores their FCM
    // token for ringing. Identity comes from the verified token, so a user can
    // only ever register themselves.
    "POST /register": async (req, res, auth) => {
      let body;
      try {
        body = await jsonBody(req);
      } catch {
        return sendJson(res, 400, { error: "invalid_json" });
      }
      const displayName =
        typeof body.displayName === "string" ? body.displayName.trim().slice(0, 64) : null;
      const fcmToken =
        typeof body.fcmToken === "string" ? body.fcmToken.trim().slice(0, 512) : null;

      const rec = await users.upsert(auth.uid, { displayName, fcmToken });
      logger.log(`registered uid=${auth.uid} name=${rec.displayName ?? "-"}`);
      return sendJson(res, 200, { user: publicUser(rec) });
    },

    // Lets a client confirm auth works and see the uid others need to call it.
    "GET /me": async (req, res, auth) => {
      const rec = users.get(auth.uid);
      return sendJson(res, 200, {
        uid: auth.uid,
        registered: rec !== null,
        user: publicUser(rec),
        email: auth.claims?.email ?? null,
      });
    },

    // Creates a call. The SERVER picks the room name; the client cannot.
    "POST /call/initiate": async (req, res, auth) => {
      let body;
      try {
        body = await jsonBody(req);
      } catch {
        return sendJson(res, 400, { error: "invalid_json" });
      }
      const toUid = typeof body.toUid === "string" ? body.toUid.trim() : "";
      if (!toUid) {
        return sendJson(res, 400, { error: "invalid_request", detail: "toUid required" });
      }
      if (toUid === auth.uid) {
        return sendJson(res, 400, {
          error: "invalid_request",
          detail: "cannot call yourself",
        });
      }
      if (!users.has(toUid)) {
        // Deliberately vague: do not confirm which uids exist.
        return sendJson(res, 404, { error: "callee_unavailable" });
      }
      // You may only call someone you are paired with. Without this, a leaked
      // uid is enough to cold-call a stranger; pairing via invite is the consent
      // step. Same 404 shape as an unknown uid so membership can't be probed.
      if (!users.isContact(auth.uid, toUid)) {
        logger.warn(`call refused: ${auth.uid} is not a contact of ${toUid}`);
        return sendJson(res, 404, { error: "callee_unavailable" });
      }

      const call = calls.create({ callerUid: auth.uid, calleeUid: toUid });
      logger.log(`call ${call.callId} initiated by ${auth.uid} -> ${toUid}`);

      // Ring the callee. Awaited so the caller learns whether the other phone
      // was actually notified, but a failure does not fail the call.
      const ring = await ringCallee(call, users.get(auth.uid));

      return sendJson(res, 200, { ...callPayload(call, auth.uid), ...ring });
    },

    // Incoming calls for the authenticated user. Deliberately returns NO token
    // and NO room name - those come only from /call/accept, so merely listing
    // your calls never hands out the means to join one.
    "GET /call/pending": async (req, res, auth) => {
      const pending = calls.pendingFor(auth.uid).map((c) => ({
        callId: c.callId,
        from: publicUser(users.get(c.callerUid)) ?? {
          uid: c.callerUid,
          displayName: null,
        },
        createdAt: c.createdAt,
      }));
      return sendJson(res, 200, { calls: pending });
    },

    // Issues the callee's token. The only way a callee learns the room name.
    "POST /call/accept": async (req, res, auth) => {
      let body;
      try {
        body = await jsonBody(req);
      } catch {
        return sendJson(res, 400, { error: "invalid_json" });
      }
      const call = calls.get(typeof body.callId === "string" ? body.callId : "");
      // Same response for "no such call" and "not yours", so callIds cannot be
      // probed for existence.
      if (!call || call.calleeUid !== auth.uid) {
        logger.warn(`accept denied uid=${auth.uid} callId=${body.callId}`);
        return sendJson(res, 404, { error: "no_such_call" });
      }
      if (call.state !== CallState.RINGING) {
        return sendJson(res, 409, { error: "call_not_ringing", state: call.state });
      }
      calls.transition(call, CallState.ACTIVE);
      logger.log(`call ${call.callId} accepted by ${auth.uid}`);
      return sendJson(res, 200, callPayload(call, auth.uid));
    },

    "POST /call/decline": async (req, res, auth) => {
      let body;
      try {
        body = await jsonBody(req);
      } catch {
        return sendJson(res, 400, { error: "invalid_json" });
      }
      const call = calls.get(typeof body.callId === "string" ? body.callId : "");
      if (!call || call.calleeUid !== auth.uid) {
        return sendJson(res, 404, { error: "no_such_call" });
      }
      calls.transition(call, CallState.DECLINED);
      logger.log(`call ${call.callId} declined by ${auth.uid}`);
      return sendJson(res, 200, { callId: call.callId, state: call.state });
    },

    // Either party may end a call they are on.
    "POST /call/end": async (req, res, auth) => {
      let body;
      try {
        body = await jsonBody(req);
      } catch {
        return sendJson(res, 400, { error: "invalid_json" });
      }
      const call = calls.get(typeof body.callId === "string" ? body.callId : "");
      if (!call || !calls.isParticipant(call, auth.uid)) {
        return sendJson(res, 404, { error: "no_such_call" });
      }
      const wasRinging = call.state === CallState.RINGING;
      calls.transition(call, CallState.ENDED);
      logger.log(`call ${call.callId} ended by ${auth.uid}`);

      // If the caller gives up while it is still ringing, tell the callee's
      // device to stop. Without this the callee keeps ringing for a call that
      // no longer exists, and answering it just fails.
      if (wasRinging && auth.uid === call.callerUid) {
        await pushCancel(call);
      }
      return sendJson(res, 200, { callId: call.callId, state: call.state });
    },

    // Lets the caller see whether the callee accepted or declined.
    "GET /call/status": async (req, res, auth, url) => {
      const call = calls.get(url.searchParams.get("callId") || "");
      if (!call || !calls.isParticipant(call, auth.uid)) {
        return sendJson(res, 404, { error: "no_such_call" });
      }
      return sendJson(res, 200, { callId: call.callId, state: call.state });
    },
  };

  async function handler(req, res) {
    const ip = clientIp(req);
    const url = new URL(req.url || "/", "http://localhost");
    const key = `${req.method} ${url.pathname}`;

    try {
      // Unauthenticated: proves the service is alive without revealing anything
      // that identifies a user.
      if (key === "GET /healthz") {
        return sendJson(res, 200, {
          ok: true,
          uptimeSeconds: Math.floor((now() - startedAt) / 1000),
          users: users.count(),
          calls: calls.count(),
          invites: invites?.count() ?? 0,
        });
      }

      // Public: lets Android verify that invite links belong to this app.
      if (key === "GET /.well-known/assetlinks.json") {
        const payload = JSON.stringify(assetLinks());
        res.writeHead(200, {
          "content-type": "application/json; charset=utf-8",
          "content-length": Buffer.byteLength(payload),
          // Android re-checks periodically; a short cache is fine.
          "cache-control": "public, max-age=300",
        });
        return res.end(payload);
      }

      // Public: an invite link opened in a browser rather than the app.
      if (req.method === "GET" && url.pathname.startsWith("/i/")) {
        const code = url.pathname.slice(3);
        return sendHtml(res, 200, inviteLandingPage(code));
      }

      const route = routes[key];
      if (!route) return sendJson(res, 404, { error: "not_found" });

      // Cheap IP limit before signature verification, so an unauthenticated
      // flood cannot make us burn CPU on RSA checks.
      if (rateLimited(`ip:${ip}`)) {
        return sendJson(res, 429, { error: "rate_limited", retryAfterSeconds: 60 });
      }

      const auth = await authenticate(req, res, ip);
      if (!auth) return; // 401 already sent

      // Per-user limit: survives IP rotation and gives an account something to lose.
      if (rateLimited(`uid:${auth.uid}`)) {
        return sendJson(res, 429, { error: "rate_limited", retryAfterSeconds: 60 });
      }

      return await route(req, res, auth, url);
    } catch (e) {
      logger.error(`unhandled ${key} ip=${ip}: ${e.stack || e.message}`);
      if (!res.headersSent) sendJson(res, 500, { error: "internal_error" });
    }
  }

  return { handler, sweep, routeKeys: Object.keys(routes) };
}
