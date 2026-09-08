// Tests for invite links and contacts.
//
// Run:  node server/backend/test/invites.test.mjs
//
// An invite code IS a credential: whoever holds it becomes a mutual contact of
// the inviter. So most of these are attacks - reuse, self-acceptance, expiry,
// and reading or renaming somebody else's contacts.
//
// A stub verifier stands in for Firebase (covered by its own test file), so these
// run offline and instantly.

import http from "node:http";
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { createApp } from "../lib/app.mjs";
import { TokenError } from "../lib/verify-firebase.mjs";
import { UserStore, CallStore, InviteStore } from "../lib/store.mjs";

const stubVerifier = {
  async verify(token) {
    if (typeof token !== "string" || !token.startsWith("valid:")) {
      throw new TokenError("stub: bad token");
    }
    const uid = token.slice(6);
    if (!uid) throw new TokenError("stub: empty uid");
    return { uid, claims: { sub: uid } };
  },
};

const quiet = { log() {}, warn() {}, error() {} };
const SHA = ["AA:BB:CC:DD"];

async function withServer(fn, { nowRef } = {}) {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "onlyme-inv-"));
  const clock = nowRef ?? { value: Date.now() };
  const now = () => clock.value;

  const users = new UserStore(path.join(dir, "users.json"));
  await users.load();
  const invites = new InviteStore(path.join(dir, "invites.json"), { now });

  const app = createApp({
    verifier: stubVerifier,
    users,
    calls: new CallStore({ now }),
    invites,
    apiKey: "k",
    apiSecret: "s",
    wsUrl: "wss://test.invalid",
    publicBaseUrl: "https://test.invalid",
    androidPackage: "com.onlyme.call",
    androidCertFingerprints: SHA,
    rateMax: 10_000,
    logger: quiet,
    now,
  });

  const server = http.createServer(app.handler);
  await new Promise((r) => server.listen(0, "127.0.0.1", r));
  const base = `http://127.0.0.1:${server.address().port}`;

  const call = async (method, p, { uid, body } = {}) => {
    const headers = { "content-type": "application/json" };
    if (uid) headers.authorization = `Bearer valid:${uid}`;
    const send = body !== undefined && method !== "GET" && method !== "HEAD";
    const res = await fetch(`${base}${p}`, {
      method,
      headers,
      body: send ? JSON.stringify(body) : undefined,
    });
    const text = await res.text();
    let json = null;
    try {
      json = JSON.parse(text);
    } catch {
      /* html or empty */
    }
    return { status: res.status, body: json, text, headers: res.headers };
  };

  const register = (uid, displayName) =>
    call("POST", "/register", { uid, body: { displayName } });

  try {
    await fn({ call, register, users, invites, clock, base });
  } finally {
    await new Promise((r) => server.close(r));
    await fs.rm(dir, { recursive: true, force: true });
  }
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

console.log("\nInvite links and contacts\n");

await ok("an invite produces an unguessable code and a shareable URL", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", "Alice");
    const r = await call("POST", "/invite", { uid: "alice", body: {} });
    assert.equal(r.status, 200);
    assert.match(r.body.code, /^[A-Za-z0-9_-]{20,}$/, `weak code: ${r.body.code}`);
    assert.equal(r.body.url, `https://test.invalid/i/${r.body.code}`);
    assert.ok(r.body.expiresAt > Date.now(), "should expire in the future");
    assert.equal(r.body.inviterName, "Alice");
  });
});

await ok("two invites never share a code", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", "Alice");
    const seen = new Set();
    for (let i = 0; i < 25; i++) {
      const r = await call("POST", "/invite", { uid: "alice", body: {} });
      seen.add(r.body.code);
    }
    assert.equal(seen.size, 25);
  });
});

await ok("accepting an invite links BOTH users as contacts", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", "Alice");
    await register("bob", "Bob");

    const inv = await call("POST", "/invite", { uid: "alice", body: {} });
    const acc = await call("POST", "/invite/accept", {
      uid: "bob",
      body: { code: inv.body.code },
    });
    assert.equal(acc.status, 200);
    assert.equal(acc.body.created, true);
    assert.equal(acc.body.contact.uid, "alice");
    assert.equal(acc.body.contact.displayName, "Alice");

    // Bob sees Alice...
    const bobList = await call("GET", "/contacts", { uid: "bob" });
    assert.equal(bobList.body.contacts.length, 1);
    assert.equal(bobList.body.contacts[0].uid, "alice");
    assert.equal(bobList.body.contacts[0].alias, "Alice");

    // ...and Alice sees Bob, without having to do anything.
    const aliceList = await call("GET", "/contacts", { uid: "alice" });
    assert.equal(aliceList.body.contacts.length, 1);
    assert.equal(aliceList.body.contacts[0].uid, "bob");
    assert.equal(aliceList.body.contacts[0].alias, "Bob");
  });
});

await ok("ATTACK: you cannot accept your own invite", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", "Alice");
    const inv = await call("POST", "/invite", { uid: "alice", body: {} });
    const r = await call("POST", "/invite/accept", {
      uid: "alice",
      body: { code: inv.body.code },
    });
    assert.equal(r.status, 400);
    assert.equal(r.body.error, "cannot_accept_own_invite");
  });
});

await ok("ATTACK: a third party cannot reuse a consumed invite", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", "Alice");
    await register("bob", "Bob");
    await register("eve", "Eve");

    const inv = await call("POST", "/invite", { uid: "alice", body: {} });
    await call("POST", "/invite/accept", { uid: "bob", body: { code: inv.body.code } });

    // Eve intercepts the link (e.g. from a group chat) and tries to use it.
    const r = await call("POST", "/invite/accept", {
      uid: "eve",
      body: { code: inv.body.code },
    });
    assert.equal(r.status, 409);
    assert.equal(r.body.error, "invite_already_used");

    // Eve did not become anyone's contact.
    const eveList = await call("GET", "/contacts", { uid: "eve" });
    assert.equal(eveList.body.contacts.length, 0);
    const aliceList = await call("GET", "/contacts", { uid: "alice" });
    assert.deepEqual(aliceList.body.contacts.map((c) => c.uid), ["bob"]);
  });
});

await ok("tapping the same link twice is a harmless no-op", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", "Alice");
    await register("bob", "Bob");
    const inv = await call("POST", "/invite", { uid: "alice", body: {} });

    const first = await call("POST", "/invite/accept", {
      uid: "bob",
      body: { code: inv.body.code },
    });
    const second = await call("POST", "/invite/accept", {
      uid: "bob",
      body: { code: inv.body.code },
    });
    assert.equal(first.status, 200);
    assert.equal(first.body.created, true);
    assert.equal(second.status, 200, "a repeat tap must not look like an error");
    assert.equal(second.body.created, false);

    // And it must not duplicate the contact.
    const list = await call("GET", "/contacts", { uid: "bob" });
    assert.equal(list.body.contacts.length, 1);
  });
});

await ok("an expired invite is rejected", async () => {
  const clock = { value: Date.now() };
  await withServer(
    async ({ call, register }) => {
      await register("alice", "Alice");
      await register("bob", "Bob");
      const inv = await call("POST", "/invite", { uid: "alice", body: {} });

      // Jump 8 days: invites last 7.
      clock.value += 8 * 24 * 60 * 60 * 1000;

      const r = await call("POST", "/invite/accept", {
        uid: "bob",
        body: { code: inv.body.code },
      });
      assert.equal(r.status, 410);
      assert.equal(r.body.error, "invite_expired");
    },
    { nowRef: clock },
  );
});

await ok("a bogus or malformed code is rejected without confirming existence", async () => {
  await withServer(async ({ call, register }) => {
    await register("bob", "Bob");
    const bogus = await call("POST", "/invite/accept", {
      uid: "bob",
      body: { code: "AAAAAAAAAAAAAAAAAAAAAA" },
    });
    assert.equal(bogus.status, 404);
    assert.equal(bogus.body.error, "invalid_code");

    const malformed = await call("POST", "/invite/accept", {
      uid: "bob",
      body: { code: "short!" },
    });
    assert.equal(malformed.status, 400);
  });
});

await ok("invite and contact routes require authentication", async () => {
  await withServer(async ({ call }) => {
    for (const [method, p] of [
      ["POST", "/invite"],
      ["POST", "/invite/accept"],
      ["GET", "/contacts"],
      ["POST", "/contacts/rename"],
      ["POST", "/contacts/remove"],
    ]) {
      const r = await call(method, p, { body: {} });
      assert.equal(r.status, 401, `${method} ${p} should be 401, got ${r.status}`);
    }
  });
});

await ok("renaming a contact affects only your own list", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", "Alice");
    await register("bob", "Bob");
    const inv = await call("POST", "/invite", { uid: "alice", body: {} });
    await call("POST", "/invite/accept", { uid: "bob", body: { code: inv.body.code } });

    const r = await call("POST", "/contacts/rename", {
      uid: "bob",
      body: { uid: "alice", alias: "Boss" },
    });
    assert.equal(r.status, 200);

    const bobList = await call("GET", "/contacts", { uid: "bob" });
    assert.equal(bobList.body.contacts[0].alias, "Boss");
    // Alice's own display name is untouched, as is her view of Bob.
    assert.equal(bobList.body.contacts[0].displayName, "Alice");
    const aliceList = await call("GET", "/contacts", { uid: "alice" });
    assert.equal(aliceList.body.contacts[0].alias, "Bob");
  });
});

await ok("ATTACK: you cannot rename someone who is not your contact", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", "Alice");
    await register("eve", "Eve");
    const r = await call("POST", "/contacts/rename", {
      uid: "eve",
      body: { uid: "alice", alias: "pwned" },
    });
    assert.equal(r.status, 404);
    assert.equal(r.body.error, "not_a_contact");
  });
});

await ok("removing a contact is one-sided", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", "Alice");
    await register("bob", "Bob");
    const inv = await call("POST", "/invite", { uid: "alice", body: {} });
    await call("POST", "/invite/accept", { uid: "bob", body: { code: inv.body.code } });

    const r = await call("POST", "/contacts/remove", { uid: "bob", body: { uid: "alice" } });
    assert.equal(r.status, 200);

    const bobList = await call("GET", "/contacts", { uid: "bob" });
    assert.equal(bobList.body.contacts.length, 0);
    // Alice keeps Bob: deleting from your list must not reach into theirs.
    const aliceList = await call("GET", "/contacts", { uid: "alice" });
    assert.equal(aliceList.body.contacts.length, 1);
  });
});

await ok("SECURITY: you can only call an established contact", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", "Alice");
    await register("bob", "Bob");

    // Eve knows Alice's uid but was never invited.
    await register("eve", "Eve");
    const cold = await call("POST", "/call/initiate", {
      uid: "eve",
      body: { toUid: "alice" },
    });
    assert.equal(cold.status, 404, "a leaked uid alone must not permit a call");
    assert.equal(cold.body.error, "callee_unavailable");

    // After pairing, it works.
    const inv = await call("POST", "/invite", { uid: "alice", body: {} });
    await call("POST", "/invite/accept", { uid: "bob", body: { code: inv.body.code } });
    const warm = await call("POST", "/call/initiate", {
      uid: "bob",
      body: { toUid: "alice" },
    });
    assert.equal(warm.status, 200);
    assert.ok(warm.body.token);
  });
});

await ok("contacts report whether they can actually be rung", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", "Alice");
    await call("POST", "/register", {
      uid: "bob",
      body: { displayName: "Bob", fcmToken: "bob-device" },
    });
    const inv = await call("POST", "/invite", { uid: "bob", body: {} });
    await call("POST", "/invite/accept", { uid: "alice", body: { code: inv.body.code } });

    const aliceSees = await call("GET", "/contacts", { uid: "alice" });
    assert.equal(aliceSees.body.contacts[0].reachable, true, "bob has a device token");

    const bobSees = await call("GET", "/contacts", { uid: "bob" });
    assert.equal(bobSees.body.contacts[0].reachable, false, "alice has none");
  });
});

// --- Public endpoints ----------------------------------------------------

await ok("assetlinks.json advertises the package and fingerprint", async () => {
  await withServer(async ({ call }) => {
    const r = await call("GET", "/.well-known/assetlinks.json");
    assert.equal(r.status, 200);
    assert.equal(r.body[0].target.package_name, "com.onlyme.call");
    assert.deepEqual(r.body[0].target.sha256_cert_fingerprints, SHA);
    assert.deepEqual(r.body[0].relation, ["delegate_permission/common.handle_all_urls"]);
  });
});

await ok("the invite landing page names the inviter, without leaking a uid", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", "Alice Example");
    const inv = await call("POST", "/invite", { uid: "alice", body: {} });

    const page = await call("GET", `/i/${inv.body.code}`);
    assert.equal(page.status, 200);
    assert.match(page.headers.get("content-type"), /text\/html/);
    assert.ok(page.text.includes("Alice Example"), "should name the inviter");
    assert.ok(!page.text.includes("alice"), "must not expose the raw uid");
  });
});

await ok("the landing page explains a used or unknown link", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", "Alice");
    await register("bob", "Bob");
    const inv = await call("POST", "/invite", { uid: "alice", body: {} });
    await call("POST", "/invite/accept", { uid: "bob", body: { code: inv.body.code } });

    const used = await call("GET", `/i/${inv.body.code}`);
    assert.ok(used.text.includes("already been used"), "should say it was used");

    const unknown = await call("GET", "/i/NoSuchCodeAtAllHere");
    assert.equal(unknown.status, 200);
    assert.ok(unknown.text.includes("not valid"), "should say it is invalid");
  });
});

await ok("HTML in a display name is escaped on the landing page", async () => {
  await withServer(async ({ call, register }) => {
    await register("alice", '<script>alert(1)</script>');
    const inv = await call("POST", "/invite", { uid: "alice", body: {} });
    const page = await call("GET", `/i/${inv.body.code}`);
    assert.ok(!page.text.includes("<script>alert(1)</script>"), "must escape HTML");
    assert.ok(page.text.includes("&lt;script&gt;"), "should appear escaped");
  });
});

await ok("invites survive a restart (a shared link must keep working)", async () => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "onlyme-invp-"));
  const file = path.join(dir, "invites.json");
  try {
    const a = new InviteStore(file);
    await a.load();
    const created = await a.create({ inviterUid: "alice" });

    const b = new InviteStore(file);
    await b.load();
    const found = b.get(created.code);
    assert.ok(found, "invite should persist");
    assert.equal(found.inviterUid, "alice");
    assert.equal(found.acceptedBy, null);
  } finally {
    await fs.rm(dir, { recursive: true, force: true });
  }
});

await ok("contacts survive a restart", async () => {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "onlyme-cp-"));
  const file = path.join(dir, "users.json");
  try {
    const a = new UserStore(file);
    await a.load();
    await a.upsert("alice", { displayName: "Alice" });
    await a.upsert("bob", { displayName: "Bob" });
    await a.linkMutual("alice", "bob");
    await a.setAlias("alice", "bob", "Bobby");

    const b = new UserStore(file);
    await b.load();
    const list = b.listContacts("alice");
    assert.equal(list.length, 1);
    assert.equal(list[0].uid, "bob");
    assert.equal(list[0].alias, "Bobby");
    assert.ok(b.isContact("bob", "alice"), "link must be mutual after reload");
  } finally {
    await fs.rm(dir, { recursive: true, force: true });
  }
});

console.log(`\n${passed} passed, ${failed} failed\n`);
process.exitCode = failed === 0 ? 0 : 1;
