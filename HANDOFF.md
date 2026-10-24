# OnlyMe — Agent Handoff Document

**Last updated:** 2026-09-08  
**Project stage:** Phase 3 complete (VPS). **Phase 4 steps 1–2 complete** — authenticated call signalling with Google Sign-In, server-created rooms, and FCM ringing, all verified on two real phones. Remaining: dialer UI/contacts, foreground service, TURN.

---

## What This Is

A **P2P-feel voice calling app** (Android, Kotlin) that *actually* runs through an SFU (LiveKit). The pitch: WhatsApp audio quality without the WhatsApp account requirement, plus on-device AI noise removal that works on budget hardware.

**Current state — this works end to end on two real phones over the public internet:**

1. Sign in with Google
2. Each phone shows its own user ID; paste the other person's in to pair
3. Call → **the other phone rings properly**: looping ringtone, repeating vibration, full-screen over the lock screen, Answer/Decline
4. Answer → talk, with RNNoise removing background noise from the outgoing mic, toggleable mid-call
5. Decline / hang up / no answer are all reported to the other side

**What is still missing:** a real dialer (pairing is copy-paste user IDs, not contacts or invite links), a foreground service (so a call dies if Android kills the app), and TURN (so ~10% of networks won't connect).

**Core constraint that shapes everything:** must run well on budget Android hardware (Redmi A4 5G tier: MediaTek G81, 4 GB RAM, no NPU) over congested Indian mobile networks. That rules out heavy models, WebRTC defaults that assume broadband, and any design that needs low-latency guarantees.

---

## The Architecture (Why It Is This Way)

### SFU, Not P2P

We use LiveKit (an SFU) even though the product is billed as "peer to peer." Direct P2P on mobile is a minefield:

- **NAT traversal fails ~15% of the time** on carrier-grade NAT, and when it fails the call just won't connect — no fallback, no error the user understands
- STUN/TURN relay adds complexity and cost, and you still need a signaling server
- Both peers must be online simultaneously for discovery — no offline ringing

With an SFU, both phones make **outbound connections to the server**, so NAT/firewalls stop being a problem. The server also handles:

- **Opus transcoding** when peers have different capabilities (we don't use this yet, but it's why you can't just swap in a dumb relay)
- **Simulcast** for group calls (future)
- **Recording/compliance** hooks if we ever need them

Trade: you pay $4–5/month for a VPS instead of zero. But the reliability delta is worth it — a call that doesn't connect 15% of the time isn't a product.

### RNNoise via JNI, Not ONNX Runtime

The initial plan said "RNNoise via ONNX Runtime." That was a conflation — RNNoise is **C source from xiph/rnnoise**, not an ONNX model. We compile it as a native lib (`librnnoise_jni.so`) and call it via JNI.

Why not ONNX Runtime or another model?

- RNNoise is **480 samples = 10 ms @ 48 kHz**, exactly what WebRTC delivers — no resampling, no format conversion, no frame-size mismatch
- GTCRN and similar are **16 kHz models**, so every frame needs 48k→16k→48k resampling, which adds latency and permanently discards the high band unless you get clever
- DeepFilterNet3 is better quality but **30–40 ms** and heavier CPU — that's the "Studio Mode" tier we deferred, not the always-on baseline
- RNNoise is **battle-tested** on exactly this use case (VoIP on weak hardware) and the performance is known

RNNoise's weights (`rnnoise_data.c`, 76 MB of generated C) are too big for git, so they're fetched on demand via `tools/fetch-rnnoise-model.ps1` with a checksum-pinned download. There's also a `rnnoise_data_little.c` (30 MB) with byte-identical architecture — if APK size becomes a problem, that's a drop-in replacement.

### The Injection Point: `AudioBufferCallback`, Not `capturePostProcessor`

The original plan said inject via `AudioProcessingController.capturePostProcessor`. **That is the wrong hook.** WebRTC's APM internally splits 48 kHz audio into 3 sub-bands, and `processAudio(numBands, numFrames, buffer)` can hand you band-split data. RNNoise expects single-band PCM; feeding it split bands corrupts the audio.

**Actual hook:** `LocalAudioTrack.setAudioBufferCallback(AudioBufferCallback)`. Its `onBuffer` docs explicitly say "Changes to this buffer will be published on the audio track", and it delivers **raw AudioRecord PCM** (mono, 48 kHz, PCM-16) **before** WebRTC's APM and before Opus encoding. RNNoise processes in place — no copies, no allocations in the hot path.

**Critical detail:** LiveKit enables WebRTC's own noise suppressor by default. Running both would stack two suppressors and degrade quality (every NS model assumes raw input). We disable WebRTC's NS via:

```kotlin
track.applyOptions(
    LocalAudioTrackOptions(
        noiseSuppression = false,  // OFF — avoid double-suppression
        echoCancellation = true,   // keep AEC/AGC; RNNoise doesn't replace them
        autoGainControl = true,
        highPassFilter = true,
        typingNoiseDetection = true,
    )
)
```

AEC and AGC intentionally stay on. RNNoise removes background noise; it does not suppress echo or level-match the mic.

### Auth: the client is never trusted for identity

The app **cannot** mint LiveKit tokens and **cannot** choose a room name. There is no shared
secret in the APK at all.

```
Google Sign-In  ->  Firebase ID token (RS256, ~1h)
                    |
                    v  Authorization: Bearer <idToken>
              backend verifies the signature against Google's published public keys,
              then takes the user's identity from the verified `sub` claim
                    |
                    v
              /call/initiate  ->  server generates a 128-bit random room name,
                                  mints a LiveKit token scoped to that ONE call
                                  and ONE participant, and pushes a ring to the callee
```

Two properties carry the security, and both are enforced server-side:

1. **Clients cannot name rooms.** Only `/call/initiate` creates them. No endpoint will mint a
   token for an arbitrary room, so a modified or decompiled client has nothing extra to ask
   for.
2. **Tokens are scoped to one call and one participant.** The callee's token comes only from
   `/call/accept`, and only when the verified uid matches that call's `calleeUid`.

An earlier design guarded a `/token` endpoint with a pre-shared key baked into the APK, and
let the client name the room. That was a real eavesdropping hole: the key was extractable by
decompiling the app, room names were guessable, and **a LiveKit token *is* authorization** —
there is no second check. That endpoint is deleted, not deprecated.

Sign-in uses **Google Sign-In via Credential Manager** (the old `GoogleSignInClient` is
deprecated). The backend verifier is deliberately provider-agnostic — Firebase issues the same
ID token shape for email/password, Google, or phone auth — so sign-in methods can be added or
swapped with **zero backend changes**.

Known accepted gap: **no revocation check.** Firebase ID tokens live ~1 hour and are not
checked against Google's revocation list, so a disabled account keeps access for at most that
long. Fine while tokens only start and accept calls.

### Ringing: the push is a doorbell, not a key

`/call/initiate` sends a **high-priority, data-only** FCM message. Both adjectives matter:

- **High priority** is what wakes a dozing phone. Normal priority can be delayed
  indefinitely, which for a ringing call is the same as never arriving.
- **Data-only** (no `notification` block) means the message reaches the app's code rather than
  being drawn by the OS, which is the only way to ring with caller details and offer
  Answer/Decline.

**The push contains no room name and no LiveKit token** — only who is calling and which call.
Push payloads pass through Google and persist in notification history and logs, so they are
treated as readable. Credentials still require an authenticated `/call/accept`. There is a
test that string-searches the whole serialised payload to prove neither leaks.

A failed push **never fails the call**: the caller still connects, only ringing degrades, and
the response says which happened (`pushed: true/false` plus a reason).

**Actual ringing is driven by the app, not the notification.** A notification's sound and
vibration each fire exactly once, which is why an early version buzzed once and went silent.
`push/Ringer.kt` loops the ringtone (`MediaPlayer.isLooping`) and repeats the vibration
(`createWaveform(pattern, repeat = 0)`), so the notification channel is deliberately
**silent** — otherwise both would play and overlap.

---

## File Map (Where Things Live)

```
OnlyMe/
├─ android/app/src/main/
│  ├─ cpp/
│  │  ├─ CMakeLists.txt              Native build (rnnoise_jni SHARED)
│  │  ├─ rnnoise_jni.c               JNI shim: nativeCreate/Destroy/Process
│  │  └─ rnnoise/                    Vendored xiph/rnnoise + weights (gitignored)
│  │     ├─ include/rnnoise.h
│  │     ├─ src/*.{c,h}              C sources + rnnoise_data.c (76MB, fetched)
│  │     └─ src/x86/*.h              Headers only (needed even on ARM)
│  ├─ java/com/onlyme/call/
│  │  ├─ MainActivity.kt             Sign-in, place/accept/decline/hang-up, AI toggle, stats
│  │  ├─ auth/
│  │  │  └─ GoogleAuth.kt            Credential Manager sign-in -> Firebase -> ID tokens
│  │  ├─ net/
│  │  │  ├─ BackendClient.kt         All API calls, Bearer token per request
│  │  │  └─ Backend.kt               Builds a client outside an Activity (push service)
│  │  ├─ push/
│  │  │  ├─ CallMessagingService.kt  Receives FCM, rings; registers rotated tokens
│  │  │  ├─ IncomingCallNotifier.kt  Silent channel + full-screen intent + actions
│  │  │  ├─ Ringer.kt                Looping ringtone + repeating vibration
│  │  │  └─ CallActionReceiver.kt    Decline straight from the notification
│  │  └─ audio/
│  │     ├─ RnnoiseNative.kt         JNI bindings (loadLibrary guarded)
│  │     └─ RnnoiseDenoiser.kt       AudioBufferCallback, format validation
│  ├─ google-services.json           Firebase config (project onlyme-76f46)
│  └─ res/
│     ├─ layout/activity_main.xml    Account, call-to, incoming, in-call, advanced
│     └─ values/strings.xml
├─ server/
│  ├─ backend/                       THE BACKEND (deployed to the VM)
│  │  ├─ server.mjs                  Env wiring + listen only
│  │  ├─ lib/app.mjs                 All routing, call state machine, ringing
│  │  ├─ lib/verify-firebase.mjs     Firebase ID token verification (RS256)
│  │  ├─ lib/fcm.mjs                 FCM v1 sender (OAuth2 via service account)
│  │  ├─ lib/store.mjs               UserStore (atomic JSON) + CallStore (in-memory)
│  │  ├─ lib/mint-token.mjs          Shared LiveKit JWT minting
│  │  ├─ test/verify-firebase.test.mjs   15 tests, mostly attacks
│  │  ├─ test/app.test.mjs               19 tests, mostly attacks
│  │  ├─ test/fcm.test.mjs               12 tests, incl. payload-leak check
│  │  ├─ onlyme-backend.service      systemd unit (hardened, unprivileged user)
│  │  └─ provision-vm.sh             Idempotent installer, run on the VM
│  ├─ livekit-server.exe             LiveKit SFU (1.13.5) — Windows x64, LAN dev only
│  ├─ start-server.ps1               PowerShell launcher for LAN dev (--dev mode)
│  ├─ run-server.cmd                 cmd wrapper (takes --node-ip as argv[1])
│  ├─ gen-token.mjs                  CLI token minting (imports backend/lib/mint-token.mjs)
│  ├─ install-and-launch.ps1         adb install + launch (LEGACY: pre-auth flow)
│  └─ token-alice.txt, token-bob.txt Minted JWTs (gitignored)
├─ tools/
│  ├─ fetch-rnnoise-model.ps1        Downloads + verifies rnnoise_data.c (sha256)
│  ├─ install-ndk.cmd                Installs NDK + CMake (one-time, detached)
│  └─ gradle-8.13/                   Vendored Gradle (re-downloadable)
├─ build.ps1                         Gradle wrapper (sets JAVA_HOME, runs task)
├─ PROJECT-UNDERSTANDING.md          Original requirements + cost estimate
├─ HANDOFF.md                        This file
├─ onlyme-new.pem                    SSH key for the Azure VM (gitignored, rotate via portal)
```

**Production infrastructure (not in the repo):**

- Azure VM `onlyme-vm` in Central India, IP `4.187.239.242` (static, zone-redundant)
- Domain `onlyme-manav.duckdns.org` (DuckDNS, A record pinned to the VM)
- TURN domain planned: `turn-onlyme-manav.duckdns.org` (DuckDNS, same VM IP)
- Caddy on the VM terminates TLS and path-routes to LiveKit **and the backend**
- LiveKit config at `/etc/livekit.yaml`, systemd unit at `/etc/systemd/system/livekit.service`
- Backend at `/opt/onlyme-backend/`, secrets in `/etc/onlyme-backend.env`, FCM service account at `/etc/onlyme-fcm-sa.json`, state in `/var/lib/onlyme/users.json`
- **Firebase project `onlyme-76f46`** — Google Sign-In enabled, Android app `com.onlyme.call`

**Credentials — all deliberately OUTSIDE the repo, in `C:\Users\Manav\Downloads\only-me-creds\`:**

| File | Purpose |
|---|---|
| `onlyme-key.pem` | SSH to the Azure VM |
| `onlyme-fcm-service-account.json` | Sends FCM push as the project |

The service-account JSON was originally saved into the repo root and was **not** gitignored.
It has been moved out, and `.gitignore` now also covers `*adminsdk*.json`,
`*service-account*.json`, and `onlyme-*-firebase-*.json` as a backstop. On the VM it is
`root:onlyme` mode `0640` — verified readable by the service user and not by anyone else.

**Firebase facts you will need:**

- Project ID: **`onlyme-76f46`** (lowercase — Firebase IDs cannot contain capitals)
- Web OAuth client is exposed to code as `R.string.default_web_client_id`, generated by the
  google-services plugin from `google-services.json`. **Never hardcode it.**
- Debug keystore SHA-1 **must be registered** on the Firebase project or Google Sign-In fails
  with `DEVELOPER_ERROR`:
  ```
  SHA-1    15:84:9C:C0:3E:5D:65:63:23:5C:C0:B5:F1:73:8B:97:A7:94:2A:91
  SHA-256  97:82:72:41:DB:32:AC:B5:6C:AF:E3:61:04:B1:BF:98:48:57:92:3A:F6:1F:EE:B6:4F:30:B0:B4:05:99:D5:16
  ```
  From `C:\Users\BAPS\.android\debug.keystore` (alias `androiddebugkey`, storepass `android`).
  **A release build needs its own release-keystore SHA-1 added too.**

**What's gitignored (must fetch/build):**

- `android/app/src/main/cpp/rnnoise/src/rnnoise_data.{c,h}` — 76 MB of weights
- `tools/gradle-8.13/`, `tools/cmdline-tools/`, `tools/rnnoise-stage/` — ~275 MB of vendored toolchain
- `server/token-*.txt` — minted JWTs
- `*.pem`, `*adminsdk*.json`, `*service-account*.json` — credentials

**What's checked in:**

- The entire RNNoise C source *except* the weights
- All Kotlin + native bridge code
- All server-side scripts (`gen-token.mjs`, `start-server.ps1`, `run-server.cmd`, `install-and-launch.ps1`)
- All docs (`PROJECT-UNDERSTANDING.md`, `HANDOFF.md`, `RESEARCH.md`)

---

## How to Build and Test

### One-Time Setup

1. **Install prerequisites on the dev laptop:**
   - Android Studio (for JDK, bundled at `C:\Program Files\Android\Android Studio\jbr`)
   - Android SDK (via Studio or standalone, `ANDROID_HOME` env var)
   - NDK + CMake: run `tools\install-ndk.cmd` (installs NDK 27.3 + CMake 3.22.1)

2. **Fetch RNNoise weights:**
   ```powershell
   .\tools\fetch-rnnoise-model.ps1
   ```
   Downloads `rnnoise_data-<hash>.tar.gz` (59 MB), verifies sha256, extracts to `android/app/src/main/cpp/rnnoise/src/`.

3. **VM access:** SSH key in repo root (`onlyme-new.pem`, gitignored). If `Permission denied (publickey)`, rotate via Azure Portal → VM → Connect → SSH.

### Build the APK

```powershell
.\build.ps1 assembleDebug
```

Output: `android/app/build/outputs/apk/debug/app-debug.apk` (~33 MB, arm64-v8a only).

**Build notes:**

- NDK compile takes ~1.5 min on first build (76 MB of weight tables). Incremental is fast.
- `rnnoise_data.c` is compiled at `-O0` (build speed) while the rest is `-O3`
- We ship arm64-v8a only (dev choice). Add `armeabi-v7a` to `abiFilters` before shipping to 32-bit devices.
- Harmless CMake warning: `[CXX5304] SDK XML version 4 vs understands up to 3`

### Run a Test Call (two phones, any network)

1. **Start the VM (if stopped):**
   ```powershell
   az vm start --resource-group onlyme-rg --name onlyme-vm
   ```
   It is stopped most nights by the 23:00 IST auto-shutdown. Boot takes 1–2 minutes; until it
   finishes you get TLS handshake failures and SSH timeouts, which look like an outage but are
   not.

2. **Verify the backend:**
   ```powershell
   curl.exe -s -w " [%{http_code}]" https://onlyme-manav.duckdns.org/healthz
   ```
   Expect `{"ok":true,"uptimeSeconds":N,"users":N,"calls":N} [200]`. That one call proves DNS,
   TLS, Caddy, and the backend. Then confirm auth is enforced:
   ```powershell
   curl.exe -s -o NUL -w "%{http_code}" https://onlyme-manav.duckdns.org/me   # expect 401
   ```

3. **Build and install.** Note the two phones need different methods:
   ```powershell
   .\build.ps1 assembleDebug
   $adb = "C:\Users\BAPS\AppData\Local\Android\Sdk\platform-tools\adb.exe"
   $apk = ".\android\app\build\outputs\apk\debug\app-debug.apk"

   # OnePlus (ColorOS) - direct install works
   & $adb -s 5LMN8XUWQCU8EA59 install -r $apk

   # Redmi Note 12 Pro (MIUI) - `adb install` is BLOCKED; use this instead
   & $adb -s y9hyy5mva65pcqqw push $apk /data/local/tmp/onlyme.apk
   & $adb -s y9hyy5mva65pcqqw shell pm install -r /data/local/tmp/onlyme.apk
   & $adb -s y9hyy5mva65pcqqw shell rm -f /data/local/tmp/onlyme.apk
   ```

4. **On each phone:** open the app, allow **notifications** (Android 13+, or nothing will
   ring), then **Sign in with Google** using a *different* account on each. Look for
   `Registered. You can be called, and your phone will ring.`

5. **Pair them:** each phone displays its own user ID under Account. Paste the other phone's
   ID into **"Call this user ID"**. (Current test identities: Kavy
   `r2SDSoBxaeaz1CxyxI2Wiktthg92`, Manav `Ei7z0aWPHkhqBHjSJ4662ca1zNm1`.)

6. **Place the call.** For a proper test, **lock the callee's screen first** — that exercises
   the full-screen intent. Expect a continuous ringtone and repeating vibration, over the lock
   screen, with Answer and Decline.

7. **Verify RNNoise engaged:**
   ```powershell
   & $adb -s <SERIAL> logcat -d | Select-String "RnnoiseDenoiser|RnnoiseJni"
   ```
   Should show:
   ```
   RnnoiseJni: rnnoise created, frame size 480
   RnnoiseDenoiser: RNNoise ready: 48000Hz mono, frame=480
   ```
   If you see `passing audio through unprocessed: <reason>`, the format didn't match. RNNoise
   **never crashes** — it validates and bypasses, so a silent bypass is a real failure mode.

8. **Check server state:**
   ```bash
   sudo journalctl -u onlyme-backend -f          # registrations, calls, pushes
   sudo journalctl -u livekit -f                 # participants joining
   sudo cut -c1-50 /var/lib/onlyme/users.json    # who is registered, tokens truncated
   ```
   A user with `"fcmToken": null` **cannot be rung** — they only receive calls while the app is
   open and polling.

**Debug path without accounts:** `gen-token.mjs` still mints a LiveKit token directly if you
have the API secret from `/etc/livekit.yaml`. Useful for testing LiveKit independently of the
backend, but the app no longer has a paste-a-token field.

### LAN-only test (legacy, for when the VM is down)

If the VM is stopped and you want to test from the laptop:

```powershell
cd server
.\start-server.ps1   # auto-detects LAN IP, runs --dev mode
```

Override the URL field in the app to `ws://<your-LAN-IP>:7880` (the default is the VPS). Tokens minted locally will use the `devkey/secret` defaults of `gen-token.mjs`, which is what the LAN server expects.

---

## Phase Status and What's Left

### ✅ Phase 0.5: Audio Path Verification (DONE)

Proved end-to-end audio works: two phones in the same room, manual URL + token entry, raw mic → LiveKit → speaker. No AI, no UI.

### ✅ Phase 2: On-Device AI Noise Suppression (DONE)

RNNoise compiled as a native lib, hooked into the mic capture path, with an A/B toggle. Verified on OnePlus CPH2401 and Redmi Note 12 Pro:

- `RNNoise ready: 48000Hz mono, frame=480` in logcat
- 11,454+ frames processed in a 2-minute call → continuous processing, not just init
- Audible difference on/off confirmed by the user
- No crashes, no bypass warnings, no format mismatches

**Known measurement (Redmi Note 12 Pro as hotspot, both phones on it):**

| Metric | Value |
|---|---|
| Path RTT | 5–8 ms |
| Network jitter | 33–42 ms |
| Jitter buffer delay | 262 ms (session avg) |
| Packet loss | 13 pkts / 0.77% concealed |
| RNNoise cost | ~10 ms |

The 262 ms jitter buffer is the dominant latency term. That's WebRTC deliberately holding audio to survive the 40 ms of jitter — roughly 3× jitter plus margin. The jitter comes from every packet crossing Wi-Fi twice through a budget phone acting as the AP. On a wired LAN jitter would be <5 ms and the buffer would shrink to ~50 ms.

**After VPS deployment (Sept 2026)**, the jitter collapsed because the network path is clean:

| Metric | LAN (Redmi as AP) | VPS (Central India Azure) |
|---|---|---|
| Network jitter | 33–42 ms | 9 ms |
| Jitter buffer (4s delta) | 262 ms (session avg) | 119 ms |
| Path RTT | 5–8 ms | 49–53 ms |
| Packet loss | 13 pkts / 0.77% | 0 |
| RNNoise frames / 3 min | 11,454 | 9,183 |

**Conclusion:** the "is latency acceptable" question from the original Phase 2 measurement is empirically answered **yes**. ~140 ms jitter buffer + 50 ms RTT = sub-200 ms total over the public internet, on phones in India. The pessimistic 262 ms figure was a measurement-setup artifact (a budget phone acting as a Wi-Fi AP), not the audio pipeline.

**Critical caveat on those measurements:** `jitterBufferDelay / EmittedCount` is a **cumulative session average**, so a rough first few seconds inflates it permanently. The current build samples a 4-second delta to report what the buffer is doing *right now* — see the "JITTER BUFFER NOW" line in stats output. The LAN measurement above was taken before that fix landed; the VPS measurement uses it.

### ❌ Phase 1: Dialer UI (NOT STARTED)

Currently you type `wss://onlyme-manav.duckdns.org` (URL is now the default; LAN testing still possible by editing the field) and paste a token into both phones. The real thing needs:

- Contact list (local only, no server sync initially)
- "Call" button that:
  - Generates a unique room name
  - Mints a token for the caller
  - Sends a push notification to the callee with the room name + a token for them
  - Connects the caller immediately
- Incoming call screen (full-screen over lockscreen, "Accept" / "Decline")
- Active call UI (mute, speaker, hangup, noise toggle, timer)

**Push notification (the hard part):**

- Requires a backend to store FCM tokens and mint LiveKit tokens on demand
- The caller's app can't mint a token for the callee — the API secret would have to ship in the APK, which lets anyone forge tokens
- Sequence:
  1. Caller taps "Call Alice"
  2. App → backend: `POST /call/initiate { to: "alice", from: "bob" }`
  3. Backend mints two tokens (one for each participant), generates a room name, sends FCM to Alice with the room + her token, returns Bob's token
  4. Caller's app connects to LiveKit with its token
  5. Alice's phone shows incoming-call UI, taps Accept, connects with her token

This is the "need a backend" milestone. Until then, testing is manual token entry or scripted via `am start --es`.

### ✅ Phase 3: Deploy to VPS (DONE — 2026-09-04)

Moved from `ws://<laptop-ip>:7880` to a public Azure VM with TLS termination. End-to-end call from two real phones in India over mobile/Wi-Fi works, with RNNoise still engaging and acceptable latency.

**Infrastructure provisioned:**

- **Provider:** Azure, Pay-as-you-go (using $200 free trial credits)
- **Resource group:** `onlyme-rg`
- **VM name:** `onlyme-vm`
- **Region:** Central India (deliberate, for low latency to local users)
- **Size:** Standard_B2as_v2 / Standard_B2s (2 vCPU, ~$35/mo theoretical run rate, billed by active seconds)
- **Storage:** 30 GiB Standard SSD, locally-redundant OS disk
- **Public IP:** `onlyme-ip`, Standard SKU, Static assignment, Zone-redundant (IP never changes across stop/deallocate)
- **OS:** Ubuntu Server LTS (x64 Gen 2)
- **Auto-shutdown:** 23:00 IST daily as a credit-burn fail-safe

**Network Security Group (NSG) inbound rules:**

| Priority | Name | Port | Protocol | Purpose |
|---|---|---|---|---|
| 300 | SSH | 22 | TCP | Admin |
| 310 | HTTP | 80 | TCP | ACME / Let's Encrypt challenges |
| 320 | HTTPS/TURN-TLS | 443 | TCP | Client signaling (`wss://`) plus TURN/TLS via SNI |
| 330 | LiveKit-WS | 7880 | TCP | Direct signaling (internal via Caddy) |
| 331 | LiveKit-TCP | 7881 | TCP | Fallback TCP transport |
| 350 | LiveKit-UDP | 7882–7892 | UDP | WebRTC media |

**Domain:** `onlyme-manav.duckdns.org` (DuckDNS free tier, A record pinned to the Azure static IP). Note: the originally-planned `onlyme.duckdns.org` was abandoned because the A record couldn't be updated in-place (DuckDNS doesn't let you change the IP of an existing entry, only delete-and-recreate) — `onlyme-manav.duckdns.org` is the actual production domain.

**Software stack on the VM:**

- **Caddy** — official package repo, reverse-proxies `wss://onlyme-manav.duckdns.org` to `127.0.0.1:7880`. Auto-provisions and renews Let's Encrypt certs via ACME tls-alpn-01.
- **LiveKit Server** — installed via `curl -sSL https://get.livekit.io | bash` to `/usr/local/bin/`. Config at `/etc/livekit.yaml`:
  ```yaml
  port: 7880
  bind_addresses: [""]
  rtc:
    tcp_port: 7881
    udp_port: 7882
    use_external_ip: true
  keys:
    onlyme: 5299c90fbfbf88425bb502ebf6cee52e3acfa9a554f0844120b46083e7648148
  logging:
    level: info
    json: false
  ```
- **systemd unit** `/etc/systemd/system/livekit.service` — auto-start, auto-restart on crash.

**Secret rotation:** `devkey/secret` (the original `--dev` defaults) were replaced with a real 32-byte hex secret via `openssl rand -hex 32`, generated on the VM and stored only in `/etc/livekit.yaml`. The laptop `gen-token.mjs` reads it from `LIVEKIT_API_SECRET` env var when minting tokens against the deployed server.

**App changes for the deployment:**

- `MainActivity.kt:71-72` — `wss://onlyme-manav.duckdns.org` is the default URL (overridable in the field for LAN testing).
- `MainActivity.kt:51` — `SharedPreferences` name bumped from `phase05` to `onlyme-dev`.
- `AndroidManifest.xml` — `usesCleartextTraffic="true"` removed. The app now requires TLS.
- `strings.xml` — app name and URL hint updated.
- `gen-token.mjs` — comment block documents the VPS secret flow and warns against committing the real secret.
- `.gitignore` — `*.pem` and `server/token-*.txt` added so SSH keys and minted JWTs never get committed.

**Cost so far:** $0/month during the trial period (free credits cover it). After credits: ~$35/mo for the VM, billed only by active seconds (stopping/deallocating the VM pauses compute charges; the static IP keeps the same address).

**TURN-over-443 deploy path:** `server/backend/deploy-turn-over-443.sh` is the idempotent VM-side script. It expects `turn-onlyme-manav.duckdns.org` to point at `4.187.239.242`, rebuilds Caddy with `mholt/caddy-l4`, binds Caddy to the public IP, proxies TURN SNI to LiveKit on `127.0.0.1:443`, enables LiveKit embedded TURN/TLS, and installs a timer that syncs Caddy's TURN certificate into LiveKit after renewals. This is still considered unverified until a two-phone call succeeds with UDP blocked.

**Why the Caddy/LiveKit binding is weird:** LiveKit must advertise TURN/TLS as port `443`, but Caddy already owns public `443` for HTTPS. The script makes Caddy listen on the public IP only and LiveKit listen on loopback `127.0.0.1:443`; Caddy's layer-4 SNI route forwards only `turn-onlyme-manav.duckdns.org` raw TLS to LiveKit. Normal `onlyme-manav.duckdns.org` HTTPS/WebSocket traffic keeps using Caddy's HTTP app.

**Why no DNS challenge required:** Caddy used the `tls-alpn-01` ACME challenge on port 443, which works because the VM has a public IP and the NSG allows inbound 443. No need to open port 80 long-term, but it's left open in case Caddy falls back to `http-01` for renewal.

### 🟡 Phase 4: Backend + FCM + Polish (steps 1–2 DONE — 2026-09-08)

1. ✅ **Backend token issuance** (2026-09-05) — superseded by step 2, see below.
2. ✅ **Real auth + server-created rooms + FCM ringing** (2026-09-08). Verified on two phones.
3. ❌ **Dialer UI** — contacts, call history, call timer, invite links.
4. ❌ **Foreground service** — calls still die if Android kills the app mid-call.
5. ❌ **Network change handling + reconnection UI.**
6. 🟡 **TURN-over-443** — deploy script added; needs VM run + hostile-network verification.

---

#### ✅ Steps 1–2: authenticated call signalling with ringing (DONE)

**The API** (everything except `/healthz` needs `Authorization: Bearer <firebase-id-token>`;
identity always comes from the verified `sub` claim, never the request body):

| Method | Path | Notes |
|---|---|---|
| GET | `/healthz` | No auth. `{ok, uptimeSeconds, users, calls}` |
| POST | `/register` | `{displayName?, fcmToken?}` — registers the **caller's own** uid |
| GET | `/me` | `{uid, registered, user, email}` |
| POST | `/call/initiate` | `{toUid}` → call + caller's token + `pushed`/`reason` |
| GET | `/call/pending` | Incoming calls. **No room, no token** — by design |
| POST | `/call/accept` | `{callId}` → callee's token. Callee only |
| POST | `/call/decline` | `{callId}` → callee only |
| POST | `/call/end` | `{callId}` → either participant; cancels the ring if still ringing |
| GET | `/call/status?callId=` | `{callId, state}` → participants only |

States: `ringing → active | declined | ended | missed`. Unanswered calls become `missed` after
60 s; finished calls are swept after 5 minutes.

**Hardening choices worth preserving:**

- Token TTL **900 s** — a LiveKit token cannot be revoked, so its lifetime is the window in
  which a leaked one is useful
- Rate limiting is **IP-keyed before** signature verification (so an unauthenticated flood
  cannot burn CPU on RSA checks) and **uid-keyed after**
- `no_such_call` and "not your call" return the **same 404**, so callIds cannot be probed
- `/call/initiate` returns a vague `callee_unavailable`, so uids cannot be enumerated
- There is **no directory endpoint** — deliberately no enumeration surface
- The service **fails closed** if `LIVEKIT_API_KEY`, `LIVEKIT_API_SECRET`, or
  `FIREBASE_PROJECT_ID` are missing
- Dead device tokens (`UNREGISTERED`) are cleared so the server stops retrying — and clearing
  a token does not wipe the user record (`upsert` needs an explicit `clearFcmToken: true`,
  precisely so updating a display name cannot silently stop incoming calls)

**Re-provisioning** (idempotent, safe to re-run):

```powershell
$pem = "C:\Users\Manav\Downloads\only-me-creds\onlyme-key.pem"
$sa  = "C:\Users\Manav\Downloads\only-me-creds\onlyme-fcm-service-account.json"
$vm  = "azureuser@4.187.239.242"

# Only needed the first time, or to rotate the FCM key:
scp -i $pem $sa "${vm}:/tmp/onlyme-sa.json"

ssh -i $pem $vm "rm -rf /tmp/backend"
scp -i $pem -r server\backend "${vm}:/tmp/"
ssh -i $pem $vm "sudo bash /tmp/backend/provision-vm.sh onlyme-76f46"
```

`provision-vm.sh` reads the LiveKit key/secret from the live `/etc/livekit.yaml` so they can't
drift, installs the FCM service account with tight permissions and shreds the staged copy,
validates the Caddyfile *before* reloading, fails loudly with `journalctl` output if the
service won't start, and smoke-tests including an "expect 401" check.

**Tests: 46/46 passing, all offline and deterministic.**

```powershell
node server\backend\test\verify-firebase.test.mjs   # 15
node server\backend\test\app.test.mjs               # 19
node server\backend\test\fcm.test.mjs               # 12
```

They are mostly **attacks**, not happy paths. The ones worth knowing about:

- Tampered payload, wrong signing key, `alg: none`, and **HS256 alg-confusion using the public
  key as the HMAC secret** — all rejected
- Wrong `aud` (another Firebase project) and wrong `iss` — rejected
- A body-supplied `uid` on `/register` is **ignored**
- Room names are server-generated: 25 calls produce 25 unique `call_[0-9a-f]{32}` rooms, and
  client-supplied `room`/`roomName` fields are ignored
- `/call/pending` leaks **neither** the room name nor a token
- **A third party cannot accept someone else's call — and the real callee can still accept
  afterwards.** The second half matters: blocking an attacker is worthless if blocking them
  also breaks the call
- A third party cannot end a call or read its status
- **The push payload contains neither the room name nor the LiveKit token** — verified by
  string-searching the whole serialised message
- A call still succeeds when the push fails
- Google's four **live** signing certs fetch and parse (skips cleanly when offline)

---

## Gotchas and Lessons Learned

### Build / Toolchain

- **sdkmanager was missing** in the initial SDK install. Had to download `commandlinetools-win-*.zip` manually and extract to `<sdk>/cmdline-tools/latest`. The first download was **truncated** (18 MB vs 155 MB) and `Expand-Archive` failed with "End of Central Directory record could not be found" — always verify `Content-Length` before extracting.
- **tar on PATH was broken.** A rogue `C:/WinAVR-20100110/utils/bin/tar.exe` shadows the real one and dies with a fork error. Always call `C:\Windows\System32\tar.exe` explicitly on Windows.
- **Kotlin `object` external functions** compile to **instance methods**, so JNI signatures take `(JNIEnv*, jobject thiz)`, not `jclass`. If you see `UnsatisfiedLinkError` on a function that exists, check that.

### RNNoise

- `rnnoise_process_frame(st, out, in)` supports **in-place processing** (`out == in`), confirmed by upstream's own demo. We do `rnnoise_process_frame(st, scratch, scratch)` and it works.
- Samples are `float` but in **int16 RANGE** (±32768), NOT normalized to [-1, 1]. The upstream demo does `x[i] = (float)tmp[i]` with no division. Our JNI shim does the same, then clamps back to int16 with `lrintf()`.
- **GOTCHA:** `src/vec.h:36` includes `"x86/x86_arch_macros.h"` **unconditionally**, even though we're building for ARM. That header must be vendored (it's entirely inside `#ifdef _MSC_VER` so it's a no-op on ARM, but clang still needs to open it). The x86 `.c` files are NOT compiled and `RNN_ENABLE_X86_RTCD` is never defined.

### LiveKit / WebRTC

- **`RoomEvent.LocalTrackPublished` does not exist** in this SDK. The correct event is `RoomEvent.TrackPublished(room, publication, participant)`, which fires for both local and remote tracks. Check `participant.isLocal` if you need to distinguish.
- **Mobile data must be OFF** during LAN testing. Android prioritizes cellular even when Wi-Fi is connected, and routing gets confused when the phones can reach each other via Wi-Fi but the server is on a private IP.
- **`am start --es url ws://... --es token ...`** delivers to `onNewIntent` if the activity is already running, not `onCreate`. Without handling `onNewIntent`, the new URL/token is silently dropped. Our latest build handles it, but earlier builds didn't.
- **adb install is blocked on MIUI** (`INSTALL_FAILED_USER_RESTRICTED`). Workaround: `adb push <apk> /sdcard/Download/`, manual tap to install, then `am start` works. Iterating on the Redmi is painful; use the OnePlus for fast dev.

### Latency

- **ICMP ping is weak evidence** for VoIP latency. Android deprioritizes ping replies when the radio is idle, so a 450 ms ping to a sitting-idle phone is mostly power-save artifact, not the media path. WebRTC's own stats (`jitterBufferDelay`, `roundTripTime`, `jitter`) are the real numbers.
- **The jitter buffer adapts to observed jitter** and won't shrink back quickly. A brief bad patch (e.g., during connection setup) can leave hundreds of ms of buffering behind for the rest of the call. Measuring `jitterBufferDelay / jitterBufferEmittedCount` gives a **cumulative session average**, which is misleading. Sample twice and take the delta to see what the buffer is doing *right now*.
- **Budget phones as hotspot APs add latency.** Every packet crosses Wi-Fi twice (phone → AP → laptop → AP → phone), and a Redmi A4 5G as the AP showed 33–42 ms of jitter on a LAN where the wired floor is <5 ms. The OnePlus as sender + Redmi as AP was the worst combo. Hosting from the flagship or using a real router improves it.

### VPS deployment

- **DuckDNS won't let you change the IP of an existing entry.** You can delete and recreate, but you can't edit the A record in place. Plan for that when picking a subdomain — `onlyme.duckdns.org` is wasted because we couldn't update it. If you ever change Azure public IPs, recreate the DuckDNS entry too.
- **Azure rotates SSH key pairs silently** if you ever hit "Reset password" on the portal. If `ssh` returns `Permission denied (publickey)` after a working session, the local `.pem` is stale — generate a new one via the portal and re-apply Windows perms (`icacls /reset` + `icacls /grant:r` + `icacls /inheritance:r`).
- **PowerShell `$env:USERNAME` doesn't expand inside `icacls` arguments.** Use `whoami` and paste the literal username, or run from `cmd`.
- **`adb` is not on PATH** on a fresh Windows dev box. Use the full path under `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe` or add it to PATH once.
- **Mobile data doesn't need to be off for VPS testing** — that rule only applied to the LAN setup where the server was on a private IP. For VPS, both phones hit the public internet normally.
- **A booting VM looks like an outage.** For 1–2 minutes after `az vm start` you get TCP accepted on 443 but `schannel: failed to receive handshake` from curl, and SSH `banner exchange: Connection timed out`. Nothing is broken; wait. The SSH key path is now `C:\Users\Manav\Downloads\only-me-creds\onlyme-key.pem` (moved out of the repo root).

### Backend service (systemd + Node)

- **`MemoryDenyWriteExecute=true` breaks Node outright.** V8 JIT-compiles JS at runtime, which requires pages that are both writable and executable, so the flag makes Node abort at startup with `signal=TRAP` and `Fatal javascript OOM in MemoryChunk allocation failed during deserialization`, then crash-loop in `activating (auto-restart)`. This is inherent to every JIT runtime (JVM, .NET, PyPy, LuaJIT) — there is no config that makes it work. A comment in `onlyme-backend.service` warns against re-adding it.
  All other hardening is fine with Node and is what actually contains a compromise: unprivileged `onlyme` user, `ProtectSystem=strict`, `NoNewPrivileges`, `ProtectHome`, `ProtectKernelTunables`, `RestrictNamespaces`, `LockPersonality`, `RestrictAddressFamilies`.
- **`ProtectSystem=strict` makes the filesystem read-only,** so a file-backed store needs `StateDirectory=onlyme` (which is why `users.json` lives in `/var/lib/onlyme/`). Without it, persistence fails at runtime, not at startup.
- **Caddyfile does not allow single-line blocks.** `handle /token { reverse_proxy 127.0.0.1:8080 }` fails adaptation with `Unexpected next token after '{' on same line`. The brace must end the line. `provision-vm.sh` validates before reloading precisely because of this.
- **`Documentation=` must not carry an inline `#` comment** — systemd logs `Invalid URL, ignoring: <words>` and the unit is subtly wrong.
- **`provision-vm.sh` must list every lib file explicitly.** Forgetting `fcm.mjs` produced `ERR_MODULE_NOT_FOUND` at startup with a healthy-looking deploy up to that point.
- **`java.util.Properties` is unresolvable in `build.gradle.kts`** — the `java` prefix collides with Gradle's own `java` extension accessor. Add a top-level `import java.util.Properties` and use the bare class name.
- **`Task.await()` needs `import kotlinx.coroutines.tasks.await`** or Kotlin fails with `Cannot infer type for parameter R`, which is a confusing way to say "missing import".
- **Don't inline complex bash in `ssh "..."` from PowerShell.** Quoting breaks with `unexpected EOF while looking for matching quote`, and double quotes get stripped so `grep -E "a|b"` turns into shell pipes. Write a `.sh`, `scp` it, run it — which is why `provision-vm.sh` exists.
- **`curl -d` with JSON containing a space silently sends nothing** from PowerShell; the argument gets split. Write the body to a temp file and use `--data-binary "@file"`.
- **Copied scripts need CRLF stripping.** `provision-vm.sh` runs `sed -i 's/\r$//'` on everything it installs.

### Firebase / auth / FCM

- **Google Sign-In needs the signing certificate's SHA-1 registered** on the Firebase project, or it fails at runtime with `DEVELOPER_ERROR` while compiling perfectly. `GoogleAuth` detects that specific case and says so. A release build needs its own release-keystore fingerprint added.
- **Firebase project IDs are lowercase.** `onlyme-76F46` is not a valid ID; the real one is `onlyme-76f46`. Read it from `google-services.json` rather than trusting a typed value.
- **Never hardcode the web OAuth client ID** — the google-services plugin generates `R.string.default_web_client_id` from `google-services.json`.
- **A notification's sound and vibration each fire exactly once.** This is why the first ringing implementation buzzed once and went silent. Continuous ringing must be driven by the app (`MediaPlayer.isLooping` + `createWaveform(pattern, repeat = 0)`), and the channel must then be **silent** to avoid overlapping audio.
- **Notification channel settings are immutable after creation.** Changing the sound required a new channel ID (`..._v2`), and the old one is deleted on upgrade. Reinstalling does *not* reset a channel.
- **FCM v1 requires OAuth2**, not the retired static server key: sign a JWT with the service-account key, exchange it at `oauth2.googleapis.com/token`, cache the access token for its hour.
- **`SERVICE_NOT_AVAILABLE` from FCM registration is device-local, not a config error.** One test phone failed repeatedly ("Won't retry") while the other registered fine on the identical APK, identical Play Services build, with `fcm.googleapis.com` reachable and Google sign-in working. It recovered after a reinstall; a reboot is the other standard fix. A user with `"fcmToken": null` in `users.json` simply cannot be rung.

### Android device quirks (these cost real time)

**Redmi Note 12 Pro (`y9hyy5mva65pcqqw`, MIUI):**

- `adb install` fails with `INSTALL_FAILED_USER_RESTRICTED` when the package is absent (an
  upgrade over an existing install works)
- `pm clear` is refused: `SecurityException: no permission CLEAR_APP_USER_DATA`
- Pushing to `/sdcard` then `pm install` **fails** — SELinux denies `system_server` reading
  FUSE storage, and the error helpfully says `Consider using a file under /data/local/tmp/`
- Files pushed to `/sdcard/Download` **do not appear in the file manager** until MediaStore
  indexes them, so "install it by tapping" may not even be available
- **The method that works:**
  ```powershell
  adb -s <serial> push app-debug.apk /data/local/tmp/onlyme.apk
  adb -s <serial> shell pm install -r /data/local/tmp/onlyme.apk
  ```
- **Mistake to avoid:** I uninstalled from this phone before confirming I could reinstall, which
  briefly left it with no app and no working install path. Don't uninstall here without the
  `/data/local/tmp` route ready.

**OnePlus CPH2401 (`5LMN8XUWQCU8EA59`, ColorOS):** `adb install -r` works; `pm grant` is
blocked, so permissions must be tapped manually.

**Both:** `uiautomator dump` fails with `could not get idle state` because the app's 3-second
polling keeps the window busy, so UI elements cannot be located automatically.

---

## Design Constraints (Why We Can't Just Do X)

### "Why not use WhatsApp's approach?"

WhatsApp has:

- **Hundreds of servers worldwide** with latency-optimized routing
- **A decade of VoIP tuning** for mobile networks (adaptive jitter buffers, FEC variants, bandwidth estimation tweaks)
- **Peer-to-peer as the primary path** with TURN fallback only when P2P fails (they can afford TURN at scale; we can't debug P2P NAT failures at scale)
- **Deep OS integration** (CallKit on iOS, ConnectionService on Android) so the call survives backgrounding, low-power mode, and lockscreen without a foreground service

We have:

- **No money for global infra** (yet)
- **No time to replicate their tuning** (yet)
- **One VPS and a hope**

So we lean on defaults that work (LiveKit's SFU, RNNoise's model, WebRTC's jitter buffer) and accept that the latency floor is higher. The pitch isn't "WhatsApp quality" — it's "WhatsApp quality *without the WhatsApp account requirement*", and we eat a 100–200 ms latency delta in exchange for not being Meta.

### "Why not use Jitsi / Jami / another open-source solution?"

Jitsi is:

- **Web-first** — the Android SDK is a thin wrapper around the web client, so you're paying for a web stack you don't need
- **Group-call focused** — lots of features (recording, lobby, breakout rooms) we'll never use
- **Heavyweight** — the APK is 50+ MB before you add anything, vs our 33 MB with RNNoise included

Jami is **P2P-native**, which hits the NAT traversal minefield we specifically avoided.

LiveKit gave us:

- **Native Android SDK** (Kotlin, not a web wrapper)
- **SFU by default** (NAT traversal is the server's problem, not ours)
- **Simple licensing** (Apache 2.0, no CLA)
- **Good docs** (rare in OSS)

We're not married to LiveKit — if we hit a wall, Jitsi or a custom SFU are options — but the initial bet paid off.

### "Why not target iOS / cross-platform?"

Time. Kotlin + Java interop is one skill to learn; Swift is another. React Native and Flutter were considered, but:

- **RN:** no first-class LiveKit SDK, would need to bridge the native SDKs ourselves
- **Flutter:** LiveKit SDK exists (`livekit_client`) but the RNNoise bridge would still be platform-specific C, so cross-platform buys less than it costs

If the Android version proves the concept, an iOS port is 3–4 weeks (LiveKit Swift SDK + rewrite the UI). Until then, Android-first keeps complexity down.

---

## Testing Notes (What to Watch For)

### The "Silent Bypass" Failure Mode

RNNoise never crashes. If the audio format doesn't match (wrong sample rate, stereo instead of mono, wrong encoding), `RnnoiseDenoiser` records a `bypassReason` and passes audio through untouched. **This looks like "it's working but not processing"** rather than an error.

Check:

- Logcat for `RnnoiseDenoiser: RNNoise ready: 48000Hz mono, frame=480`
- If you see `passing audio through unprocessed: <reason>`, the format validation failed
- The in-app status log also shows bypass warnings

### The "It Worked Once, Now It Doesn't" Case

Usually one of:

- **The VM is stopped** — the 23:00 IST auto-shutdown deallocates it nightly. `curl https://onlyme-manav.duckdns.org/healthz` returning nothing is the fastest check. Start it and wait 1–2 minutes.
- **You are on a filtered network.** Corporate/campus Wi-Fi blocks this outright. See "Networks that break everything" below — this has cost hours twice.
- **Signed out, or the ID token expired** — `/me` returns 401. Sign in again; the SDK normally refreshes silently.
- **`"fcmToken": null` for that user** — they cannot be rung, only reached while their app is open and polling.
- **Both phones signed in with the same Google account** — LiveKit treats identity as unique per room, so the second joiner evicts the first. Use different accounts.
- **Background kill** — no foreground service yet, so Android can kill the app mid-call and the UI won't reflect it.

To find where it broke: `sudo journalctl -u onlyme-backend -n 30` shows registrations, calls
and pushes; `sudo journalctl -u livekit -n 30` shows participants joining. If the backend
logged a call but LiveKit never saw a participant, the problem is between the phone and
LiveKit, not the signalling.

### Networks that break everything

Corporate and campus Wi-Fi (observed on `PDPU_WiFi` and `Cognizant`) makes a healthy VM look
completely dead:

| Symptom | Cause |
|---|---|
| `ssh` times out | outbound port 22 blocked — `github.com:22` also fails, which is the giveaway |
| `curl https://...` returns nothing, `schannel: failed to receive handshake` | TLS/SNI filtering |
| `http://<host>/` returns `503` | proxy blocking the hostname |
| ICMP 100% loss | NSG blocks ICMP — **always true, never a fault signal** |

Proving the VM is actually fine, from a blocked network:

```powershell
curl.exe -s -o NUL -w "%{http_code}" http://4.187.239.242:7880/   # 200 = LiveKit alive
curl.exe -s -o NUL -w "%{http_code}" http://4.187.239.242/        # 308 = Caddy alive
```

**Use a personal mobile hotspot** for anything involving SSH, deployment, or real calls. Note
that a VM booting looks identical to a blocked network for 1–2 minutes. Azure CLI is not
installed on the dev laptop, so VM power state can't be checked from there.

### Latency Attribution

If latency feels bad, measure before guessing. Tap "Measure latency (dump WebRTC stats)" and read:

- **Jitter buffer NOW:** under 80 ms is good; over 200 ms means the network is rough
- **Network jitter:** under 20 ms is excellent; over 50 ms is a problem
- **Packet loss:** 0–1% is fine; over 2% is bad

If jitter buffer is low but latency still feels bad, the remaining delay is in the phones' **audio capture/playout stacks** (budget hardware adds 100–300 ms with no low-latency path, and you can't fix that from user space). This is why flagship phones feel better — it's not the CPU, it's the audio HAL.

---

## Where to Start (If You're New)

### If you want to understand how it works:

1. Read `PROJECT-UNDERSTANDING.md` (the original requirements)
2. Run a test call (instructions above) and watch the logcat output
3. Read `RnnoiseDenoiser.kt` (the core audio hook is 130 lines)
4. Read `rnnoise_jni.c` (the JNI bridge is 115 lines)

### If you want to add features:

- **Better latency measurement:** the current delta sampling is 4 seconds, which smooths out spikes. A live chart of jitter buffer over time would be more useful for debugging network issues.
- **Reconnection UI:** LiveKit auto-reconnects on network change, but the UI doesn't reflect it. Add a "Reconnecting..." state.
- **Call timer:** trivial but surprisingly important for UX ("did we really talk for 40 minutes?").
- **Foreground service:** so the call survives backgrounding. The code exists in a million Android VoIP apps; we just haven't wired it yet.

### If you want to ship Phase 1 (the dialer):

Start with the backend. The UI is easy; the push notification sequence is the hard part. Sketch out:

1. How you'll store FCM tokens (SQLite on the backend? Firebase Realtime DB? Postgres?)
2. How the backend mints LiveKit tokens (it has the API secret; the app doesn't)
3. What the `/call/initiate` endpoint returns to the caller
4. What the FCM payload looks like and how the callee's app parses it

Then wire the Android side: FCM token registration in `onCreate`, incoming call notification handler, full-screen incoming call activity.

---

## Contact / Handoff

If you're picking this up after me:

- The code is cleaner than most MVP work (I enforced no "we'll fix it later" debt), so you can build on it without a rewrite
- The build is reproducible (vendored toolchain, pinned NDK version, checksum-verified weights)
- The measurements are documented (see `RESEARCH.md` for latency data)
- The constraints are real (NAT traversal, budget hardware, bad networks) — they shaped the design, not personal preference
- The audio pipeline is **done and verified end-to-end on real phones over the public internet**. No more work needed there.

**Original biggest open question — answered.** *"Is the latency acceptable to real users?"* — Yes. The original Phase 2 measurement (262 ms jitter buffer) was a measurement-setup artifact caused by a budget phone acting as a Wi-Fi AP. Over the deployed VPS, jitter buffer is ~140 ms and RTT is ~50 ms, totaling sub-200 ms. The pessimistic estimate was wrong; the audio pipeline itself is fine.

**Next work is the dialer and polish**, not the audio path or the security model. Outstanding,
in rough priority order:

1. **Foreground service.** A call currently dies if Android kills the app, and the UI doesn't
   even notice. This is also the fix if MIUI/ColorOS ever cuts the looping ringtone short.
   Android 14+ requires a declared service type: `shortService` needs no extra permission and
   suits ringing; `phoneCall` would require `MANAGE_OWN_CALLS`.
2. **Real pairing.** Copy-pasting 28-character user IDs is the worst part of the current UX.
   `PROJECT-UNDERSTANDING.md` calls for invite links, which is also the Play-policy-safe
   alternative to contact scanning.
3. **Dialer UI** — contact list, call history, call timer, in-call controls.
4. **TURN-over-443 verification.** The deploy script exists, but it still needs to be run on
   the VM after `turn-onlyme-manav.duckdns.org` is created in DuckDNS, then tested with UDP
   blocked to prove the selected candidate is relayed over TCP/TLS 443.
5. **Drop the 3-second polling** now that push works, keeping it only as a fallback. It
   currently costs battery and is why `uiautomator` can't inspect the app.
6. **Network-change handling and a "Reconnecting…" state.**

**The security model is now sound enough to share with a small number of real people.** There
is no secret in the APK, identity is verified server-side, rooms are unguessable and
server-created, and tokens are scoped to a single call and participant. The remaining caveats
are the ~1 hour revocation lag and the missing TURN — worth fixing, but neither lets someone
into a call they weren't invited to.

But the hard, uncertain, "is this even possible" work is done.

Good luck.
