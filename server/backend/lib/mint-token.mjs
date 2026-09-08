// Shared LiveKit access-token minting.
//
// A LiveKit access token is just an HS256 JWT signed with the server's API
// secret, carrying a `video` grant naming the room the bearer may join. Node's
// built-in crypto covers this, so there are no dependencies and nothing to
// npm install on the VM.
//
// This module is used by BOTH:
//   - server/gen-token.mjs        (CLI, for manual/dev token minting)
//   - server/backend/server.mjs   (the deployed /token endpoint)
//
// so there is exactly one implementation of the grant shape. When accounts and
// FCM land, /call/initiate will call mintToken() twice (caller + callee) rather
// than reimplementing any of this.
//
// SECURITY: the API secret must never reach the Android app. Only this
// server-side code sees it. A LiveKit token IS authorization - possession of a
// valid token for a room is enough to join and listen to it.

import crypto from "node:crypto";

const b64url = (buf) =>
  Buffer.from(buf)
    .toString("base64")
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");

/**
 * Room and identity names are echoed into a signed grant, so keep them to a
 * conservative charset. This also stops anything odd reaching LiveKit's room
 * routing, and keeps room names safe to log.
 */
export const NAME_PATTERN = /^[A-Za-z0-9_-]{1,64}$/;

export function isValidName(value) {
  return typeof value === "string" && NAME_PATTERN.test(value);
}

/**
 * Mints a LiveKit access token.
 *
 * @param {object} opts
 * @param {string} opts.apiKey     LiveKit API key (the `iss` claim)
 * @param {string} opts.apiSecret  LiveKit API secret (HS256 signing key)
 * @param {string} opts.room       Room to grant access to
 * @param {string} opts.identity   Participant identity (must be unique in room)
 * @param {number} [opts.ttlSeconds=3600] Lifetime. Keep short - a leaked token
 *                 is valid until it expires and cannot be revoked.
 * @returns {{ token: string, expiresAt: number, ttlSeconds: number }}
 */
export function mintToken({ apiKey, apiSecret, room, identity, ttlSeconds = 3600 }) {
  if (!apiKey || !apiSecret) {
    throw new Error("apiKey and apiSecret are required");
  }
  if (!isValidName(room)) {
    throw new Error(`invalid room name: ${JSON.stringify(room)}`);
  }
  if (!isValidName(identity)) {
    throw new Error(`invalid identity: ${JSON.stringify(identity)}`);
  }
  if (!Number.isFinite(ttlSeconds) || ttlSeconds <= 0) {
    throw new Error("ttlSeconds must be a positive number");
  }

  const now = Math.floor(Date.now() / 1000);
  const exp = now + Math.floor(ttlSeconds);

  const header = { alg: "HS256", typ: "JWT" };
  const payload = {
    iss: apiKey, // identifies which secret signed this
    sub: identity,
    name: identity,
    nbf: now,
    exp,
    video: {
      room,
      roomJoin: true,
      canPublish: true,
      canSubscribe: true,
      canPublishData: true,
    },
  };

  const signingInput = `${b64url(JSON.stringify(header))}.${b64url(
    JSON.stringify(payload),
  )}`;

  const signature = b64url(
    crypto.createHmac("sha256", apiSecret).update(signingInput).digest(),
  );

  return { token: `${signingInput}.${signature}`, expiresAt: exp, ttlSeconds };
}
