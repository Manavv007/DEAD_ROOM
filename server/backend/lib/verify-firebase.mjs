// Firebase Auth ID token verification, zero dependencies.
//
// WHY THIS IS THE REAL SECURITY FIX
// ---------------------------------
// Previously the backend trusted whatever `identity` the client put in the
// request body, gated only by a shared key baked into the APK. Anyone who
// decompiled the app could claim to be any user.
//
// Now the client must present a Firebase ID token: a short-lived RS256 JWT that
// only Google's auth servers can produce, and only after a real sign-in. The
// backend verifies the signature against Google's published public keys and
// takes the user's identity from the token's `sub` claim. A stolen APK is
// worthless without an actual account, and a user can never claim to be someone
// else.
//
// This is deliberately provider-agnostic: email/password, Google Sign-In, and
// phone auth all produce the same ID token shape, so sign-in methods can be
// added or swapped later without touching this file.
//
// Verification follows Google's documented requirements:
// https://firebase.google.com/docs/auth/admin/verify-id-tokens#verify_id_tokens_using_a_third-party_jwt_library
//   - alg must be RS256, and kid must match one of Google's current certs
//   - signature must verify against that cert's public key
//   - exp in the future, iat/auth_time not in the future
//   - aud === <projectId>
//   - iss === https://securetoken.google.com/<projectId>
//   - sub non-empty
//
// NOTE: we intentionally do NOT check revocation. That needs an extra round trip
// to Google per request. Firebase ID tokens expire after ~1 hour, so a revoked
// user keeps access for at most that long. Given tokens here are only used to
// start or accept a call, that window is acceptable; revisit if a user ever
// needs to be locked out instantly.

import crypto from "node:crypto";

const CERT_URL =
  "https://www.googleapis.com/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com";

/** Tolerance for clock skew between us and Google, in seconds. */
const CLOCK_SKEW_SECONDS = 60;

/** Thrown for any verification failure. Message is safe to log, not to echo. */
export class TokenError extends Error {
  constructor(message) {
    super(message);
    this.name = "TokenError";
  }
}

const b64urlToBuffer = (s) => {
  const pad = s.replace(/-/g, "+").replace(/_/g, "/");
  const padded = pad + "=".repeat((4 - (pad.length % 4)) % 4);
  return Buffer.from(padded, "base64");
};

/**
 * Caches Google's signing certificates. They rotate roughly daily, and the
 * response's Cache-Control max-age tells us how long they are good for, so we
 * honour it rather than guessing. Without caching, every call would add a
 * round trip to Google.
 */
class CertCache {
  constructor(fetchImpl = fetch) {
    this.fetchImpl = fetchImpl;
    this.certs = null;
    this.expiresAt = 0;
    this.inflight = null;
  }

  async get() {
    if (this.certs && Date.now() < this.expiresAt) {
      return this.certs;
    }
    // Collapse concurrent refreshes into one request.
    if (this.inflight) return this.inflight;

    this.inflight = this.#refresh().finally(() => {
      this.inflight = null;
    });
    return this.inflight;
  }

  async #refresh() {
    let res;
    try {
      res = await this.fetchImpl(CERT_URL);
    } catch (e) {
      // If we already have certs, prefer stale ones over failing closed on a
      // transient network blip - the signature check is still cryptographically
      // sound with a recently-valid cert.
      if (this.certs) return this.certs;
      throw new TokenError(`could not fetch Google certs: ${e.message}`);
    }
    if (!res.ok) {
      if (this.certs) return this.certs;
      throw new TokenError(`Google certs endpoint returned HTTP ${res.status}`);
    }

    const certs = await res.json();
    const maxAge = parseMaxAge(res.headers.get("cache-control"));
    this.certs = certs;
    this.expiresAt = Date.now() + maxAge * 1000;
    return certs;
  }
}

function parseMaxAge(cacheControl) {
  const m = /max-age\s*=\s*(\d+)/i.exec(cacheControl || "");
  // Fall back to an hour if the header is missing or unparseable.
  return m ? Number(m[1]) : 3600;
}

export class FirebaseTokenVerifier {
  /**
   * @param {string} projectId Firebase project ID (the `aud` these tokens carry)
   * @param {object} [opts]
   * @param {Function} [opts.fetchImpl] injectable for tests
   * @param {() => number} [opts.now] injectable clock, ms since epoch
   * @param {(kid: string) => Promise<crypto.KeyObject>} [opts.keyResolver]
   *        Injectable public-key lookup. Exists so the JWT and claim logic can
   *        be unit-tested with a locally generated keypair; production uses the
   *        default resolver, which pulls Google's X.509 certs.
   */
  constructor(projectId, opts = {}) {
    if (!projectId) throw new Error("projectId is required");
    this.projectId = projectId;
    this.cache = new CertCache(opts.fetchImpl);
    this.now = opts.now || (() => Date.now());
    this.keyResolver = opts.keyResolver || ((kid) => this.#googleKeyFor(kid));
  }

  /** Default key lookup: Google's rotating X.509 certs, keyed by `kid`. */
  async #googleKeyFor(kid) {
    const certs = await this.cache.get();
    const certPem = certs[kid];
    if (!certPem) {
      throw new TokenError(`unknown kid: ${kid}`);
    }
    try {
      return new crypto.X509Certificate(certPem).publicKey;
    } catch (e) {
      throw new TokenError(`bad cert for kid ${kid}: ${e.message}`);
    }
  }

  /**
   * Verifies an ID token.
   *
   * @param {string} idToken raw JWT from the client
   * @returns {Promise<{uid: string, claims: object}>}
   * @throws {TokenError} on any failure - never returns a partial result
   */
  async verify(idToken) {
    if (typeof idToken !== "string" || idToken.length === 0) {
      throw new TokenError("missing token");
    }
    // Sanity bound so a huge body can't be pushed through the parser.
    if (idToken.length > 8192) {
      throw new TokenError("token too large");
    }

    const parts = idToken.split(".");
    if (parts.length !== 3) {
      throw new TokenError("malformed token: expected 3 segments");
    }
    const [headerB64, payloadB64, sigB64] = parts;

    let header;
    let claims;
    try {
      header = JSON.parse(b64urlToBuffer(headerB64).toString("utf8"));
      claims = JSON.parse(b64urlToBuffer(payloadB64).toString("utf8"));
    } catch {
      throw new TokenError("malformed token: bad JSON");
    }

    // Reject alg confusion outright. Accepting "none" or an HMAC alg here would
    // let a client forge tokens using public information.
    if (header.alg !== "RS256") {
      throw new TokenError(`unexpected alg: ${header.alg}`);
    }
    if (!header.kid || typeof header.kid !== "string") {
      throw new TokenError("missing kid");
    }

    const publicKey = await this.keyResolver(header.kid);

    const signed = `${headerB64}.${payloadB64}`;
    const ok = crypto.verify(
      "RSA-SHA256",
      Buffer.from(signed),
      publicKey,
      b64urlToBuffer(sigB64),
    );
    if (!ok) {
      throw new TokenError("signature verification failed");
    }

    // Signature is valid; now the claims must actually be for us.
    const nowSec = Math.floor(this.now() / 1000);

    if (claims.aud !== this.projectId) {
      throw new TokenError(`wrong aud: ${claims.aud}`);
    }
    const expectedIss = `https://securetoken.google.com/${this.projectId}`;
    if (claims.iss !== expectedIss) {
      throw new TokenError(`wrong iss: ${claims.iss}`);
    }
    if (typeof claims.exp !== "number" || claims.exp + CLOCK_SKEW_SECONDS < nowSec) {
      throw new TokenError("token expired");
    }
    if (typeof claims.iat !== "number" || claims.iat - CLOCK_SKEW_SECONDS > nowSec) {
      throw new TokenError("token issued in the future");
    }
    if (
      claims.auth_time !== undefined &&
      (typeof claims.auth_time !== "number" ||
        claims.auth_time - CLOCK_SKEW_SECONDS > nowSec)
    ) {
      throw new TokenError("auth_time in the future");
    }
    if (typeof claims.sub !== "string" || claims.sub.length === 0 || claims.sub.length > 128) {
      throw new TokenError("invalid sub");
    }

    return { uid: claims.sub, claims };
  }
}
