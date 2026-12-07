// OnlyMe backend - entrypoint.
//
// Env wiring and listen() only; all routing and call logic lives in lib/app.mjs
// so it can be tested with an injected token verifier.
//
// Binds to 127.0.0.1 only. Caddy terminates TLS on 443 and reverse-proxies here,
// so this port is never exposed to the internet directly.
//
// Required env (see /etc/onlyme-backend.env on the VM):
//   LIVEKIT_API_KEY, LIVEKIT_API_SECRET   signing creds for LiveKit tokens
//   FIREBASE_PROJECT_ID                   the `aud` of accepted ID tokens
// Optional:
//   ONLYME_WS_URL, ONLYME_TOKEN_TTL, ONLYME_RATE_MAX, ONLYME_USERS_FILE,
//   HOST, PORT

import http from "node:http";
import { createApp } from "./lib/app.mjs";
import { FirebaseTokenVerifier } from "./lib/verify-firebase.mjs";
import { FcmSender } from "./lib/fcm.mjs";
import { UserStore, CallStore, InviteStore } from "./lib/store.mjs";

const PORT = Number(process.env.PORT || 8080);
const HOST = process.env.HOST || "127.0.0.1";

const apiKey = process.env.LIVEKIT_API_KEY;
const apiSecret = process.env.LIVEKIT_API_SECRET;
const projectId = process.env.FIREBASE_PROJECT_ID;
const wsUrl = process.env.ONLYME_WS_URL || "wss://onlyme-manav.duckdns.org";
const usersFile = process.env.ONLYME_USERS_FILE || "/var/lib/onlyme/users.json";
const invitesFile = process.env.ONLYME_INVITES_FILE || "/var/lib/onlyme/invites.json";
const publicBaseUrl = process.env.ONLYME_PUBLIC_URL || "https://onlyme-manav.duckdns.org";
const androidPackage = process.env.ONLYME_ANDROID_PACKAGE || "com.onlyme.call";

// SHA-256 signing-certificate fingerprints, comma-separated. Android will only
// open invite links directly in the app if one of these matches the installed
// build's signature. A release build needs its release fingerprint added here.
const androidCertFingerprints = (process.env.ONLYME_ANDROID_CERT_SHA256 || "")
  .split(",")
  .map((s) => s.trim().toUpperCase())
  .filter((s) => s.length > 0);

// Short by design: a LiveKit token cannot be revoked, so its lifetime is the
// window in which a leaked one is useful. Long enough to start a call and to
// survive a brief reconnect.
const tokenTtlSeconds = Number(process.env.ONLYME_TOKEN_TTL || 900);
const rateMax = Number(process.env.ONLYME_RATE_MAX || 30);

// Fail closed: starting without these would either mint tokens LiveKit rejects,
// or accept ID tokens from any Firebase project.
const missing = [];
if (!apiKey) missing.push("LIVEKIT_API_KEY");
if (!apiSecret) missing.push("LIVEKIT_API_SECRET");
if (!projectId) missing.push("FIREBASE_PROJECT_ID");
if (missing.length > 0) {
  console.error(`FATAL: missing required env: ${missing.join(", ")}`);
  console.error("Refusing to start. See /etc/onlyme-backend.env on the VM.");
  process.exit(1);
}

const users = new UserStore(usersFile);
await users.load();
console.log(`loaded ${users.count()} user(s) from ${usersFile}`);

const invites = new InviteStore(invitesFile);
await invites.load();
console.log(`loaded ${invites.count()} invite(s) from ${invitesFile}`);

if (androidCertFingerprints.length === 0) {
  console.warn(
    "WARNING: ONLYME_ANDROID_CERT_SHA256 unset - /.well-known/assetlinks.json " +
      "will be empty, so Android will NOT open invite links in the app.",
  );
}

// Push is optional: without it the app still works, the callee just has to have
// the app open and poll. Starting without it is therefore a warning, not fatal.
const serviceAccountJson = process.env.FIREBASE_SERVICE_ACCOUNT_JSON || "";
const serviceAccountFile = process.env.FIREBASE_SERVICE_ACCOUNT_FILE || "";
let fcm = null;
if (serviceAccountJson || serviceAccountFile) {
  try {
    fcm = serviceAccountJson
      ? new FcmSender({ serviceAccount: JSON.parse(serviceAccountJson) })
      : await FcmSender.fromFile(serviceAccountFile);
    console.log(`FCM ready for project ${fcm.projectId}`);
    if (fcm.projectId !== projectId) {
      console.warn(
        `WARNING: service account project (${fcm.projectId}) does not match ` +
          `FIREBASE_PROJECT_ID (${projectId}). Pushes will fail.`,
      );
    }
  } catch (e) {
    console.error(`WARNING: FCM disabled - ${e.message}`);
  }
} else {
  console.warn("WARNING: FIREBASE_SERVICE_ACCOUNT_JSON / FIREBASE_SERVICE_ACCOUNT_FILE unset - no ringing, callee must poll");
}

const app = createApp({
  verifier: new FirebaseTokenVerifier(projectId),
  users,
  calls: new CallStore(),
  invites,
  apiKey,
  apiSecret,
  wsUrl,
  publicBaseUrl,
  androidPackage,
  androidCertFingerprints,
  fcm,
  tokenTtlSeconds,
  rateMax,
});

// Expire stale ringing calls, old rate-limit windows, and dead invites.
setInterval(() => {
  app.sweep();
  invites.sweep().catch((e) => console.error(`invite sweep failed: ${e.message}`));
}, 60_000).unref();

http.createServer(app.handler).listen(PORT, HOST, () => {
  console.log(`onlyme-backend listening on http://${HOST}:${PORT}`);
  console.log(`firebase project: ${projectId}`);
  console.log(`livekit url: ${wsUrl}, token ttl ${tokenTtlSeconds}s`);
  console.log(`routes: ${app.routeKeys.join(", ")}`);
  console.log("auth: Firebase ID token required; rooms are server-generated");
});
