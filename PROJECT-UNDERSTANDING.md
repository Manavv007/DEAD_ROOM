# Project Understanding — AI-Enhanced Calling App

Settled after a grill-me session against `AI-Voice-Enhancement-Engine-Report.md` and
`Android-Calling-App-Implementation-Plan.md`. This is the single source of truth for
scope going into implementation — supersedes anything in those two source docs where
they conflict.

## One-line product

An Android app that looks and feels like a normal contacts/dialer app, where every
call is an internet (VoIP) call automatically cleaned of background noise by an
on-device AI model. Not a modification of real cellular calls — a self-contained
calling app you own end to end.

## Who it's for

Open audience — "everyone who wants to make internet calls with no background
noise," not a bounded pilot group. In practice, first real users will be friends/
family personally invited via an invite link. No growth or acquisition mechanism
is being built yet; that's a distraction until the core call-quality loop is proven.

## Builder context (shapes the whole plan)

- Solo build, no co-founder/hire assumed as critical path
- First Android app ever built — no prior Android, Kotlin, or WebRTC experience
- Budget: effectively $0, aiming to stay on free tiers as long as possible
- Test devices available: Redmi, Mi, OnePlus, Google Pixel

Given zero prior Android/WebRTC experience, the original "3-4 months, one focused
developer" estimate from the implementation plan is best-case, not a commitment.
Expect it to run longer, especially through the first two phases.

## Explicit non-goals / out of scope for v1

- **iOS** — not supported. State this to users upfront so it isn't a surprise churn
  reason.
- **Real cellular/VoLTE call enhancement** — technically impossible for a third-party
  Play Store app (`CAPTURE_AUDIO_OUTPUT` is privileged/system-app only; confirmed in
  the source report, Section 9). This app enhances calls placed *through it*, not the
  native Phone app.
- **`ROLE_DIALER` (becoming the system default dialer)** — not requested. Taking over
  `ROLE_DIALER` means implementing `InCallService` and becoming responsible for real
  SIM-based calls too. Staying a regular app with its own self-managed
  `ConnectionService` gets the "feels like a real calling app" experience (native
  call log entries, full-screen ringing, proper Bluetooth/audio-focus handling)
  without that scope explosion.
- **Bulk contact-hash discovery (WhatsApp-style "who's already on the app")** — ruled
  out both on privacy-engineering cost grounds and because Google Play introduced a
  Contacts Permissions policy (April 2026) restricting broad `READ_CONTACTS` access
  for new apps; the Android Contact Picker is now the required pattern for apps that
  don't strictly need full contact-list access. See Discovery section below.
- **Desktop (Windows/macOS/Linux) and OEM/carrier licensing tracks** from the source
  report — ignored entirely until the Android version proves the core loop works and
  is wanted. Not planned, not scoped, revisit later as a separate decision.
- **DeepFilterNet3 "Studio Mode"** — deferred past the first working version. RNNoise
  alone is enough to answer the only question that matters right now: does AI noise
  cleanup make calls feel meaningfully better.
- **Monetization** — pre-monetization by design at this stage. No pricing model yet;
  decide after real usage exists.
- **A defined success/exit bar for "is this working"** — deliberately deferred. Focus
  is on building the thing first, not on a falsifiable pilot metric. Flagged as a gap
  to revisit if this becomes a real product/business decision later (funding, quitting
  a job, etc.) rather than a build-to-learn project.

## Architecture

```
[Your mic] → [WebRTC capture via LiveKit Android SDK]
           → [RNNoise model runs HERE, via capturePostProcessor, on raw PCM before encode]
           → [AEC/AGC (WebRTC APM, via LiveKit)] → [Opus encode] → [LiveKit SFU] → [Other device]
```

Confirmed technical fact (not assumed from the source report): LiveKit's Android SDK
exposes the exact injection point needed — `AudioProcessorInterface`, registered via
`AudioProcessingController.capturePostProcessor` — so the AI model can run on the raw
mic PCM before AEC/AGC and Opus encoding, entirely within LiveKit's own SDK. No need
to drop to raw WebRTC/NDK (`webrtc::CustomProcessing`) as the source report's fallback
path suggested.

Four systems, matching the source implementation plan:
1. **The app itself** (Kotlin, native Android)
2. **Call routing** — LiveKit (self-hosted, open-source SFU), not built from scratch
3. **A lightweight backend** — accounts, invite-link based discovery, LiveKit token
   issuance
4. **The AI model** — RNNoise, via ONNX Runtime Mobile, INT8-quantized

## AI enhancement engine

- v1 model: **stock pretrained RNNoise** via ONNX Runtime Mobile, INT8-quantized.
  Not training/fine-tuning a custom model for v1 — no training infrastructure work
  until pilot feedback specifically says quality is the blocker.
- ~10ms added latency, runs on any CPU, no GPU/NPU dependency (matches the source
  report's core differentiation thesis vs. Krisp/NVIDIA Broadcast/Windows Studio
  Effects).
- AEC/AGC/VAD: via WebRTC's own Audio Processing Module, already wired through
  LiveKit — not reimplemented.
- "Studio Mode" (DeepFilterNet3-class, heavier/better) is a real v2 feature, not v1.

## Native call experience

- Self-managed `ConnectionService` (Jetpack `CallsManager`/Telecom library) —
  `MANAGE_OWN_CALLS` permission, `PhoneAccount` with `CAPABILITY_SELF_MANAGED`.
- Incoming call wake-up: FCM high-priority *data* message → foreground service
  (`foregroundServiceType="phoneCall"`, mandatory Android 14+) → full-screen
  incoming-call UI + ringing.
- Build order matters here: validate AI enhancement on a simple raw audio path
  first (Phase 2), *then* integrate into `ConnectionService` (Phase 3) — don't
  debug both unknowns (audio routing changes + AI correctness) at once.

## Discovery / "who can I call"

Not bulk contact-hash matching (ruled out — see non-goals). Instead:
- **Android Contact Picker** for manual actions — user explicitly picks a contact
  to invite or call, no broad `READ_CONTACTS` grant needed.
- **Invite-link/code based discovery** — each user gets a shareable link/code;
  opening it on the app registers the connection between the two users. This is
  Play-policy-safe under the April 2026 Contacts Permissions policy and avoids the
  entire contact-discovery privacy engineering burden (rate limiting, hash-lookup
  symmetry, anti-scraping) that the source report flagged as a real risk area for
  WhatsApp/Telegram-style discovery.
- vCF-file contact sharing (user's original idea) is a manual contact-*transfer*
  mechanism, not app-discovery — not needed once invite links cover discovery;
  can be revisited later as a nice-to-have if manual contact import is wanted.

## Hosting / cost

Confirmed real, not aspirational — a genuinely near-$0/month starting point:
- **LiveKit**: open-source server is free to self-host at any scale (you only pay
  for the box). A small VPS (e.g. Hetzner CX22 class, ~$4/mo, or their cheaper ARM
  CAX line) is enough for early low-concurrency use — far more than needed for a
  handful of early users.
- **Firebase Spark (free) plan**: covers phone-auth (free up to 50,000 MAU before
  any charge applies) and FCM (free at any scale) — both used as planned with no
  cost at this stage.
- Total realistic starting cost: **$0-5/month**.

## Build order (revised for zero prior Android experience)

| Phase | Goal |
|---|---|
| **0.5 (new — inserted)** | Thinnest possible proof: two phones, one LiveKit room, hear each other. No AI, no ConnectionService, no UI polish. De-risks "can I get audio between two phones at all" before layering anything else on top. |
| **1** | Real in-app dialer UI wired to LiveKit — functional VoIP MVP |
| **2** | RNNoise via ONNX Runtime Mobile wired into `capturePostProcessor`; A/B toggle on/off to confirm it's audibly working |
| **3** | Self-managed `ConnectionService` + FCM wake-up/ringing — native call feel |
| **4** | Invite-link based discovery (not contact-hash matching) |
| **5** | Hardening across Redmi/Mi/OnePlus/Pixel — OEM background-kill behavior, permission flows, crash/latency monitoring |
| **6+** | Wider rollout — no defined metric gate yet; deferred by explicit choice |

## Key facts confirmed during grilling (not assumptions)

- LiveKit Android SDK's `AudioProcessorInterface` / `AudioProcessingController.capturePostProcessor`
  is the real, existing hook for pre-encode raw-audio AI processing — verified against
  LiveKit's own docs, not inferred from the source report alone.
- Google Play's April 2026 Contacts Permissions policy restricts broad `READ_CONTACTS`
  use for apps targeting Android 17/API 37+; the Contact Picker is the required
  alternative unless an app can prove it cannot function without full access — a
  dialer app is unlikely to win that argument, so bulk discovery was designed out
  rather than risked.
- LiveKit OSS self-hosting has no license cost at any scale; Firebase Spark plan
  covers phone auth and FCM at no cost within generous limits (50,000 MAU for auth).

## Open items deliberately left unresolved (by choice, not oversight)

- No falsifiable success/exit bar for the project yet
- No monetization model yet
- No iOS plan yet (explicit non-goal for v1, revisit after Android core loop works)
- No desktop/OEM plan yet (explicit non-goal for now)
- Studio Mode (DeepFilterNet3) timing beyond "after v1 works" not yet scheduled
