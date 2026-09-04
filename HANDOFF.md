# OnlyMe — Agent Handoff Document

**Last updated:** 2026-08-22  
**Project stage:** Phase 2 complete (AI noise suppression verified on-device). Phase 1 (dialer UI) and deployment (Phase 3/4) remain.

---

## What This Is

A **P2P-feel voice calling app** (Android, Kotlin) that *actually* runs through an SFU (LiveKit). The pitch: WhatsApp audio quality without the WhatsApp account requirement, plus on-device AI noise removal that works on budget hardware.

**Current state:** two phones can call each other when pointed at a local LiveKit server, with RNNoise removing background noise from the sender's mic in real time. No UI for initiating calls yet — you manually type the room name and tokens into both phones.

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
│  │  ├─ MainActivity.kt             Main UI, room connect, A/B toggle, stats
│  │  └─ audio/
│  │     ├─ RnnoiseNative.kt         JNI bindings (loadLibrary guarded)
│  │     └─ RnnoiseDenoiser.kt       AudioBufferCallback, format validation
│  └─ res/
│     ├─ layout/activity_main.xml    UI (no real dialer yet)
│     └─ values/strings.xml
├─ server/
│  ├─ livekit-server.exe             LiveKit SFU (1.13.5, from GitHub releases)
│  ├─ server.yaml                    Config (dev keys, UDP 7882+, no TURN)
│  ├─ run-server.cmd                 Wrapper (takes --node-ip as argv[1])
│  ├─ gen-token.mjs                  Mints tokens (Node script, reads .env)
│  ├─ install-and-launch.ps1         adb install + launch with prefilled URL/token
│  └─ .env                           API_KEY / API_SECRET (NEVER commit)
├─ tools/
│  ├─ fetch-rnnoise-model.ps1        Downloads + verifies rnnoise_data.c (sha256)
│  ├─ install-ndk.cmd                Installs NDK + CMake (one-time, detached)
│  └─ gradle-8.13/                   Vendored Gradle (re-downloadable)
├─ build.ps1                         Gradle wrapper (sets JAVA_HOME, runs task)
├─ PROJECT-UNDERSTANDING.md          Original requirements + cost estimate
└─ RESEARCH.md                       Measured latency data, WebRTC tuning notes
```

**What's gitignored (must fetch/build):**

- `android/app/src/main/cpp/rnnoise/src/rnnoise_data.{c,h}` — 76 MB of weights
- `tools/gradle-8.13/`, `tools/cmdline-tools/`, `tools/rnnoise-stage/` — ~275 MB of vendored toolchain
- `server/.env` — contains the LiveKit API secret

**What's checked in:**

- The entire RNNoise C source *except* the weights
- Pre-built `livekit-server.exe` (Windows x64)
- All Kotlin + native bridge code

---

## How to Build and Test

### One-Time Setup

1. **Install prerequisites:**
   - Android Studio (for JDK, bundled at `C:\Program Files\Android\Android Studio\jbr`)
   - Android SDK (via Studio or standalone, `ANDROID_HOME` env var)
   - NDK + CMake: run `tools\install-ndk.cmd` (installs NDK 27.3 + CMake 3.22.1)

2. **Fetch RNNoise weights:**
   ```powershell
   .\tools\fetch-rnnoise-model.ps1
   ```
   Downloads `rnnoise_data-<hash>.tar.gz` (59 MB), verifies sha256, extracts to `android/app/src/main/cpp/rnnoise/src/`.

3. **Set up the server:**
   ```powershell
   cd server
   cp example.env .env   # then edit: set API_KEY/API_SECRET (any random strings)
   npm install           # for gen-token.mjs (needs livekit-server-sdk)
   ```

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

### Run a Test Call (Two Phones on LAN)

1. **Get your laptop's IP:**
   ```powershell
   ipconfig | Select-String "IPv4"
   ```
   Example: `10.24.13.176`. Use this as `<LAPTOP_IP>` below.

2. **Start the server:**
   ```powershell
   cd server
   .\run-server.cmd <LAPTOP_IP>
   ```
   Server logs to `server.err.log`. Listens on `:7880` (HTTP/WebSocket), `:7881` (TCP), `:7882+` (UDP media).

3. **Validate the server is reachable:**
   ```powershell
   $token = (node gen-token.mjs phase05 alice).Trim()
   Invoke-WebRequest "http://<LAPTOP_IP>:7880/rtc/validate?access_token=$token"
   ```
   Should return `HTTP 200: success`.

4. **Prepare the phones:**
   - Both phones on the **same Wi-Fi as the laptop** (or use a phone as a hotspot)
   - Mobile data **OFF** on both (`adb shell svc data disable`)
   - Plug in via USB, accept "Allow USB debugging?" on each

5. **Install and launch:**
   ```powershell
   cd server
   .\install-and-launch.ps1 -Serial <DEVICE_SERIAL> -Identity alice
   .\install-and-launch.ps1 -Serial <OTHER_SERIAL> -Identity bob
   ```
   This installs the APK, mints a token, and launches with URL + token prefilled.

   **Device serials:** `adb devices -l` → look for the hex string in the first column.

   **Known install quirks:**
   - **OnePlus (ColorOS):** adb install works, but `pm grant` is blocked → tap "Allow" manually on the mic prompt
   - **Redmi (MIUI):** adb install is blocked (`INSTALL_FAILED_USER_RESTRICTED`) → use `adb push /sdcard/Download/` + manual tap, then `am start` with `--es` works

6. **Connect and verify:**
   - Tap **Connect** on both phones, **Allow** the mic prompt
   - Wait for both to show `CONNECTED` and `Subscribed to remote audio from ...`
   - **Separate the phones** (different rooms or earphones) — both speakers in one room will howl
   - Talk on one phone with a **fan or TV running** near it, listen on the other
   - Tap **"AI noise removal"** to toggle on/off mid-call and hear the difference

7. **Check logs for RNNoise engagement:**
   ```powershell
   adb -s <SERIAL> logcat -d | Select-String "RnnoiseDenoiser|RnnoiseJni"
   ```
   Should show:
   ```
   RnnoiseJni: rnnoise created, frame size 480
   RnnoiseDenoiser: RNNoise ready: 48000Hz mono, frame=480
   ```
   If you see "passing audio through unprocessed: <reason>", the format didn't match (wrong sample rate / channel count / encoding). RNNoise **never crashes** — it validates and bypasses instead, so silent bypass is a real failure mode to watch for.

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

**Critical caveat on that measurement:** `jitterBufferDelay / EmittedCount` is a **cumulative session average**, so a rough first few seconds inflates it permanently. The code now samples a 4-second delta to report what the buffer is doing *right now*, but that build wasn't deployed during the measurement session. Re-test if latency tuning becomes a focus.

### ❌ Phase 1: Dialer UI (NOT STARTED)

Currently you manually type `ws://<ip>:7880` and paste a token into both phones. The real thing needs:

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

### ❌ Phase 3: Deploy to VPS (NOT STARTED)

Move the server from `ws://<laptop-ip>:7880` to a VPS with a public domain and TLS (`wss://call.example.com`). Changes:

- Rent a VPS (DigitalOcean, Hetzner, etc. — $4–5/month)
- Install LiveKit Server (same binary, Linux build)
- Set up TLS (Let's Encrypt, Caddy reverse proxy)
- Open UDP ports `7882+` for media
- Configure TURN-over-443 for restrictive networks (e.g., corporate Wi-Fi that blocks UDP)
- Move token minting into the backend (Node/Python/Go API)
- Remove `android:usesCleartextTraffic="true"` from the manifest

**TURN is important:** ~10% of networks block all UDP or all non-443 traffic. TURN-over-443 (TCP) is the fallback, and it's free to enable in LiveKit's config — it just needs the port open.

**Security note:** the current `.env` has `API_KEY=devkey` / `API_SECRET=secret`. Those are fine for local testing but **must be rotated** before deploying to a public IP. Anyone with the secret can mint tokens for any room.

### ❌ Phase 4: Backend + FCM + Polish (NOT STARTED)

- Backend API (token issuance, FCM registry, call initiation)
- Firebase Cloud Messaging for push notifications (free tier: 10M/month)
- Contact sync or local-only contacts
- Call history
- Foreground service so the call survives backgrounding
- Network change handling (Wi-Fi ↔ mobile data handoff)
- Reconnection logic (LiveKit auto-reconnects, but the UI should reflect it)

This is the "looks like a real app" phase.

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

- **Server IP changed** — laptops on DHCP get new IPs; the phones have the old URL cached
- **Token expired** — tokens have a 12-hour default TTL; after that they're rejected with no obvious error
- **Mobile data back on** — Android routes via cellular even when Wi-Fi is connected, and NAT breaks
- **Background kill** — no foreground service yet, so Android kills the app when you switch away, but the UI doesn't reflect it (WebRTC disconnects silently)

To confirm: check `server/server.err.log` for `new participant joined`. If the participant never appears, the phone isn't reaching the server.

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

The biggest open question is **whether the latency is acceptable to users**. We measured it, we know where it comes from (mostly jitter buffer), but we haven't put it in front of 100 people and asked. If it's not, the fixes are:

1. **Deploy to a VPS** (eliminates Wi-Fi-twice-through-a-phone from the test setup)
2. **Tune the jitter buffer** (WebRTC exposes `min`/`max`/`target` delay knobs, but the defaults are good for most cases)
3. **Add FEC** (forward error correction — send redundant packets so loss doesn't require retransmit, at the cost of bandwidth)

But if the answer is "it's fine", then Phase 1 (the dialer) is pure UI work, and Phase 3 (deploy) is ops work. Neither touches the audio pipeline.

Good luck. The hard part is done.
