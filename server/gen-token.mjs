// Zero-dependency LiveKit access-token generator.
//
// A LiveKit access token is just a JWT (HS256) signed with the server's API
// secret, carrying a `video` grant that says which room the bearer may join.
// Node's built-in crypto is enough, so this needs no npm install.
//
// Usage:
//   LIVEKIT_API_KEY=onlyme \
//   LIVEKIT_API_SECRET=<paste the secret from /etc/livekit.yaml on the VM> \
//   node gen-token.mjs <room> <identity> [hoursValid]
//   node gen-token.mjs call-room-42 alice
//
// For LAN testing against the local --dev server, the devkey/secret defaults
// below are fine. For the deployed VPS (Phase 3 — Azure + Caddy + DuckDNS),
// DO NOT ship the real API secret in this file: read it from your shell
// environment or paste it inline. The deployed secret lives in
// /etc/livekit.yaml on the VM and rotates there, not here.
//
// Keys must match what the server was started with.

import crypto from "node:crypto";

const API_KEY = process.env.LIVEKIT_API_KEY || "devkey";
const API_SECRET = process.env.LIVEKIT_API_SECRET || "secret";

const room = process.argv[2] || "phase05";
const identity = process.argv[3] || "user";
const hours = Number(process.argv[4] || 12);

const b64url = (buf) =>
  Buffer.from(buf)
    .toString("base64")
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");

const now = Math.floor(Date.now() / 1000);

const header = { alg: "HS256", typ: "JWT" };
const payload = {
  iss: API_KEY,          // API key identifies which secret signed this
  sub: identity,         // participant identity
  name: identity,        // display name
  nbf: now,
  exp: now + hours * 3600,
  video: {
    room,
    roomJoin: true,
    canPublish: true,
    canSubscribe: true,
    canPublishData: true,
  },
};

const signingInput = `${b64url(JSON.stringify(header))}.${b64url(
  JSON.stringify(payload)
)}`;

const signature = b64url(
  crypto.createHmac("sha256", API_SECRET).update(signingInput).digest()
);

process.stdout.write(`${signingInput}.${signature}\n`);
