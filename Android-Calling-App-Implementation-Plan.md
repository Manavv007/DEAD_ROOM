# End-to-End Implementation Plan: AI-Enhanced Calling App (Android)

**Product in one line:** A WhatsApp-style contacts-and-dialer app where every call is an internet (VoIP) call, automatically cleaned of background noise by an on-device AI model.

This plan builds on the technical research already done (see the companion report) and organizes it into an actual build order.

---

## 1. System Architecture

```
┌─────────────────────────────┐         ┌─────────────────────────────┐
│         Your Phone           │         │        Friend's Phone        │
│                               │         │                               │
│  Mic → [AI Noise Model] →    │         │   ← Speaker ← Opus Decode     │
│  Opus Encode → WebRTC        │         │            ↑                  │
│         │                    │         │            │                  │
└─────────┼────────────────────┘         └────────────┼──────────────────┘
          │                                            │
          └───────────────► LiveKit SFU ◄──────────────┘
                          (media relay)
          ┌────────────────────────────────────────┐
          │      Your Backend (small server)         │
          │  - User accounts / phone verification    │
          │  - Contact discovery (who else has app)  │
          │  - Push notification trigger (FCM)        │
          └────────────────────────────────────────┘
```

Four things need to exist: **(1) the app itself, (2) a call-routing server (SFU), (3) a lightweight backend for accounts/contacts/push, (4) the AI model running inside the app.** You build 1, 3, 4. You use an existing open-source product for 2.

---

## 2. Component-by-Component Plan

### 2.1 Account & identity
- Phone-number-based signup with OTP verification — use **Firebase Authentication (Phone)** or **Twilio Verify** rather than building SMS delivery yourself.
- Store: phone number (hashed for lookup), display name, profile info, push token.

### 2.2 Contact discovery ("who's already on the app")
This is the mechanism that makes it feel like WhatsApp — you open the app, and it shows which of your phone contacts already have it.
- **How it works:** the app reads the device's local contact list (`READ_CONTACTS` permission), hashes each phone number, and sends only the hashes to your server, which checks them against your registered-user table and returns matches.
- **Be deliberate about privacy here** — this exact feature is where WhatsApp and Telegram have both taken real criticism and had real vulnerabilities (researchers have repeatedly shown that phone-number hashes are reversible at scale, and that unauthenticated "is this number registered" queries can be scraped by the millions). Do it right from day one:
  - Rate-limit and authenticate every discovery request to a logged-in session (never allow anonymous bulk lookups).
  - Return identical responses whether a number is found or not found, so the API can't be used to probe arbitrary numbers.
  - Let users opt out of contact upload entirely and still use the app by direct number entry.

### 2.3 Call routing (signaling + media)
- Use **LiveKit** (self-hosted, free, ~$60-200/month in server costs at moderate scale, or LiveKit Cloud pay-as-you-go). It gives you room/session management, STUN/TURN, and an Android client SDK, so you're not building WebRTC plumbing from scratch.
- Your backend's only job here is to issue each user a short-lived LiveKit access token when they start a call — LiveKit handles the actual media routing.

### 2.4 The calling experience (native feel)
- Use a **self-managed `ConnectionService`** (Android's Telecom framework via the Jetpack `CallsManager` library) so calls get proper system treatment — Bluetooth routing, call concurrency with real cellular calls, and (on recent Android) native call-log entries.
- **Incoming call wake-up:** FCM high-priority *data* message → starts a foreground service declared with `foregroundServiceType="phoneCall"` → shows a full-screen incoming-call UI and rings.

### 2.5 The AI enhancement engine
- Model: start with **RNNoise** (tiny, ~10ms latency, runs comfortably on any CPU) via **ONNX Runtime Mobile**, INT8-quantized.
- Injection point: WebRTC's Android SDK exposes a raw-audio callback right after mic capture and before encoding — this is where each 10ms frame passes through your model before being handed back into the normal AEC/AGC → Opus encode → send pipeline.
- Add a **"Studio Mode" toggle** later using a DeepFilterNet-class model for users on stronger hardware who want a bigger quality jump and can tolerate a little more latency.

---

## 3. Build Order (Phased)

| Phase | Goal | What "done" looks like |
|---|---|---|
| **0 — Setup (1-2 weeks)** | Environment ready | Android project scaffolded, LiveKit self-hosted dev instance running, Firebase project created |
| **1 — Bare VoIP MVP (3-5 weeks)** | Two phones can call each other over the internet | Tap a contact, place a LiveKit call, hear each other — no AI, no native call UI yet, just functional |
| **2 — AI enhancement (2-4 weeks)** | Noise cancellation is live | RNNoise via ONNX Runtime running inline on the mic stream before it's sent; you can A/B toggle it on/off and hear the difference |
| **3 — Native call UX (3-4 weeks)** | Feels like a real phone app | Self-managed ConnectionService integrated, FCM wake-up + ringing works reliably even when the app is killed, full-screen incoming call UI |
| **4 — Contacts & accounts (2-3 weeks)** | WhatsApp-style contact list | Phone OTP signup, contact-hash discovery backend, contact list UI |
| **5 — Hardening (ongoing)** | Survives the real world | Tested on Xiaomi/OnePlus/Vivo/Oppo devices with battery-optimization prompts added; permission flows polished; crash/latency monitoring in place |
| **6 — Pilot launch** | Real users, real feedback | Closed beta with a group that has a built-in reason to both install (see Section 4) |

Realistic total to a testable pilot: roughly **3-4 months** for one focused developer, less if you bring in help for the backend/contacts piece while you focus on the AI + native-call work.

---

## 4. Things to Take Care Of

| Risk | Mitigation |
|---|---|
| **The cold-start problem** — a calling app is worthless if the other person doesn't have it | Don't launch as "a new WhatsApp." Launch inside a group that already has a shared reason to install together — a college community, a team, a business's customer line — so the network exists on day one instead of needing to be built from zero |
| **OEM background-kill** (Xiaomi/OnePlus/Vivo/Oppo kill background services aggressively) | Add an onboarding step that walks users through disabling battery optimization for the app; test on real devices from these brands, not just emulator/Pixel |
| **Contact-discovery privacy** | Rate-limit, authenticate, and give identical responses for found/not-found lookups (see 2.2); let users skip contact upload entirely |
| **Play Store permission scrutiny** | You only need normal/runtime permissions (mic, notifications, foreground service, contacts) — none of the restricted Call Log/SMS permission group, since you're not touching real cellular calls at all |
| **Latency stacking** | Keep the always-on model light (RNNoise-class) so your addition stays under ~10-15ms; save heavier models for non-realtime features |
| **SFU cost at scale** | Self-host LiveKit for a flat cost while small; only move to usage-based cloud pricing once minutes are predictable |
| **Device/audio fragmentation** | Build a small test matrix of budget/mid/flagship Android devices — mic quality and hardware AEC support vary a lot |

---

## 5. Tech Stack Summary

| Layer | Choice |
|---|---|
| App language | Kotlin (Android native — best fit for Telecom/ConnectionService integration) |
| Call transport | WebRTC (via LiveKit's Android SDK) |
| Media/signaling server | LiveKit (self-hosted to start) |
| AI inference | ONNX Runtime Mobile, INT8-quantized RNNoise (v1), DeepFilterNet3-class model (v2 "Studio Mode") |
| Native call integration | Jetpack Telecom (`CallsManager`) — self-managed `ConnectionService` |
| Push notifications | Firebase Cloud Messaging (high-priority data messages) |
| Auth | Firebase Authentication (Phone/OTP) |
| Backend | Lightweight service (Node/Python/Go — your choice) for accounts, contact-hash matching, LiveKit token issuance |
| Database | Postgres or Firestore for user records and contact-hash lookups |

---

## 6. Sources

- [LiveKit vs Agora vs Twilio — cost and self-hosting comparison 2026](https://celloip.com/blog/livekit-vs-agora-vs-twilio-cost/)
- [Android Telecom framework overview — Google](https://developer.android.com/develop/connectivity/telecom)
- [Android calling-app reference architecture — push, foreground services, ConnectionService](https://www.forasoft.com/blog/article/android-calling-app-must-have-features-404)
- [Android foreground service types required (Android 14+)](https://developer.android.com/about/versions/14/changes/fgs-types-required)
- [Breaking & Fixing Contact Discovery in Mobile Messengers (TU Darmstadt/TU Graz/Uni Würzburg research)](https://contact-discovery.github.io/)
- [WhatsApp contact-discovery hash-reversal and scraping risk analysis](https://undercodetesting.com/the-whatsapp-contact-discovery-hack-how-100-million-numbers-were-scraped-and-what-it-means-for-digital-privacy/)
- [WebRTC AudioDeviceModule capture callback architecture](https://webrtc.googlesource.com/src/+/HEAD/modules/audio_device/g3doc/audio_device_module.md)
