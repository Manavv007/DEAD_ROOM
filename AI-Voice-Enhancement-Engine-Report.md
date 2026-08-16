# Universal AI Voice Enhancement Engine — Build Report

A practical blueprint for an OS-level, cross-app, hardware-free real-time voice enhancement layer.

---

## 1. Reality Check First: What Already Exists

Before building, know the landscape — this idea is validated (people already pay for it) but not empty space.

| Product | Approach | Limitation you can beat |
|---|---|---|
| **Krisp** | Cross-platform virtual mic/speaker, C-library core, 800+ app compatibility | Paid SDK, closed-source, per-user pricing |
| **NVIDIA Broadcast / Maxine** | GPU-accelerated virtual device, very high quality | Requires an NVIDIA RTX/GTX GPU — not universal |
| **Windows Studio Effects (Voice Focus)** | Built into Windows 11 via APO, NPU-accelerated | Needs a Copilot+ PC NPU; inconsistent OEM driver support even on supported hardware |
| **Discord Krisp integration, Zoom/Teams native NS** | App-specific, not system-wide | Only works inside that one app |

Your differentiator, based on the request, should be: **works on ordinary CPUs (no GPU/NPU requirement), truly system-wide (not one app), and open/lightweight enough to install in seconds.** That's a real gap — NVIDIA needs specific hardware, Windows Studio Effects needs an NPU, Krisp is closed and priced per seat.

> **Platform priority update:** the build order below now targets **Android first** (biggest market). Section 9 covers, in detail, what an installable Android app can and cannot do to phone calls, and why.

---

## 2. Core Architecture — Three Layers

```
[Physical Mic] → [Layer 1: OS Audio Interception] → [Layer 2: AI Enhancement Engine] → [Layer 3: Virtual Output] → [Any App: Zoom/Discord/OBS/Recorder]
```

**Layer 1 — System audio interception.** A virtual audio device (or an in-pipeline effect) that every app can select as its microphone, so the enhancement happens once, centrally, instead of being reimplemented per app.

**Layer 2 — The AI engine.** A low-latency neural pipeline: noise suppression, echo cancellation, gain control, and (optionally) dereverberation and bandwidth extension.

**Layer 3 — Control layer.** The user-facing app: device selection, aggressiveness slider, per-app routing, and system tray control.

This is exactly how Krisp and NVIDIA Broadcast are built — Krisp creates "Krisp Microphone" and "Krisp Speaker" virtual devices; NVIDIA Broadcast does the same. Every downstream app just picks that virtual device instead of the physical mic. Windows Studio Effects instead hooks in *without* a virtual device, at the OS's own APO layer — a second valid pattern (see 3.1).

---

## 3. Layer 1 — OS Audio Interception (the hardest, most OS-specific part)

You need a different approach per OS. This is the part that decides your dev timeline more than the AI model does.

### 3.1 Windows — two real options

| Option | How it works | Trade-off |
|---|---|---|
| **A. Virtual audio driver** (what Krisp/NVIDIA do) | A kernel/user-mode virtual microphone + speaker pair shows up in Sound Settings. Your app processes audio and feeds the virtual mic. | Full control, works everywhere. But **Windows tightened kernel driver trust in April 2026** — new kernel drivers must go through Microsoft's WHCP certification (signed submission + Hardware Lab Kit testing); old cross-signed certificates are no longer trusted by default. This adds cost, time, and a Microsoft review cycle. |
| **B. Audio Processing Object (APO)** | Install a user-mode DSP effect that Windows' own audio engine chains into the signal path (the same mechanism Windows Studio Effects uses) — no virtual device needed. | No kernel driver, so it sidesteps the WHCP problem — but Microsoft's audio APIs for *system-wide* (sAPO) effects are OEM/driver-partner oriented, historically requiring closer integration with the audio driver, and control is less portable than a plain virtual device. |

**Recommendation for an MVP:** start with a **user-mode virtual audio device** (like VB-Cable/Krisp), signed with a standard EV code-signing certificate (not a kernel driver route) where possible, and route your DSP in user space via WASAPI loopback capture + injection. This avoids full WHCP kernel certification initially. Plan for WHCP/driver signing as a v2 milestone once you need the lowest possible latency or a bundled driver install.

### 3.2 macOS — Core Audio driver

- Use an **Audio Server Plug-in (HAL plugin)** — Apple's own current guidance is to use this (not the older, deprecated "legacy HAL plugin" or `AudioDriverKit`/dext route, which is really meant for physical hardware). This is exactly how the popular open-source **BlackHole** virtual device is built.
- The plugin installs into `/Library/Audio/Plug-Ins/HAL/` and requires restarting `coreaudiod`.
- Your app must be **notarized** (Apple's automated malware scan + Developer ID signature) and carry the `com.apple.security.device.audio-input` (or camera/microphone) entitlement, or macOS's TCC privacy system will silently block mic access.

### 3.3 Linux — the easy one

- **PipeWire** (now default on most distros, replacing PulseAudio) lets you create a virtual sink/source with a single CLI call or config file (`pw-loopback`, `null-audio-sink` node). No driver signing, no notarization — just a background service.
- This is the fastest platform to prototype on. Build here first.

---

## 4. Layer 2 — The AI Enhancement Engine

### 4.1 The processing pipeline

```
Raw frame (e.g. 10-20ms) → STFT/feature extraction → Neural mask/filter prediction
→ Apply mask → ISTFT/synthesis → (AEC + AGC) → Output frame
```

### 4.2 Model choices (ranked by effort vs. quality)

| Model | Latency added | Quality | Footprint | Use it when |
|---|---|---|---|---|
| **RNNoise** | ~10 ms | Good on steady noise (fan, hum), weaker on complex/overlapping noise | <1 MB, single CPU core | You want a free, tiny, battle-tested baseline for v1/low-end hardware |
| **DeepFilterNet3** | ~30-40 ms | Noticeably better, handles complex/non-stationary noise (crowds, TVs) much better | Heavier, needs more CPU | Your "flagship" quality mode on capable hardware |
| **GTCRN / DTLN / FullSubNet / DPCRN** | Tunable, sub-20ms configs exist in recent research | Research-grade, tunable latency-vs-quality trade-off | Varies — sub-1M to a few M parameters | You want to train and own a custom model rather than depend on someone else's |

**Practical recommendation:** ship RNNoise (or a similarly tiny model) as the universal always-on baseline, and DeepFilterNet3-class quality as an optional "Studio Mode" toggle for users with spare CPU headroom — mirroring how Krisp offers different quality tiers for low- vs high-end machines.

### 4.3 Don't stop at denoising — "enhancement" needs more modules

The person's brief says "enhance speech," not just "remove noise." A complete engine needs:

- **Acoustic Echo Cancellation (AEC)** — removes the sound of the other person's voice/speaker output leaking back into your mic (essential for speakerphone/no-headset calls).
- **Automatic Gain Control (AGC)** — normalizes volume so a quiet talker and a loud talker sound consistent.
- **Voice Activity Detection (VAD)** — used to gate processing and avoid wasting compute during silence.
- **Dereverberation** — strips room echo/boominess (Windows calls this "Room Echo Removal").
- **Bandwidth extension** (optional, advanced) — reconstructs missing high frequencies to make narrowband mic audio sound fuller.

You don't need to build AEC/AGC/VAD from scratch: **WebRTC's Audio Processing Module (APM)** — the same open-source library Chrome and most VoIP apps use — ships production-grade AEC3, AGC2, NS, and VAD, with maintained bindings in C++, Rust, and Python. Pair it with your neural noise-suppression model rather than reinventing echo cancellation.

**Important integration rule:** never stack two noise-suppression models on raw audio meant for only one. If you use your own model, explicitly disable the OS's or app's built-in noise suppression (e.g. Windows' own NS, or the browser's default) — running two suppressors on the same stream causes both to misbehave, since each was trained assuming raw, unprocessed input.

### 4.4 On-device inference: making it fast enough

- Use **ONNX Runtime** as your inference engine — it's cross-platform (Windows/macOS/Linux/mobile) and supports hardware-specific "execution providers": DirectML (Windows GPU), Core ML (Mac), CUDA/TensorRT (NVIDIA), NNAPI (Android NPU/DSP).
- **Quantize to INT8** for CPU deployment — this is the standard way to hit real-time budgets on ordinary laptops, cutting both model size and compute with a small, usually acceptable, accuracy cost.
- **Decompose the model** into cacheable streaming stages if your architecture is recurrent (encoder/decoder/state), so each 10-20ms chunk reuses hidden state instead of reprocessing history — this is what keeps causal streaming models fast frame-to-frame.

### 4.5 Latency budget — the number that decides if it "feels" real-time

Total round-trip delay a person notices starts becoming annoying past roughly 150ms one-way (a long-standing telecom guideline). Your enhancement engine should target a total **algorithmic delay under 20-40ms**, since it stacks with network/codec latency from the calling app itself:

- RNNoise-class models: ~10ms
- DeepFilterNet3-class models: ~30-40ms
- Your total budget = frame size + model compute time + buffer overhead. Smaller frames (e.g. 10ms instead of 20-40ms) reduce latency but increase per-frame overhead and can hurt quality, so this is a real engineering trade-off, not a free win.

---

## 5. Suggested Tech Stack

| Component | Recommended tools |
|---|---|
| Core DSP/AI runtime | C++ or Rust core (for latency-critical audio thread), ONNX Runtime for inference |
| Noise suppression model | RNNoise (baseline) + DeepFilterNet3 or a custom GTCRN/DPCRN model (quality tier) |
| AEC/AGC/VAD | WebRTC Audio Processing Module (via a Rust or C++ binding) |
| Windows integration | WASAPI (user-mode capture/render) + virtual audio device; APO route as a v2 path |
| macOS integration | Core Audio HAL Audio Server Plug-in (à la BlackHole), notarized, proper entitlements |
| Linux integration | PipeWire virtual sink/source (fastest to prototype) |
| Control app / UI | Native per-OS UI (Swift/AppKit on Mac, WinUI/C# on Windows) or a cross-platform shell (Tauri/Electron) talking to the native core over IPC |
| Model training | PyTorch, trained/fine-tuned on the Microsoft DNS Challenge dataset (open-source clean speech + noise corpus, ~500+ hours, purpose-built for this exact task) |

---

## 6. Suggested Build Roadmap (Android-first)

1. **Prototype (2-4 weeks):** Build the ONNX Runtime + RNNoise (INT8) pipeline as an Android library first, and prove it live inside **your own app's own audio capture** (a voice recorder / dictation / "clean my voice note" feature). This sidesteps every platform restriction in Section 9 and gets a real, demoable "install app → hear the difference" moment fast.
2. **MVP (1-2 months):** Ship the enhancement inside your own outgoing-audio pipeline for **VoIP calls placed through your own app** (build a lightweight calling/dialer feature using Android's Telecom `ConnectionService` + WebRTC, so you own the mic-to-network path end-to-end) and/or as **live enhancement during recording/streaming** within your app. Add AEC/AGC via the WebRTC Audio Processing Module.
3. **Distribution play (parallel track):** Start outreach for SDK integration into high-volume VoIP apps (WhatsApp Business API partners, Discord mobile, Google Meet, telecom-adjacent call-center software) — this is how you reach "other people's calls" on Android, since the OS won't let you do it invisibly (Section 9).
4. **Desktop expansion (after Android traction):** Bring the same enhancement core to Windows/macOS/Linux via the virtual-audio-device approach in Sections 2-3, where it genuinely can be system-wide on day one.
5. **Enterprise/OEM track (longer-term, high-value):** Pursue the same path Google, Samsung, and OnePlus used for native call noise cancellation — license or integrate your engine directly with an OEM/carrier as a pre-installed system component. This is a Forward-Deployed-Engineer-style deployment (bespoke integration into a partner's stack) and is the *only* route to enhancing literal cellular calls system-wide.

---

## 7. Limitations & How to Handle Them

| Limitation | Why it happens | Mitigation |
|---|---|---|
| **Windows kernel driver lockdown (April 2026+)** | Windows now requires new kernel drivers to pass Microsoft's WHCP certification; old cross-signing trust was revoked | Start with a **user-mode** virtual device (no kernel driver) to avoid this entirely; only pursue WHCP certification later if you need kernel-level performance |
| **macOS driver restrictions & notarization delays** | Apple requires Developer ID signing + notarization + explicit entitlements for any mic-related driver or app; legacy HAL plugins are deprecated | Use the modern Audio Server Plug-in pattern (same as BlackHole), request notarization early — audio-capture apps can face longer review, so budget time for it |
| **Two noise suppressors stacking and corrupting each other** | Every NS model assumes raw input; a second model degrades the first model's already-processed output | Auto-detect and prompt the user to disable the app's/OS's built-in noise suppression when your engine's virtual device is selected |
| **Quality vs. latency trade-off** | Better models (DeepFilterNet-class) need more compute time, adding delay | Ship tiered models (light/CPU-only default, heavier optional mode) and auto-select based on detected hardware |
| **Hardware heterogeneity (old/low-power CPUs, no GPU/NPU)** | Not everyone has an RTX GPU or Copilot+ NPU — but your whole pitch is "no special hardware" | Default to ultra-light CPU models (RNNoise-class, INT8-quantized) so the baseline experience works everywhere; treat GPU/NPU acceleration as a bonus, not a requirement |
| **Battery/CPU drain on laptops** | Continuous real-time inference is not free | Gate processing with VAD (skip heavy compute during silence), quantize aggressively, allow users to disable when on battery |
| **Virtual device conflicts** | Two virtual audio devices (e.g. your product + another one like Krisp or a game-capture tool) can both try to modify the same stream, causing echo/artifacts | Detect known conflicting virtual devices at install time and warn the user; document known incompatibilities clearly (Krisp does this) |
| **App compatibility gaps** | Some apps (especially security-sensitive ones like banking apps) deliberately block virtual microphones as an anti-fraud measure | Accept this as an inherent limitation of the virtual-device approach; document affected app categories rather than trying to work around security measures |
| **Musical noise / robotic voice artifacts** | Aggressive neural suppression can distort natural voice texture, especially at low SNR | Train on a diverse, large dataset (DNS Challenge-scale or larger), use perceptually-motivated loss functions, and expose an aggressiveness slider so users can back off if quality degrades |
| **Privacy perception of a mic-processing background service** | Users are naturally wary of anything with persistent microphone access | Process 100% on-device (no cloud roundtrip), show a clear "engine active" indicator, and be explicit in marketing/docs that no audio leaves the device |
| **Ongoing OS-update breakage** | Windows/macOS audio subsystems change across major updates and can silently break virtual drivers (a documented recurring pain point for tools like NVIDIA's virtual device) | Build automated regression testing against OS Insider/beta builds, and budget ongoing maintenance — this is a permanent cost of the category, not a one-time build problem |

---

## 8. Datasets & Resources for Training Your Own Model

- **Microsoft DNS Challenge dataset** — open-source, ~500-560 hours of clean speech (2,150+ speakers) plus ~180 hours / 60,000 noise clips across 150 classes, purpose-built for training noise-suppression models, with baseline ONNX models included. This is the standard starting point almost every model in this space (RNNoise's successors, DeepFilterNet, FullSubNet, GTCRN) benchmarks against.
- **VoiceBank+DEMAND** — smaller, commonly used secondary benchmark.
- **WebRTC Audio Processing Module source** — reference implementation for AEC/AGC/VAD to study or bind directly rather than reimplement.

---

## 9. Android — The Calling Question, In Detail

This is the single most important technical fact for your plan: **on Android, capturing or modifying the audio of a live cellular/VoLTE phone call requires the `CAPTURE_AUDIO_OUTPUT` permission — and Android will only grant that permission to privileged system apps (pre-installed by the OS or device manufacturer), never to a normal app installed from the Play Store.** This isn't a bug or an oversight you can engineer around — it's been deliberately locked down: Android 10 cut off the old workarounds, and in 2022 Google closed the last loophole (apps abusing the Accessibility API to grab call audio), removing hundreds of apps from the Play Store in the process. The only Android apps that still do real call-audio capture today (e.g. call recorders) either require the phone to be **rooted**, or ship as a **pre-installed system app** through a device-maker deal.

**The proof this is a hard wall, not a solved-if-you're-clever problem:** Google's own "Clear Calling" feature — real-time AI noise removal that cleans the audio for *both* sides of a call — only exists because Google *is* the maker of the Pixel's Phone app and OS. It shipped as a native, on-device Phone-app feature, not a downloadable app, and for years it only worked on cellular calls, not VoIP apps, precisely because of this same privilege wall — Google only extended it to VoIP apps starting with Pixel 10, once they built OS-level hooks for it. Samsung, OnePlus, and Xiaomi each had to build their own version natively into their own dialers for the same reason. No third party has ever shipped a Play Store app that does this to arbitrary cellular calls, because no third party can.

### What this means for your "install the app, calls sound better" goal

| Path | Reaches literal cellular calls? | "Just install it" simplicity? | Realistic for a startup? |
|---|---|---|---|
| **Enhance calls made through your own app** (build a calling/dialer feature using Android's `ConnectionService`/Telecom APIs + your own VoIP transport, or a WebRTC-based in-app calling feature) | No — only calls placed *through your app* | Yes — this is exactly "install app, make calls, they sound better" | **Yes — this is your realistic v1 on Android** |
| **Enhance your own recordings/dictation/streaming** | N/A | Yes | **Yes — fastest to ship, zero platform fights** |
| **SDK partnership with existing VoIP apps** (WhatsApp, Telegram, Meet, Discord mobile, call-center software) | Reaches those apps' calls | No — requires the other company to integrate you | Yes, but it's a business-development effort, not an engineering one |
| **Root-only system app** (like the call-recorder app BCR) | Yes, on rooted phones | No — most users won't root their phone | Not for "biggest market" — tiny power-user niche |
| **OEM/carrier licensing** (become the noise-cancellation engine baked into a phone maker's firmware) | Yes, system-wide, for every user of that device | Yes, from the end-user's perspective (it's just built in) | Yes — but this is an enterprise sales/partnership motion, not a Play Store launch |

**Bottom line for prioritization:** "install the app and every call sounds better, including regular phone calls" isn't achievable on Android for a third-party app — not by you, not by anyone, until an OS or device maker signs off. What *is* fully achievable, fast, and still hits a huge chunk of "calls" in your market: **build your own AI-enhanced calling experience** (a dialer/VoIP feature inside your app) rather than trying to invisibly intercept the native Phone app. Given how dominant WhatsApp/Telegram-style VoIP calling already is for personal calls in India, positioning as "the clearest way to make VoIP calls" is a real, defensible v1 — and it also happens to be the same virtual-audio-pipeline skillset you'll reuse for desktop later.

---

## 10. Building Your Own Android Calling App — Implementation Guide

This is the concrete "how it works" for v1: an app where you own the entire mic-to-network path, so your AI model can sit directly in it.

### 10.1 Architecture at a glance

```
[Your mic] → [WebRTC capture] → [Your AI model runs HERE, on raw PCM, before encoding]
→ [Opus encode] → [Network: SFU/media server] → [Other device: decode] → [Their speaker]
```

The critical property: **your enhancement runs entirely on the sending device, before the audio is ever compressed or sent.** The other person simply receives already-clean audio — there's no server-side processing needed, no extra hop, no privacy question about audio leaving the device unprocessed.

### 10.2 The exact injection point

Use **WebRTC's native Android SDK** for the call transport. Its `JavaAudioDeviceModule` reads raw mic audio via `AudioRecord` in fixed-size frames (10 ms chunks at your chosen sample rate) — and it exposes a **raw-audio callback** (a `samplesReadyCallback`/`AudioBufferCallback`-style hook) that fires right after capture, before the audio is handed off to be encoded. This is exactly where you run your model:

1. WebRTC captures a 10ms PCM frame from the mic.
2. Your callback receives that frame as a byte buffer.
3. Run your ONNX Runtime Mobile session (RNNoise/DeepFilterNet-class model, INT8) on the frame, in place.
4. Return the modified buffer — WebRTC continues its normal pipeline (AEC/AGC via the WebRTC Audio Processing Module, then Opus encoding, then network send) using your enhanced audio.

(There's also a lower-level C++ hook — `webrtc::CustomProcessing` inside the Audio Processing Module — if you're comfortable working in the NDK and want your model integrated even earlier in the chain. The Java-layer callback above is the faster path to a working prototype.)

### 10.3 Giving it a native call experience

Don't build call UI from scratch — integrate with Android's **Telecom framework** using a **self-managed `ConnectionService`** (Jetpack's `CallsManager`/Telecom library is the current recommended API):

- Declare the `MANAGE_OWN_CALLS` permission and register a `PhoneAccount` with `CAPABILITY_SELF_MANAGED`.
- In return you get: proper call concurrency (an incoming regular phone call won't just clash silently with your VoIP call), Bluetooth headset routing handled for you, and — as of recent Android versions — your calls can appear in the native system call log, so your app feels like a real calling app rather than a chat app with a call button bolted on.
- You still build and own your **own call UI** (self-managed = your interface, not the system dialer's).

### 10.4 Making incoming calls actually ring

This is the part most first-time VoIP builders get wrong: a normal push notification is not reliable enough to wake the app and start ringing before the caller gives up.

- Use **FCM high-priority *data* messages** (not notification messages) to wake your app in the background.
- That triggers a **foreground service**, declared with `foregroundServiceType="phoneCall"` (mandatory on Android 14+, along with the matching `FOREGROUND_SERVICE_PHONE_CALL` permission) — skipping this throws a crash on the very first real call.
- The service raises a full-screen incoming-call notification and starts ringing.
- Runtime permissions you'll need: `RECORD_AUDIO`, `READ_PHONE_STATE`, `POST_NOTIFICATIONS` (Android 13+).

### 10.5 Don't build your own signaling/media server from scratch

Building your own STUN/TURN/SFU infrastructure is a multi-month distraction from the part that's actually your product (the AI). Use an existing WebRTC platform and keep your AI processing entirely client-side, upstream of it:

- **LiveKit** is the pick most builders in your position land on: open-source (self-host for free, roughly $60-200/month in server costs at moderate scale) or pay-as-you-go LiveKit Cloud (fractions of a cent per participant-minute), with a native Android SDK, so you're not fighting WebRTC plumbing directly. Agora and Twilio Video are viable paid alternatives with more enterprise polish but higher and less predictable costs at your stage.
- Your app connects to the SFU as a normal WebRTC client — the only thing you've changed is that the audio it's sending has already passed through your model.

### 10.6 What to take care of (the real gotchas)

| Issue | Why it bites | What to do |
|---|---|---|
| **OEM background-kill behavior** | Xiaomi (MIUI), OnePlus, Vivo, and Oppo are notorious for aggressively killing background services to save battery — which will silently break incoming calls | Prompt users to whitelist the app / disable battery optimization for it during onboarding; test on real devices from these OEMs, not just Pixel/emulator |
| **Network latency now matters, not just your model** | Your total delay budget is network RTT + jitter buffer + Opus codec + your AI model's ~10-40ms — a slow network can make even a great model feel laggy | Keep your own algorithmic addition on the lighter end (RNNoise-class) for the calling feature specifically; save heavier models for recording/non-realtime features |
| **The cold-start / network-effect problem** | A calling app is only useful if the person you're calling also has it — this is the hardest part of the whole plan, harder than any of the engineering | Consider entering through a context where both sides already have a reason to install (a community, a business tool, a customer-support flow) rather than competing head-on with WhatsApp for general personal calling from day one |
| **Play Store scrutiny on calling-app permissions** | `MANAGE_OWN_CALLS`, `READ_PHONE_STATE`, and foreground-service declarations get extra review for communication-category apps | Request only what you use, and be ready to justify each permission in your Play Console submission |
| **SFU costs scale with usage** | Managed WebRTC platforms bill per participant-minute; costs are trivial at prototype scale but compound with growth | Model your expected minutes early, and keep the option to self-host LiveKit (flat server cost instead of per-minute) once you have real usage |
| **Device/OEM audio hardware diversity** | Mic quality, hardware AEC support, and audio latency vary a lot across the Android device landscape | Build a small test matrix (a handful of representative budget/mid/flagship devices) rather than assuming Pixel-like behavior everywhere |

---

## Sources

- [NVIDIA Broadcast / RTX Voice overview](https://www.nvidia.com/en-us/geforce/broadcasting/broadcast-app/)
- [How Krisp Microphone/Speaker work (virtual device architecture)](https://help.krisp.ai/hc/en-us/articles/4402174576402-How-Krisp-Microphone-and-Krisp-Speaker-work)
- [Windows Studio Effects overview — Microsoft Learn](https://learn.microsoft.com/en-us/windows/apps/develop/windows-integration/studio-effects)
- [Windows Audio Processing Object (APO) architecture — Microsoft Learn](https://learn.microsoft.com/en-us/windows-hardware/drivers/audio/audio-processing-object-architecture)
- [Advancing Windows driver security — kernel trust policy change, April 2026](https://techcommunity.microsoft.com/blog/windows-itpro-blog/advancing-windows-driver-security-removing-trust-for-the-cross-signed-driver-pro/4504818)
- [BlackHole — open-source macOS Core Audio virtual device (HAL plugin reference)](https://github.com/t-scale/BlackHole)
- [PipeWire virtual devices guide](https://www.benashby.com/resources/pipewire-virtual-devices/)
- [RNNoise vs DeepFilterNet3 comparison](https://noisereducerai.com/blogs/deepfilternet-ai-noise-reduction/)
- [DeepFilterNet2: real-time speech enhancement on embedded devices (paper)](https://arxiv.org/pdf/2205.05474)
- [FullSubNet: full-band/sub-band fusion for real-time speech enhancement (paper)](https://arxiv.org/pdf/2010.15508)
- [WebRTC Audio Processing Module docs](https://github.com/maitrungduc1410/webrtc/blob/master/modules/audio_processing/g3doc/audio_processing_module.md)
- [ONNX Runtime quantization guide](https://www.meegle.com/en_us/topics/quantization/quantization-in-onnx)
- [Microsoft DNS Challenge dataset (GitHub)](https://github.com/microsoft/DNS-Challenge)
- [Android `CAPTURE_AUDIO_OUTPUT` — privileged/system-only permission (MITRE ATT&CK)](https://attack.mitre.org/techniques/T1429/)
- [Android sharing-audio-input docs — privileged vs. ordinary app capture rules](https://developer.android.com/media/platform/sharing-audio-input)
- [BCR call recorder — requires root or system-app install to get `CAPTURE_AUDIO_OUTPUT`](https://github.com/chenxiaolong/BCR/blob/v1.30/README.md)
- [Google Pixel Clear Calling — official support page](https://support.google.com/pixelphone/answer/13017032?hl=en)
- [Clear Calling explained — cellular-only for years, VoIP support added only on Pixel 10](https://www.trustedreviews.com/explainer/what-is-googles-clear-calling-4358589)
- [WebRTC AudioDeviceModule docs — capture callback architecture](https://webrtc.googlesource.com/src/+/HEAD/modules/audio_device/g3doc/audio_device_module.md)
- [How 100ms built raw-audio access into WebRTC's Android capture pipeline](https://www.100ms.live/blog/webrtc-audio-streaming-android)
- [Android Telecom framework overview — Google](https://developer.android.com/develop/connectivity/telecom)
- [Self-managed ConnectionService reference](https://grokipedia.com/page/Self-managed_ConnectionService_Android)
- [Android foreground service types required (Android 14+)](https://developer.android.com/about/versions/14/changes/fgs-types-required)
- [Android calling-app reference architecture — push, foreground services, ConnectionService](https://www.forasoft.com/blog/article/android-calling-app-must-have-features-404)
- [LiveKit vs Agora vs Twilio — cost and self-hosting comparison 2026](https://celloip.com/blog/livekit-vs-agora-vs-twilio-cost/)

