// Tests for Firebase ID token verification.
//
// Run:  node server/backend/test/verify-firebase.test.mjs
//
// The point of these tests is the REJECTION paths. A verifier that accepts valid
// tokens but also accepts tampered ones is worse than useless, so most cases
// here are attacks: swapped algorithm, edited payload, wrong audience, wrong
// issuer, expired, unknown key.
//
// A locally generated RSA keypair stands in for Google's signing key (injected
// via keyResolver), so these run offline and deterministically. The real
// X.509-cert path is covered separately by the integration check at the bottom,
// which is skipped when there is no network.

import crypto from "node:crypto";
import assert from "node:assert/strict";
import { FirebaseTokenVerifier, TokenError } from "../lib/verify-firebase.mjs";

const PROJECT_ID = "onlyme-test-project";
const KID = "test-key-1";
const NOW_MS = 1_800_000_000_000; // fixed clock
const nowSec = Math.floor(NOW_MS / 1000);

const { privateKey, publicKey } = crypto.generateKeyPairSync("rsa", {
  modulusLength: 2048,
});
// A second, unrelated key: signing with this must be rejected.
const other = crypto.generateKeyPairSync("rsa", { modulusLength: 2048 });

const b64url = (buf) =>
  Buffer.from(buf)
    .toString("base64")
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");

/** Builds a signed JWT, with every part overridable so we can forge attacks. */
function makeToken({
  header = {},
  claims = {},
  signWith = privateKey,
  tamperPayload = false,
} = {}) {
  const h = { alg: "RS256", kid: KID, typ: "JWT", ...header };
  const c = {
    iss: `https://securetoken.google.com/${PROJECT_ID}`,
    aud: PROJECT_ID,
    sub: "user-abc-123",
    iat: nowSec - 60,
    auth_time: nowSec - 60,
    exp: nowSec + 3600,
    ...claims,
  };

  const hB64 = b64url(JSON.stringify(h));
  const cB64 = b64url(JSON.stringify(c));
  let signingInput = `${hB64}.${cB64}`;

  let sig;
  if (h.alg === "none") {
    sig = "";
  } else if (h.alg === "HS256") {
    // Alg-confusion attack: sign with HMAC using the public key as the secret,
    // which is exactly what a naive verifier would accept.
    sig = b64url(
      crypto
        .createHmac("sha256", publicKey.export({ type: "spki", format: "pem" }))
        .update(signingInput)
        .digest(),
    );
  } else {
    sig = b64url(crypto.sign("RSA-SHA256", Buffer.from(signingInput), signWith));
  }

  if (tamperPayload) {
    // Keep the valid signature but swap the payload for one claiming to be
    // a different user - the classic privilege-escalation attempt.
    const evil = b64url(JSON.stringify({ ...c, sub: "victim-uid" }));
    return `${hB64}.${evil}.${sig}`;
  }
  return `${signingInput}.${sig}`;
}

function verifier(opts = {}) {
  return new FirebaseTokenVerifier(PROJECT_ID, {
    now: () => NOW_MS,
    keyResolver: async (kid) => {
      if (kid !== KID) throw new TokenError(`unknown kid: ${kid}`);
      return publicKey;
    },
    ...opts,
  });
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

/** Asserts that verification rejects, and that the reason mentions `expect`. */
async function rejects(v, token, expect) {
  let threw = null;
  try {
    await v.verify(token);
  } catch (e) {
    threw = e;
  }
  assert.ok(threw, "expected verification to throw, but it succeeded");
  assert.ok(
    threw instanceof TokenError,
    `expected TokenError, got ${threw.name}: ${threw.message}`,
  );
  if (expect) {
    assert.ok(
      threw.message.toLowerCase().includes(expect.toLowerCase()),
      `expected reason to mention "${expect}", got "${threw.message}"`,
    );
  }
}

console.log("\nFirebase ID token verification\n");

await ok("accepts a properly signed, current token", async () => {
  const { uid, claims } = await verifier().verify(makeToken());
  assert.equal(uid, "user-abc-123");
  assert.equal(claims.aud, PROJECT_ID);
});

await ok("rejects a payload tampered after signing", async () => {
  await rejects(verifier(), makeToken({ tamperPayload: true }), "signature");
});

await ok("rejects a token signed by a different key", async () => {
  await rejects(verifier(), makeToken({ signWith: other.privateKey }), "signature");
});

await ok('rejects alg "none"', async () => {
  await rejects(verifier(), makeToken({ header: { alg: "none" } }), "alg");
});

await ok("rejects HS256 alg-confusion using the public key as the HMAC secret", async () => {
  await rejects(verifier(), makeToken({ header: { alg: "HS256" } }), "alg");
});

await ok("rejects an unknown kid", async () => {
  await rejects(verifier(), makeToken({ header: { kid: "not-a-real-kid" } }), "kid");
});

await ok("rejects a missing kid", async () => {
  const t = makeToken({ header: { kid: undefined } });
  await rejects(verifier(), t, "kid");
});

await ok("rejects a token for another Firebase project (wrong aud)", async () => {
  await rejects(verifier(), makeToken({ claims: { aud: "someone-elses-project" } }), "aud");
});

await ok("rejects a wrong issuer", async () => {
  await rejects(
    verifier(),
    makeToken({ claims: { iss: "https://evil.example.com/onlyme-test-project" } }),
    "iss",
  );
});

await ok("rejects an expired token", async () => {
  await rejects(verifier(), makeToken({ claims: { exp: nowSec - 3600 } }), "expired");
});

await ok("rejects a token issued in the future", async () => {
  await rejects(verifier(), makeToken({ claims: { iat: nowSec + 3600 } }), "future");
});

await ok("rejects an empty sub", async () => {
  await rejects(verifier(), makeToken({ claims: { sub: "" } }), "sub");
});

await ok("rejects malformed input", async () => {
  const v = verifier();
  await rejects(v, "", "missing");
  await rejects(v, "not.a.jwt.at.all", "segments");
  await rejects(v, "aaa.bbb.ccc", "JSON");
  await rejects(v, "x".repeat(9000), "too large");
});

await ok("tolerates small clock skew rather than failing valid tokens", async () => {
  // Expired 30s ago: inside the 60s skew allowance, so still accepted.
  const { uid } = await verifier().verify(makeToken({ claims: { exp: nowSec - 30 } }));
  assert.equal(uid, "user-abc-123");
});

// --- Integration: Google's real certs parse as X.509 -----------------------
// Guards the default keyResolver, which the unit tests bypass. Skipped when the
// network blocks it (corporate Wi-Fi does).
await ok("Google's live signing certs fetch and parse (skips if offline)", async () => {
  const url =
    "https://www.googleapis.com/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com";
  let res;
  try {
    res = await fetch(url, { signal: AbortSignal.timeout(12_000) });
  } catch (e) {
    console.log(`        (skipped - no network: ${e.message})`);
    return;
  }
  assert.ok(res.ok, `expected 200 from Google, got ${res.status}`);
  const certs = await res.json();
  const kids = Object.keys(certs);
  assert.ok(kids.length > 0, "expected at least one signing cert");
  for (const kid of kids) {
    const key = new crypto.X509Certificate(certs[kid]).publicKey;
    assert.equal(key.asymmetricKeyType, "rsa");
  }
  console.log(`        (parsed ${kids.length} live cert(s) OK)`);
});

console.log(`\n${passed} passed, ${failed} failed\n`);
// Set exitCode rather than calling process.exit(): the integration test's
// AbortSignal.timeout leaves a live handle, and exiting on top of it trips a
// libuv assertion on Windows ("!(handle->flags & UV_HANDLE_CLOSING)"), which
// replaces the real exit status with 0xC0000409.
process.exitCode = failed === 0 ? 0 : 1;
