// Storage for users, contacts, invites, and live calls.
//
// STORAGE CHOICE
// --------------
// Users/contacts and invites live in JSON files, written atomically (temp file +
// rename) so a crash mid-write cannot corrupt them. Calls live in memory only.
//
// JSON files are the right call at this stage: a handful of users, a single Node
// process, and no dependency to install or native module to compile on the VM.
// They stop being the right call at roughly a few thousand users or the moment a
// second process needs write access - at which point this becomes SQLite and the
// interfaces below should survive the swap unchanged.
//
// Calls are deliberately NOT persisted: a call is only meaningful while both
// devices are connected, so losing them on restart is correct behaviour rather
// than data loss. Invites ARE persisted - a link shared over WhatsApp must still
// work after a server restart.

import crypto from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";

/** How long an unanswered call stays ringing before it is treated as missed. */
const RING_TIMEOUT_MS = 60_000;

/** How long a finished call is remembered, so clients can observe the outcome. */
const CALL_RETENTION_MS = 5 * 60_000;

/** Default invite lifetime. Long enough to sit unread in a chat for a while. */
export const INVITE_TTL_MS = 7 * 24 * 60 * 60 * 1000;

export const CallState = Object.freeze({
  RINGING: "ringing",
  ACTIVE: "active",
  DECLINED: "declined",
  ENDED: "ended",
  MISSED: "missed",
});

/**
 * Atomic JSON write: serialise to a temp file then rename over the target.
 * rename() is atomic within a filesystem, so a reader never sees a half-written
 * file and a crash cannot leave a truncated one.
 */
async function writeJsonAtomic(filePath, value) {
  await fs.mkdir(path.dirname(filePath), { recursive: true });
  const tmp = `${filePath}.tmp`;
  await fs.writeFile(tmp, JSON.stringify(value, null, 2), { mode: 0o600 });
  await fs.rename(tmp, filePath);
}

async function readJsonIfExists(filePath) {
  try {
    return JSON.parse(await fs.readFile(filePath, "utf8"));
  } catch (e) {
    if (e.code === "ENOENT") return null; // first run
    // A corrupt file must not silently become empty state.
    throw new Error(`could not load ${filePath}: ${e.message}`);
  }
}

/** Trims a user-supplied display name / alias to something safe to store. */
export function sanitiseName(value, max = 64) {
  if (typeof value !== "string") return null;
  // Strip control characters, collapse whitespace.
  const cleaned = value.replace(/[\u0000-\u001f\u007f]/g, "").replace(/\s+/g, " ").trim();
  return cleaned.length === 0 ? null : cleaned.slice(0, max);
}

export class UserStore {
  /** @param {string} filePath e.g. /var/lib/onlyme/users.json */
  constructor(filePath) {
    this.filePath = filePath;
    this.users = new Map();
    // Serialises writes; concurrent upserts would otherwise interleave and one
    // could clobber the other's snapshot.
    this.writeChain = Promise.resolve();
  }

  async load() {
    const parsed = await readJsonIfExists(this.filePath);
    if (!parsed) return;
    for (const [uid, rec] of Object.entries(parsed)) {
      // Older records predate contacts; normalise on load.
      this.users.set(uid, { contacts: {}, ...rec });
    }
  }

  #persist() {
    this.writeChain = this.writeChain.then(() =>
      writeJsonAtomic(this.filePath, Object.fromEntries(this.users)),
    );
    return this.writeChain;
  }

  get(uid) {
    return this.users.get(uid) ?? null;
  }

  has(uid) {
    return this.users.has(uid);
  }

  /**
   * Creates or updates a user. `uid` must already be a VERIFIED Firebase uid -
   * this class does no authentication of its own.
   *
   * Unspecified fields keep their previous value, so a caller updating only the
   * display name cannot accidentally wipe the device token. Clearing a token
   * therefore needs the explicit `clearFcmToken` flag rather than passing null.
   */
  async upsert(uid, { displayName, fcmToken, clearFcmToken = false } = {}) {
    const now = Date.now();
    const existing = this.users.get(uid);
    const rec = {
      uid,
      displayName: sanitiseName(displayName) ?? existing?.displayName ?? null,
      fcmToken: clearFcmToken ? null : (fcmToken ?? existing?.fcmToken ?? null),
      contacts: existing?.contacts ?? {},
      createdAt: existing?.createdAt ?? now,
      lastSeen: now,
    };
    this.users.set(uid, rec);
    await this.#persist();
    return rec;
  }

  async touch(uid) {
    const rec = this.users.get(uid);
    if (!rec) return null;
    rec.lastSeen = Date.now();
    await this.#persist();
    return rec;
  }

  count() {
    return this.users.size;
  }

  // --- Contacts ----------------------------------------------------------

  /**
   * Contacts of `uid`, resolved against the live user records so a contact's
   * display name stays current even if they rename themselves later.
   *
   * `alias` is what the owner chose; `displayName` is what the contact calls
   * themselves. The client shows alias if set, otherwise displayName.
   */
  listContacts(uid) {
    const owner = this.users.get(uid);
    if (!owner) return [];
    return Object.entries(owner.contacts ?? {})
      .map(([otherUid, entry]) => {
        const other = this.users.get(otherUid);
        return {
          uid: otherUid,
          alias: entry.alias ?? null,
          displayName: other?.displayName ?? null,
          createdAt: entry.createdAt ?? 0,
          // Whether they can currently be rung at all.
          reachable: Boolean(other?.fcmToken),
        };
      })
      .sort((a, b) => {
        const an = (a.alias ?? a.displayName ?? a.uid).toLowerCase();
        const bn = (b.alias ?? b.displayName ?? b.uid).toLowerCase();
        return an.localeCompare(bn);
      });
  }

  isContact(ownerUid, otherUid) {
    return Boolean(this.users.get(ownerUid)?.contacts?.[otherUid]);
  }

  /**
   * Links two users as each other's contact.
   *
   * Mutual by design: an invite is an introduction, so both sides end up able to
   * call each other. A one-way link would let someone add you silently.
   *
   * Each side's default alias is the other's own display name, which the owner
   * can override later without affecting the other person.
   *
   * @returns {{created: boolean}} false when they were already linked
   */
  async linkMutual(uidA, uidB) {
    if (uidA === uidB) throw new Error("cannot link a user to themselves");
    const a = this.users.get(uidA);
    const b = this.users.get(uidB);
    if (!a || !b) throw new Error("both users must be registered");

    const now = Date.now();
    const already = Boolean(a.contacts?.[uidB]) && Boolean(b.contacts?.[uidA]);

    a.contacts ??= {};
    b.contacts ??= {};
    a.contacts[uidB] ??= { alias: b.displayName ?? null, createdAt: now };
    b.contacts[uidA] ??= { alias: a.displayName ?? null, createdAt: now };

    await this.#persist();
    return { created: !already };
  }

  /** Renames one of the owner's own contacts. Does not affect the other user. */
  async setAlias(ownerUid, otherUid, alias) {
    const owner = this.users.get(ownerUid);
    const entry = owner?.contacts?.[otherUid];
    if (!entry) return null;
    entry.alias = sanitiseName(alias);
    await this.#persist();
    return entry;
  }

  /**
   * Removes a contact for the owner only.
   *
   * Deliberately one-sided: removing someone from your list should not reach
   * into their device and delete you.
   */
  async removeContact(ownerUid, otherUid) {
    const owner = this.users.get(ownerUid);
    if (!owner?.contacts?.[otherUid]) return false;
    delete owner.contacts[otherUid];
    await this.#persist();
    return true;
  }
}

export class InviteStore {
  constructor(filePath, { now = () => Date.now() } = {}) {
    this.filePath = filePath;
    this.invites = new Map();
    this.now = now;
    this.writeChain = Promise.resolve();
  }

  async load() {
    const parsed = await readJsonIfExists(this.filePath);
    if (!parsed) return;
    for (const [code, rec] of Object.entries(parsed)) {
      this.invites.set(code, rec);
    }
  }

  #persist() {
    this.writeChain = this.writeChain.then(() =>
      writeJsonAtomic(this.filePath, Object.fromEntries(this.invites)),
    );
    return this.writeChain;
  }

  /**
   * Creates an invite code.
   *
   * 16 random bytes as base64url: 128 bits of entropy in 22 characters, which is
   * short enough for a tidy link and far too large to guess. The code IS the
   * credential - anyone holding it can become a contact of the inviter - so it
   * must never be derived from the uid or a counter.
   */
  async create({ inviterUid, ttlMs = INVITE_TTL_MS }) {
    if (!inviterUid) throw new Error("inviterUid required");
    const code = crypto.randomBytes(16).toString("base64url");
    const createdAt = this.now();
    const invite = {
      code,
      inviterUid,
      createdAt,
      expiresAt: createdAt + ttlMs,
      acceptedBy: null,
      acceptedAt: null,
    };
    this.invites.set(code, invite);
    await this.#persist();
    return invite;
  }

  get(code) {
    if (typeof code !== "string" || code.length === 0) return null;
    return this.invites.get(code) ?? null;
  }

  isExpired(invite) {
    return this.now() >= invite.expiresAt;
  }

  async markAccepted(code, uid) {
    const invite = this.invites.get(code);
    if (!invite) return null;
    invite.acceptedBy = uid;
    invite.acceptedAt = this.now();
    await this.#persist();
    return invite;
  }

  /** Drops expired invites so the file cannot grow without bound. */
  async sweep() {
    let removed = 0;
    for (const [code, invite] of this.invites) {
      // Keep accepted invites briefly so a repeat tap is still recognised as
      // "already accepted" rather than "invalid code".
      const staleCutoff = invite.expiresAt + 24 * 60 * 60 * 1000;
      if (this.now() > staleCutoff) {
        this.invites.delete(code);
        removed++;
      }
    }
    if (removed > 0) await this.#persist();
    return removed;
  }

  count() {
    return this.invites.size;
  }
}

export class CallStore {
  constructor({ now = () => Date.now() } = {}) {
    this.calls = new Map(); // callId -> call
    this.now = now;
  }

  /**
   * Creates a call with a server-generated room name.
   *
   * The room name is 128 bits of randomness and is NEVER supplied by a client.
   * That is the property that makes eavesdropping infeasible: even a caller with
   * a valid account cannot ask to be put into someone else's room, and the name
   * cannot be guessed.
   */
  create({ callerUid, calleeUid }) {
    if (!callerUid || !calleeUid) throw new Error("callerUid and calleeUid required");
    if (callerUid === calleeUid) throw new Error("cannot call yourself");

    const callId = crypto.randomBytes(16).toString("hex");
    // Keep within NAME_PATTERN (^[A-Za-z0-9_-]{1,64}$): 5 + 32 = 37 chars.
    const room = `call_${crypto.randomBytes(16).toString("hex")}`;
    const call = {
      callId,
      room,
      callerUid,
      calleeUid,
      state: CallState.RINGING,
      createdAt: this.now(),
      updatedAt: this.now(),
    };
    this.calls.set(callId, call);
    return call;
  }

  get(callId) {
    const call = this.calls.get(callId);
    if (!call) return null;
    this.#expireIfStale(call);
    return call;
  }

  /** Calls currently ringing for this user, as the callee. */
  pendingFor(uid) {
    const out = [];
    for (const call of this.calls.values()) {
      this.#expireIfStale(call);
      if (call.calleeUid === uid && call.state === CallState.RINGING) {
        out.push(call);
      }
    }
    return out.sort((a, b) => a.createdAt - b.createdAt);
  }

  /** True only if this uid is one of the two parties on the call. */
  isParticipant(call, uid) {
    return call.callerUid === uid || call.calleeUid === uid;
  }

  transition(call, state) {
    call.state = state;
    call.updatedAt = this.now();
    return call;
  }

  #expireIfStale(call) {
    if (
      call.state === CallState.RINGING &&
      this.now() - call.createdAt > RING_TIMEOUT_MS
    ) {
      call.state = CallState.MISSED;
      call.updatedAt = this.now();
    }
  }

  /** Drops long-finished calls so the map cannot grow without bound. */
  sweep() {
    const cutoff = this.now() - CALL_RETENTION_MS;
    let removed = 0;
    for (const [id, call] of this.calls) {
      this.#expireIfStale(call);
      const finished =
        call.state !== CallState.RINGING && call.state !== CallState.ACTIVE;
      if (finished && call.updatedAt < cutoff) {
        this.calls.delete(id);
        removed++;
      }
    }
    return removed;
  }

  count() {
    return this.calls.size;
  }
}
