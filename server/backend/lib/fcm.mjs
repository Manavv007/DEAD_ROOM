// Firebase Cloud Messaging sender, zero dependencies.
//
// WHY NOT THE OLD "SERVER KEY"
// ---------------------------
// The legacy FCM HTTP API authenticated with a static server key. It is retired.
// The v1 API requires a real OAuth2 access token, obtained by signing a JWT with
// a service-account private key and exchanging it at Google's token endpoint.
// That is all doable with node:crypto, so this stays dependency-free rather than
// pulling in firebase-admin (which is large and drags in gRPC).
//
// SECRET HANDLING
// ---------------
// The service-account JSON contains a private key that can send push messages as
// this project. It lives ONLY on the VM at a root-owned path readable by the
// service user, is referenced by env var, and must never enter the repo.
//
// Access tokens last an hour, so one is cached and reused rather than minting a
// fresh JWT per call.

import crypto from "node:crypto";
import fs from "node:fs/promises";

const TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token";
const SCOPE = "https://www.googleapis.com/auth/firebase.messaging";

/** Refresh slightly early so a request never races the expiry. */
const EXPIRY_MARGIN_MS = 60_000;

const b64url = (buf) =>
  Buffer.from(buf)
    .toString("base64")
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");

/** Raised when FCM reports the device token is dead and should be forgotten. */
export class UnregisteredDeviceError extends Error {
  constructor(message) {
    super(message);
    this.name = "UnregisteredDeviceError";
  }
}

export class FcmSender {
  /**
   * @param {object} opts
   * @param {object} opts.serviceAccount parsed service-account JSON
   * @param {Function} [opts.fetchImpl] injectable for tests
   * @param {() => number} [opts.now] injectable clock (ms)
   * @param {object} [opts.logger]
   */
  constructor({ serviceAccount, fetchImpl = fetch, now = () => Date.now(), logger = console }) {
    const required = ["client_email", "private_key", "project_id"];
    for (const k of required) {
      if (!serviceAccount?.[k]) {
        throw new Error(`service account JSON is missing "${k}"`);
      }
    }
    this.sa = serviceAccount;
    this.fetchImpl = fetchImpl;
    this.now = now;
    this.logger = logger;
    this.accessToken = null;
    this.accessTokenExpiresAt = 0;
    this.inflight = null;
  }

  /** Loads a sender from a service-account JSON file, or null if unset/missing. */
  static async fromFile(filePath, opts = {}) {
    if (!filePath) return null;
    try {
      const raw = await fs.readFile(filePath, "utf8");
      return new FcmSender({ serviceAccount: JSON.parse(raw), ...opts });
    } catch (e) {
      throw new Error(`could not load FCM service account from ${filePath}: ${e.message}`);
    }
  }

  get projectId() {
    return this.sa.project_id;
  }

  async #getAccessToken() {
    if (this.accessToken && this.now() < this.accessTokenExpiresAt - EXPIRY_MARGIN_MS) {
      return this.accessToken;
    }
    if (this.inflight) return this.inflight;

    this.inflight = this.#mintAccessToken().finally(() => {
      this.inflight = null;
    });
    return this.inflight;
  }

  async #mintAccessToken() {
    const iat = Math.floor(this.now() / 1000);
    const assertion = this.#signJwt({
      iss: this.sa.client_email,
      scope: SCOPE,
      aud: TOKEN_ENDPOINT,
      iat,
      exp: iat + 3600,
    });

    const body = new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion,
    });

    const res = await this.fetchImpl(TOKEN_ENDPOINT, {
      method: "POST",
      headers: { "content-type": "application/x-www-form-urlencoded" },
      body: body.toString(),
    });

    const text = await res.text();
    if (!res.ok) {
      throw new Error(`token exchange failed (HTTP ${res.status}): ${text}`);
    }
    const json = JSON.parse(text);
    if (!json.access_token) {
      throw new Error("token exchange returned no access_token");
    }
    this.accessToken = json.access_token;
    this.accessTokenExpiresAt = this.now() + (json.expires_in ?? 3600) * 1000;
    return this.accessToken;
  }

  #signJwt(claims) {
    const header = { alg: "RS256", typ: "JWT" };
    const signingInput = `${b64url(JSON.stringify(header))}.${b64url(JSON.stringify(claims))}`;
    const signature = crypto.sign(
      "RSA-SHA256",
      Buffer.from(signingInput),
      this.sa.private_key,
    );
    return `${signingInput}.${b64url(signature)}`;
  }

  /**
   * Sends a data-only high-priority message.
   *
   * Data-only (no `notification` block) is deliberate: the app builds the
   * incoming-call UI itself, so it can ring, show caller details, and offer
   * accept/decline. A `notification` payload would instead be drawn by the OS
   * and would not reach the app's code while backgrounded.
   *
   * @param {string} deviceToken FCM registration token
   * @param {Record<string,string>} data all values must be strings
   * @param {number} [ttlSeconds] drop the message if undelivered by then
   * @throws {UnregisteredDeviceError} when the token is dead
   */
  async send(deviceToken, data, ttlSeconds = 60) {
    if (!deviceToken) throw new Error("deviceToken required");

    const accessToken = await this.#getAccessToken();
    const url = `https://fcm.googleapis.com/v1/projects/${this.projectId}/messages:send`;

    // FCM requires every data value to be a string.
    const stringData = Object.fromEntries(
      Object.entries(data).map(([k, v]) => [k, String(v)]),
    );

    const message = {
      token: deviceToken,
      data: stringData,
      android: {
        // "high" is what allows the message to wake a dozing device. A normal
        // priority data message can be delayed indefinitely, which for a ringing
        // call is the same as never arriving.
        priority: "high",
        ttl: `${ttlSeconds}s`,
      },
    };

    const res = await this.fetchImpl(url, {
      method: "POST",
      headers: {
        authorization: `Bearer ${accessToken}`,
        "content-type": "application/json",
      },
      body: JSON.stringify({ message }),
    });

    const text = await res.text();
    if (res.ok) return JSON.parse(text);

    // A device that has been wiped, reinstalled, or had data cleared reports
    // UNREGISTERED. Callers should forget the token instead of retrying forever.
    if (res.status === 404 || text.includes("UNREGISTERED") || text.includes("NOT_FOUND")) {
      throw new UnregisteredDeviceError(`device token no longer valid: ${text}`);
    }
    throw new Error(`FCM send failed (HTTP ${res.status}): ${text}`);
  }
}
