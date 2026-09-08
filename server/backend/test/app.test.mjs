// Endpoint / authorization tests for the call-signalling backend.
//
// Run:  node server/backend/test/app.test.mjs
//
// These exist to prove the security properties, not the happy path. The
// questions being answered are:
//   - can an unauthenticated caller do anything?
//   - can a user accept or end someone else's call?
//   - can a client influence the room name?
//   - does merely listing incoming calls leak the means to join one?
//
// A stub verifier stands in for Firebase (that logic has its own test file), so
// these run offline and instantly.

import http from "node:http";
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { createApp } from "../lib/app.mjs";
import { TokenError } from "../lib/verify-firebase.mjs";
import { UserStore, CallStore, CallState } from "../lib/store.mjs";

const API_KEY = "test-key";
const API_SECRET = "test-secret-not-a-real-one";
const WS_URL = "wss://test.invalid";

/** Maps a fake bearer token straight to a uid; anything else is rejected. */
const stubVerifier = {
  async verify(token) {
    if (typeof token !== "string" || !token.startsWith("valid:")) {
      throw new TokenError("stub: not a valid test token");
    }
    const uid = token.slice("valid:".length);
    if (!uid) throw new TokenError("stub: empty uid");
    return { uid, claims: { sub: uid, email: `${uid}@test.invalid` } };
  },
};

const quietLogger = { log() {}, warn() {}, error() {} };

async function withServer(fn) {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "onlyme-test-"));
  const users = new UserStore(path.join(dir, "users.json"));
  await users.load();
  const calls = new CallStore();

  // Test sugar: these tests are about call mechanics, not pairing, so every
  // registered user is automatically made a mutual contact of every other one.
  // Calls now require an established contact, and that rule is covered
  // explicitly (including the attack case) in invites.test.mjs.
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
    calls,
    apiKey: API_KEY,
    apiSecret: API_SECRET,
    wsUrl: WS_URL,
    tokenTtlSeconds: 900,
    rateMax: 10_000, // out of the way; limiting is exercised separately
    logger: quietLogger,
  });

  const server = http.createServer(app.handler);
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  const base = `http://127.0.0.1:${server.address().port}`;

  const call = async (method, pathname, { uid, body } = {}) => {
    const headers = { "content-type": "application/json" };
    if (uid) headers.authorization = `Bearer valid:${uid}`;
    // fetch() forbids a body on GET/HEAD, so drop it rather than throwing.
    const sendBody = body !== undefined && method !== "GET" && method !== "HEAD";
    const res = await fetch(`${base}${pathname}`, {
      method,
      headers,
      body: sendBody ? JSON.stringify(body) : undefined,
    });
    let json = null;
    try {
      json = await res.json();
    } catch {
      /* some responses may be empty */
    }
    return { status: res.status, body: json };
  };

  try {
    await fn({ call, users, calls, rawBase: base });
  } finally {
    await new Promise((r) => server.close(r));
    await fs.rm(dir, { recursive: true, force: true });
  }
}

/** Decodes a LiveKit JWT payload so grants can be inspected. */
function decodeJwt(token) {
  const p = token.split(".")[1].replace(/-/g, "+").replace(/_/g, "/");
  const padded = p + "=".repeat((4 - (p.length % 4)) % 4);
  return JSON.parse(Buffer.from(padded, "base64").toString("utf8"));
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

console.log("\nBackend endpoints and authorization\n");

await ok("/healthz needs no auth", async () => {
  await withServer(async ({ call }) => {
    const r = await call("GET", "/healthz");
    assert.equal(r.status, 200);
    assert.equal(r.body.ok, true);
  });
});

await ok("every other endpoint rejects a missing token", async () => {
  await withServer(async ({ call }) => {
    for (const [method, p] of [
      ["GET", "/me"],
      ["POST", "/register"],
      ["POST", "/call/initiate"],
      ["GET", "/call/pending"],
      ["POST", "/call/accept"],
      ["POST", "/call/decline"],
      ["POST", "/call/end"],
      ["GET", "/call/status"],
    ]) {
      const r = await call(method, p, { body: {} });
      assert.equal(r.status, 401, `${method} ${p} should be 401, got ${r.status}`);
    }
  });
});

await ok("rejects a token the verifier does not accept", async () => {
  await withServer(async ({ rawBase }) => {
    const res = await fetch(`${rawBase}/me`, {
      headers: { authorization: "Bearer totally-forged" },
    });
    assert.equal(res.status, 401);
  });
});

await ok("register stores the caller's own uid, not one from the body", async () => {
  await withServer(async ({ call, users }) => {
    // Try to register as someone else by putting a uid in the body.
    const r = await call("POST", "/register", {
      uid: "alice",
      body: { displayName: "Alice", uid: "victim", sub: "victim" },
    });
    assert.equal(r.status, 200);
    assert.equal(r.body.user.uid, "alice");
    assert.ok(users.has("alice"));
    assert.ok(!users.has("victim"), "body-supplied uid must be ignored");
  });
});

await ok("cannot call a uid that has never registered", async () => {
  await withServer(async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: { displayName: "Alice" } });
    const r = await call("POST", "/call/initiate", {
      uid: "alice",
      body: { toUid: "nobody-here" },
    });
    assert.equal(r.status, 404);
    assert.equal(r.body.error, "callee_unavailable");
  });
});

await ok("cannot call yourself", async () => {
  await withServer(async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: { displayName: "Alice" } });
    const r = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "alice" } });
    assert.equal(r.status, 400);
  });
});

await ok("room name is server-generated and ignores anything the client sends", async () => {
  await withServer(async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: { displayName: "Alice" } });
    await call("POST", "/register", { uid: "bob", body: { displayName: "Bob" } });

    const r = await call("POST", "/call/initiate", {
      uid: "alice",
      // Attempt to steer the room: all of these must be ignored.
      body: { toUid: "bob", room: "victims-room", roomName: "victims-room" },
    });
    assert.equal(r.status, 200);
    assert.notEqual(r.body.room, "victims-room");
    assert.match(r.body.room, /^call_[0-9a-f]{32}$/, `unexpected room: ${r.body.room}`);

    // And the issued token must grant only that room, for that identity.
    const grant = decodeJwt(r.body.token);
    assert.equal(grant.video.room, r.body.room);
    assert.equal(grant.sub, "alice");
  });
});

await ok("two calls never share a room name", async () => {
  await withServer(async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: {} });
    await call("POST", "/register", { uid: "bob", body: {} });
    const rooms = new Set();
    for (let i = 0; i < 25; i++) {
      const r = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });
      rooms.add(r.body.room);
    }
    assert.equal(rooms.size, 25, "room names must be unique per call");
  });
});

await ok("/call/pending leaks neither the room nor a token", async () => {
  await withServer(async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: { displayName: "Alice" } });
    await call("POST", "/register", { uid: "bob", body: { displayName: "Bob" } });
    await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });

    const r = await call("GET", "/call/pending", { uid: "bob" });
    assert.equal(r.status, 200);
    assert.equal(r.body.calls.length, 1);
    const entry = r.body.calls[0];
    assert.ok(entry.callId, "should tell bob a call exists");
    assert.equal(entry.from.displayName, "Alice");
    assert.equal(entry.token, undefined, "pending must NOT include a token");
    assert.equal(entry.room, undefined, "pending must NOT include the room name");
  });
});

await ok("a third party cannot see someone else's incoming calls", async () => {
  await withServer(async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: {} });
    await call("POST", "/register", { uid: "bob", body: {} });
    await call("POST", "/register", { uid: "eve", body: {} });
    await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });

    const r = await call("GET", "/call/pending", { uid: "eve" });
    assert.equal(r.status, 200);
    assert.equal(r.body.calls.length, 0);
  });
});

await ok("ATTACK: a third party cannot accept a call and get its token", async () => {
  await withServer(async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: {} });
    await call("POST", "/register", { uid: "bob", body: {} });
    await call("POST", "/register", { uid: "eve", body: {} });

    const init = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });
    const callId = init.body.callId;

    // Eve knows the callId and tries to accept in Bob's place.
    const r = await call("POST", "/call/accept", { uid: "eve", body: { callId } });
    assert.equal(r.status, 404, "eve must be refused");
    assert.equal(r.body.token, undefined, "eve must never receive a token");

    // Bob can still accept afterwards - the attempt must not consume the call.
    const bob = await call("POST", "/call/accept", { uid: "bob", body: { callId } });
    assert.equal(bob.status, 200);
    assert.ok(bob.body.token);
  });
});

await ok("accept issues a token for the callee scoped to that call's room", async () => {
  await withServer(async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: {} });
    await call("POST", "/register", { uid: "bob", body: {} });
    const init = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });
    const acc = await call("POST", "/call/accept", {
      uid: "bob",
      body: { callId: init.body.callId },
    });
    assert.equal(acc.status, 200);
    assert.equal(acc.body.room, init.body.room, "both parties must get the same room");
    const grant = decodeJwt(acc.body.token);
    assert.equal(grant.sub, "bob");
    assert.equal(grant.video.room, init.body.room);
    assert.equal(acc.body.state, CallState.ACTIVE);
  });
});

await ok("a call cannot be accepted twice", async () => {
  await withServer(async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: {} });
    await call("POST", "/register", { uid: "bob", body: {} });
    const init = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });
    await call("POST", "/call/accept", { uid: "bob", body: { callId: init.body.callId } });
    const again = await call("POST", "/call/accept", {
      uid: "bob",
      body: { callId: init.body.callId },
    });
    assert.equal(again.status, 409);
  });
});

await ok("ATTACK: a third party cannot end someone else's call", async () => {
  await withServer(async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: {} });
    await call("POST", "/register", { uid: "bob", body: {} });
    await call("POST", "/register", { uid: "eve", body: {} });
    const init = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });

    const eve = await call("POST", "/call/end", { uid: "eve", body: { callId: init.body.callId } });
    assert.equal(eve.status, 404);

    // Either real participant may end it.
    const alice = await call("POST", "/call/end", {
      uid: "alice",
      body: { callId: init.body.callId },
    });
    assert.equal(alice.status, 200);
    assert.equal(alice.body.state, CallState.ENDED);
  });
});

await ok("ATTACK: a third party cannot read call status", async () => {
  await withServer(async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: {} });
    await call("POST", "/register", { uid: "bob", body: {} });
    await call("POST", "/register", { uid: "eve", body: {} });
    const init = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });

    const eve = await call("GET", `/call/status?callId=${init.body.callId}`, { uid: "eve" });
    assert.equal(eve.status, 404);

    const alice = await call("GET", `/call/status?callId=${init.body.callId}`, { uid: "alice" });
    assert.equal(alice.status, 200);
    assert.equal(alice.body.state, CallState.RINGING);
  });
});

await ok("declining is visible to the caller and blocks later acceptance", async () => {
  await withServer(async ({ call }) => {
    await call("POST", "/register", { uid: "alice", body: {} });
    await call("POST", "/register", { uid: "bob", body: {} });
    const init = await call("POST", "/call/initiate", { uid: "alice", body: { toUid: "bob" } });

    const dec = await call("POST", "/call/decline", {
      uid: "bob",
      body: { callId: init.body.callId },
    });
    assert.equal(dec.status, 200);
    assert.equal(dec.body.state, CallState.DECLINED);

    const status = await call("GET", `/call/status?callId=${init.body.callId}`, { uid: "alice" });
    assert.equal(status.body.state, CallState.DECLINED);

    const late = await call("POST", "/call/accept", {
      uid: "bob",
      body: { callId: init.body.callId },
    });
    assert.equal(late.status, 409);
  });
});

await ok("unknown routes 404, and the old /token endpoint is gone", async () => {
  await withServer(async ({ call }) => {
    const t = await call("POST", "/token", { uid: "alice", body: { room: "x", identity: "y" } });
    assert.equal(t.status, 404, "/token must no longer exist");
    const n = await call("GET", "/nope", { uid: "alice" });
    assert.equal(n.status, 404);
  });
});

await ok("rate limiting kicks in per user", async () => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "onlyme-rl-"));
  const users = new UserStore(path.join(dir, "users.json"));
  await users.load();
  const app = createApp({
    verifier: stubVerifier,
    users,
    calls: new CallStore(),
    apiKey: API_KEY,
    apiSecret: API_SECRET,
    wsUrl: WS_URL,
    rateMax: 5,
    logger: quietLogger,
  });
  const server = http.createServer(app.handler);
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  const base = `http://127.0.0.1:${server.address().port}`;
  try {
    const codes = [];
    for (let i = 0; i < 9; i++) {
      const res = await fetch(`${base}/me`, {
        headers: { authorization: "Bearer valid:alice" },
      });
      codes.push(res.status);
    }
    assert.ok(codes.includes(429), `expected some 429s, got ${codes.join(",")}`);
    assert.equal(codes[0], 200, "the first request should succeed");
  } finally {
    await new Promise((r) => server.close(r));
    await fs.rm(dir, { recursive: true, force: true });
  }
});

await ok("users survive a restart (atomic JSON persistence)", async () => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "onlyme-persist-"));
  const file = path.join(dir, "users.json");
  try {
    const a = new UserStore(file);
    await a.load();
    await a.upsert("alice", { displayName: "Alice", fcmToken: "tok-1" });

    const b = new UserStore(file);
    await b.load();
    const rec = b.get("alice");
    assert.equal(rec.displayName, "Alice");
    assert.equal(rec.fcmToken, "tok-1");
  } finally {
    await fs.rm(dir, { recursive: true, force: true });
  }
});

console.log(`\n${passed} passed, ${failed} failed\n`);
process.exitCode = failed === 0 ? 0 : 1;
