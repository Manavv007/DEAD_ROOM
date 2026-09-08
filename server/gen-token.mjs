// Zero-dependency LiveKit access-token generator (CLI).
//
// The actual JWT minting lives in backend/lib/mint-token.mjs so that this tool
// and the deployed /token endpoint produce identical grants. Keeping one
// implementation means a change to the grant shape can't silently diverge
// between "tokens I minted by hand" and "tokens the app fetched".
//
// Usage:
//   LIVEKIT_API_KEY=onlyme \
//   LIVEKIT_API_SECRET=<paste the secret from /etc/livekit.yaml on the VM> \
//   node gen-token.mjs <room> <identity> [hoursValid]
//   node gen-token.mjs call-room-42 alice
//
// For LAN testing against the local --dev server, the devkey/secret defaults
// below are fine. For the deployed VPS, DO NOT put the real API secret in this
// file - read it from your shell environment. The deployed secret lives in
// /etc/livekit.yaml on the VM and rotates there, not here.
//
// Keys must match what the server was started with.

import { mintToken } from "./backend/lib/mint-token.mjs";

const API_KEY = process.env.LIVEKIT_API_KEY || "devkey";
const API_SECRET = process.env.LIVEKIT_API_SECRET || "secret";

const room = process.argv[2] || "phase05";
const identity = process.argv[3] || "user";
const hours = Number(process.argv[4] || 12);

try {
  const { token } = mintToken({
    apiKey: API_KEY,
    apiSecret: API_SECRET,
    room,
    identity,
    ttlSeconds: hours * 3600,
  });
  process.stdout.write(`${token}\n`);
} catch (err) {
  process.stderr.write(`gen-token failed: ${err.message}\n`);
  process.exit(1);
}
