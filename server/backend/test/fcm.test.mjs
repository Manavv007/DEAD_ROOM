// Tests for the FCM sender and the push side of call signalling.
//
// Run:  node server/backend/test/fcm.test.mjs
//
// No network: a stub fetch stands in for Google's token endpoint and FCM, so the
// OAuth2 JWT assertion and the message body can be inspected directly.
//
// The security-relevant assertion here is that a push carries NO room name and
// NO LiveKit token. Push payloads pass through Google, land in notification
// history, and show up in logs, so anything in them should be assumed readable.
// The push is a doorbell; /call/accept is the key.

import crypto from "node:crypto";
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import http from "node:http";
import { FcmSender, UnregisteredDeviceError } from "../lib/fcm.mjs";
import { createApp } from "../lib/app.mjs";
import { TokenError } from "../lib/verify-firebase.mjs";
import { UserStore, CallStore } from "../lib/store.mjs";

const { privateKey } = crypto.generateKeyPairSync("rsa", { modulusLength: 2048 });

const SERVICE_ACCOUNT = {
  type: "service_account",
  project_id: "onlyme-76f46",
  client_email: "test-sa@onlyme-76f46.iam.gserviceaccount.com",
  private_key: privateKey.export({ type: "pkcs8", format: "pem" }),
};

const b64urlDecode = (s) => {
  const p = s.replace(/-/g, "+").replace(/_/g, "/");
  return Buffer.from(p + "=".repeat((4 - (p.length % 4)) % 4), "base64").toString("utf8");
};

/**
 * Fake Google. Records what was sent and can be told to fail.
 */
function makeFakeGoogle({ sendStatus = 200, sendBody = '{"name":"projects/x/messages/1"}' } = {}) {
  const calls = { tokenRequests: [], sends: [] };
  const fetchImpl = async (url, opts) => {
    if (url === "https://oauth2.googleapis.com/token") {
      const params = new URLSearchParams(opts.body);
      calls.tokenRequests.push({
        grantType: params.get("grant_type"),
        assertion: params.get("assertion"),
      });
      return {
        ok: true,
        status: 200,
        async text() {
          return JSON.stringify({ access_token: "fake-access-token", expires_in: 3600 });
        },
      };
    }
    if (url.startsWith("https://fcm.googleapis.com/")) {
      calls.sends.push({
        url,
        auth: opts.headers.authorization,
        body: JSON.parse(opts.body),
      });
      return {
        ok: sendStatus >= 200 && sendStatus < 300,
        status: sendStatus,
        async text() {
          return sendBody;
        },
      };
    }
    throw new Error(`unexpected fetch to ${url}`);
  };
  return { fetchImpl, calls };
}

let passed = 0;
let failed = 0;

async function ok(name, fn) {
  try {
    await fn();
    console.log(`  PASS  ${name}`);
    passed++;
  } catch (e) {
    console.error(`  FAIL  ${name}\n        ${e.message}`);
    failed++;
  }
}

console.log("\nFCM sender and push signalling\n");

await ok("signs a correct OAuth2 JWT assertion for the token exchange", async () => {
  const { fetchImpl, calls } = makeFakeGoogle();
  const fcm = new FcmSender({ serviceAccount: SERVICE_ACCOUNT, fetchImpl });
  await fcm.send("device-token-1", { type: "incoming_call" });

  assert.equal(calls.tokenRequests.length, 1);
  const req = calls.tokenRequests[0];
  assert.equal(req.grantType, "urn:ietf:params:oauth:grant-type:jwt-bearer");

  const [h, c, sig] = req.assertion.split(".");
  const header = JSON.parse(b64urlDecode(h));
  const claims = JSON.parse(b64urlDecode(c));
  assert.equal(header.alg, "RS256");
  assert.equal(claims.iss, SERVICE_ACCOUNT.client_email);
  assert.equal(claims.aud, "https://oauth2.googleapis.com/token");
  assert.equal(claims.scope, "https://www.googleapis.com/auth/firebase.messaging");
  assert.ok(claims.exp > claims.iat, "exp must be after iat");
  assert.ok(sig.length > 0, "assertion must be signed");
});

await ok("sends a high-priority data-only message to the right project", async () => {
  const { fetchImpl, calls } = makeFakeGoogle();
  const fcm = new FcmSender({ serviceAccount: SERVICE_ACCOUNT, fetchImpl });
  await fcm.send("device-token-1", { type: "incoming_call", callId: "abc" });

  assert.equal(calls.sends.length, 1);
  const sent = calls.sends[0];
  assert.equal(
    sent.url,
    "https://fcm.googleapis.com/v1/projects/onlyme-76f46/messages:send",
  );
  assert.equal(sent.auth, "Bearer fake-access-token");
  assert.equal(sent.body.message.token, "device-token-1");
  assert.equal(sent.body.message.android.priority, "high");
  // Data-only: a `notification` block would be drawn by the OS and never reach
  // the app's code, so it could not ring with caller details.
  assert.equal(sent.body.message.notification, undefined);
  assert.equal(sent.body.message.data.callId, "abc");
});

await ok("coerces data values to strings (FCM rejects non-strings)", async () => {
  const { fetchImpl, calls } = makeFakeGoogle();
  const fcm = new FcmSender({ serviceAccount: SERVICE_ACCOUNT, fetchImpl });
  await fcm.send("device-token-1", { count: 5, flag: true });
  const data = calls.sends[0].body.message.data;
  assert.equal(data.count, "5");
  assert.equal(data.flag, "true");
});

await ok("reuses the access token instead of re-minting per send", async () => {
  const { fetchImpl, calls } = makeFakeGoogle();
  const fcm = new FcmSender({ serviceAccount: SERVICE_ACCOUNT, fetchImpl });
  await fcm.send("d1", { type: "a" });
  await fcm.send("d2", { type: "b" });
  await fcm.send("d3", { type: "c" });
  assert.equal(calls.tokenRequests.length, 1, "should mint one token for three sends");
  assert.equal(calls.sends.length, 3);
});

await ok("raises UnregisteredDeviceError for a dead device token", async () => {
  const { fetchImpl } = makeFakeGoogle({
    sendStatus: 404,
    sendBody: '{"error":{"status":"NOT_FOUND","message":"UNREGISTERED"}}',
  });
  const fcm = new FcmSender({ serviceAccount: SERVICE_ACCOUNT, fetchImpl });
  await assert.rejects(
    () => fcm.send("dead-token", { type: "incoming_call" }),
    UnregisteredDeviceError,
  );
});

await ok("rejects a service account missing required fields", async () => {
  assert.throws(
    () => new FcmSender({ serviceAccount: { project_id: "x" } }),
    /client_email/,
  );
});

// --- Integration with the call flow -------------------------------------

const stubVerifier = {
  async verify(token) {
    if (typeof token !== "string" || !token.startsWith("valid:")) {
      throw new TokenError("stub: bad token");
    }
    const uid = token.slice(6);
    return { uid, claims: { sub: uid } };
  },
};
const quiet = { log() {}, warn() {}, error() {} };

async function withApp(fcm, fn) {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "onlyme-fcm-"));
  const users = new UserStore(path.join(dir, "users.json"));
  await users.load();

  // Test sugar: these tests are about push, not pairing, so every registered
  // user becomes a mutual contact of every other. The "you can only call a
  // contact" rule is covered explicitly in invites.test.mjs.
  const upsert = users.upsert.bind(users);
  users.upsert = async (uid, opts) => {
    const rec = await upsert(uid, opts);
    for (const other of [...users.users.keys()]) {
      if (other !== uid) await users.linkMutual(uid, other);
    }
    return rec;
  };
  const app = createApp({
    verifier: stubVerifier,
    users,
    calls: new CallStore(),
    apiKey: "k",
    apiSecret: "s",
    wsUrl: "wss://test.invalid",
    fcm,
    rateMax: 10_000,
    logger: quiet,
  });
  const server = http.createServer(app.handler);
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  const base = `http://127.0.0.1:${server.address().port}`;
  const call = async (method, p, { uid, body } = {}) => {
    const headers = { "content-type": "application/json" };
    if (uid) headers.authorization = `Bearer valid:${uid}`;
    const send = body !== undefined && method !== "GET";
    const res = await fetch(`${base}${p}`, {
      method,
      headers,
      body: send ? JSON.stringify(body) : undefined,
    });
    return { status: res.status, body: await res.json().catch(() => null) };
  };
  try {
    await fn({ call, users });
  } finally {
    await new Promise((r) => server.close(r));
    await fs.rm(dir, { recursive: true, force: true });
  }
}

await ok("SECURITY: the push carries no room name and no LiveKit token", async () => {
  const { fetchImpl, calls } = makeFakeGoogle();
  const fcm = new FcmSender({ serviceAccount: SERVICE_ACCOUNT, fetchImpl });

  await withApp(fcm, async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: { displayName: "Alice" } });
    await call("POST", "/register", {
      uid: "bob",
      body: { displayName: "Bob", fcmToken: "bob-device" },
    });

    const init = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });
    assert.equal(init.status, 200);
    assert.equal(init.body.pushed, true, "caller should be told the push succeeded");

    assert.equal(calls.sends.length, 1);
    const data = calls.sends[0].body.message.data;
    const serialised = JSON.stringify(calls.sends[0].body);

    // The doorbell tells bob WHO is calling and WHICH call, nothing more.
    assert.equal(data.type, "incoming_call");
    assert.equal(data.callId, init.body.callId);
    assert.equal(data.fromUid, "alice");
    assert.equal(data.fromName, "Alice");

    assert.equal(data.room, undefined, "push must NOT contain the room name");
    assert.equal(data.token, undefined, "push must NOT contain a LiveKit token");
    assert.ok(
      !serialised.includes(init.body.room),
      "the room name must not appear anywhere in the push",
    );
    assert.ok(
      !serialised.includes(init.body.token),
      "the LiveKit token must not appear anywhere in the push",
    );
  });
});

await ok("a call still succeeds when the push fails", async () => {
  const { fetchImpl } = makeFakeGoogle({ sendStatus: 500, sendBody: "boom" });
  const fcm = new FcmSender({ serviceAccount: SERVICE_ACCOUNT, fetchImpl });

  await withApp(fcm, async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: {} });
    await call("POST", "/register", { uid: "bob", body: { fcmToken: "bob-device" } });
    const init = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });

    // The caller is connected regardless; only ringing degraded.
    assert.equal(init.status, 200);
    assert.ok(init.body.token, "caller must still get their token");
    assert.equal(init.body.pushed, false);
    assert.equal(init.body.reason, "push_failed");
  });
});

await ok("a dead device token is cleared so we stop retrying it", async () => {
  const { fetchImpl } = makeFakeGoogle({
    sendStatus: 404,
    sendBody: '{"error":{"status":"UNREGISTERED"}}',
  });
  const fcm = new FcmSender({ serviceAccount: SERVICE_ACCOUNT, fetchImpl });

  await withApp(fcm, async ({ call, users }) => {
    await call("POST", "/register", { uid: "alice", body: {} });
    await call("POST", "/register", { uid: "bob", body: { displayName: "Bob", fcmToken: "dead" } });
    assert.equal(users.get("bob").fcmToken, "dead");

    const init = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });
    assert.equal(init.body.pushed, false);
    assert.equal(init.body.reason, "device_unregistered");

    assert.equal(users.get("bob").fcmToken, null, "dead token should be cleared");
    assert.equal(users.get("bob").displayName, "Bob", "clearing must not wipe the user");
  });
});

await ok("cancelling a ringing call pushes a cancel to the callee", async () => {
  const { fetchImpl, calls } = makeFakeGoogle();
  const fcm = new FcmSender({ serviceAccount: SERVICE_ACCOUNT, fetchImpl });

  await withApp(fcm, async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: {} });
    await call("POST", "/register", { uid: "bob", body: { fcmToken: "bob-device" } });
    const init = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });

    // Caller gives up before bob answers.
    const end = await call("POST", "/call/end", {
      uid: "alice",
      body: { callId: init.body.callId },
    });
    assert.equal(end.status, 200);

    assert.equal(calls.sends.length, 2, "expected the ring plus a cancel");
    assert.equal(calls.sends[1].body.message.data.type, "call_cancelled");
    assert.equal(calls.sends[1].body.message.data.callId, init.body.callId);
  });
});

await ok("works with FCM absent - the call just cannot ring", async () => {
  await withApp(null, async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: {} });
    await call("POST", "/register", { uid: "bob", body: {} });
    const init = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });
    assert.equal(init.status, 200);
    assert.ok(init.body.token);
    assert.equal(init.body.pushed, false);
    assert.equal(init.body.reason, "fcm_not_configured");
  });
});

await ok("a callee who never registered a device is reported honestly", async () => {
  const { fetchImpl } = makeFakeGoogle();
  const fcm = new FcmSender({ serviceAccount: SERVICE_ACCOUNT, fetchImpl });
  await withApp(fcm, async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: {} });
    await call("POST", "/register", { uid: "bob", body: {} }); // no fcmToken
    const init = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });
    assert.equal(init.body.pushed, false);
    assert.equal(init.body.reason, "no_device_token");
  });
});

console.log(`\n${passed} passed, ${failed} failed\n`);
process.exitCode = failed === 0 ? 0 : 1;
