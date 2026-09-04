# OnlyMe — End-Product Architecture

```mermaid
flowchart TB
    %% =========================
    %% USER-FACING DEVICES
    %% =========================
    subgraph Caller["📱 Caller (Android — Redmi / Mi / OnePlus / Pixel)"]
        direction TB
        CallerUI["Dialer UI<br/>(Kotlin / Jetpack)<br/>• Contacts list<br/>• Call button<br/>• Recent calls"]
        CallerFGS["Foreground Service<br/>(foregroundServiceType=phoneCall)<br/>survives backgrounding"]
        CallerConn["Self-managed<br/>ConnectionService<br/>(MANAGE_OWN_CALLS)"]
        CallerCallUI["Active Call UI<br/>Mute · Speaker · Hangup<br/>AI Toggle · Timer"]
        CallerAudio["LiveKit Android SDK<br/>Room + LocalAudioTrack<br/>AudioBufferCallback hook"]
        CallerJNI["JNI Bridge<br/>librnnoise_jni.so<br/>(xiph/rnnoise C source)"]
        CallerRN["RNNoise DSP<br/>480 samples / 10 ms<br/>48 kHz mono PCM-16"]
        CallerAEC["WebRTC APM<br/>AEC + AGC + HPF<br/>(NS OFF to avoid stacking)"]
        CallerMic["🎤 Microphone<br/>(AudioRecord, 48 kHz mono)"]
        CallerSpk["🔊 Speaker<br/>(AudioTrack playback)"]

        CallerUI --> CallerConn
        CallerConn --> CallerCallUI
        CallerUI --> CallerAudio
        CallerCallUI -.controls.-> CallerAudio
        CallerMic --> CallerRN
        CallerRN --> CallerAEC
        CallerAEC -- "Opus encode" --> CallerAudio
        CallerAudio -- "Opus decode + jitter buffer" --> CallerSpk
        CallerJNI -.wraps.-> CallerRN
        CallerFGS -.holds.-> CallerAudio
    end

    subgraph Callee["📱 Callee (Android — any supported device)"]
        direction TB
        CalleeUI["Dialer UI"]
        CalleeFGS["Foreground Service<br/>phoneCall type"]
        CalleeIncoming["Full-screen<br/>Incoming Call UI<br/>(over lockscreen)"]
        CalleeConn["Self-managed<br/>ConnectionService"]
        CalleeCallUI["Active Call UI"]
        CalleeAudio["LiveKit Android SDK"]
        CalleeAEC["WebRTC APM<br/>AEC + AGC + HPF"]
        CalleeMic["🎤 Microphone"]
        CalleeSpk["🔊 Speaker"]

        CalleeUI --> CalleeConn
        CalleeIncoming --> CalleeConn
        CalleeConn --> CalleeCallUI
        CalleeCallUI -.controls.-> CalleeAudio
        CalleeMic --> CalleeAEC
        CalleeAEC -- "Opus encode" --> CalleeAudio
        CalleeAudio -- "Opus decode + jitter buffer" --> CalleeSpk
        CalleeFGS -.holds.-> CalleeAudio
    end

    %% =========================
    %% FIREBASE (managed)
    %% =========================
    subgraph Firebase["☁️ Firebase (free tier)"]
        direction LR
        FCM["FCM<br/>high-priority DATA messages<br/>(not notification)<br/>• room name<br/>• callee LiveKit token<br/>• caller identity"]
        PhoneAuth["Phone OTP Auth<br/>(free up to 50k MAU)"]
        FCMTokenDB[("Firestore<br/>uid → fcm_token<br/>uid → displayName")]
    end

    %% =========================
    %% BACKEND (our code)
    %% =========================
    subgraph Backend["🖥️ Backend API (Node/Python/Go on VPS)"]
        direction TB
        API["REST API<br/>• POST /auth/verify-otp<br/>• POST /users/register-fcm<br/>• POST /call/initiate<br/>• POST /invite/create<br/>• POST /invite/redeem<br/>• GET /users/:uid (lookup)"]
        InviteSvc["Invite Service<br/>code/short-link<br/>→ uid mapping"]
        TokenSvc["LiveKit Token Issuer<br/>(holds API_SECRET;<br/>never shipped in APK)"]
        RoomSvc["Room Manager<br/>generates unique<br/>room names per call"]
        Users[("User Store<br/>uid, phone,<br/>fcm_token, name,<br/>created_at")]
    end

    %% =========================
    %% LIVEKIT SFU (self-hosted)
    %% =========================
    subgraph LiveKit["🌐 LiveKit SFU (self-hosted on Hetzner/DO VPS ~$4-5/mo)"]
        direction TB
        Edge["Edge Service<br/>wss://call.example.com:443<br/>(Caddy + Let's Encrypt)"]
        SFU["SFU Core<br/>• Opus transcode<br/>• Simulcast (future)<br/>• Recording hooks"]
        TURN["TURN-over-443<br/>(TCP fallback for<br/>UDP-blocking networks)"]
        MediaPorts["UDP 7882+<br/>(RTP media)"]
        Edge --> SFU
        TURN -.fallback.-> SFU
        SFU --- MediaPorts
    end

    %% =========================
    %% FLOWS — Call initiation
    %% =========================
    CallerUI -- "1. tap 'Call Alice'" --> API
    API -- "2. lookup uid<br/>read fcm_token" --> Users
    API -- "3. mint 2 LiveKit tokens<br/>(caller + callee)" --> TokenSvc
    API -- "4. allocate room name" --> RoomSvc
    API -- "5. return caller token<br/>+ room name" --> CallerUI
    API -- "6. push to callee<br/>(room + token)" --> FCM

    %% =========================
    %% FLOWS — Callee wakes
    %% =========================
    FCM -- "7. data msg wakes app<br/>→ start Foreground Service<br/>→ show Incoming Call UI" --> CalleeFGS
    CalleeFGS --> CalleeIncoming

    %% =========================
    %% FLOWS — Both connect to SFU
    %% =========================
    CallerAudio -- "8. WebSocket connect<br/>wss://call.example.com<br/>(publish mic + subscribe)" --> Edge
    CalleeAudio -- "9. WebSocket connect<br/>+ publish + subscribe" --> Edge
    CalleeCallUI -.after Accept.-> CalleeAudio

    %% =========================
    %% FLOWS — Media path
    %% =========================
    SFU -- "10. relay Opus RTP<br/>(UDP 7882 / TURN:443)" --> CallerAudio
    SFU -- "11. relay Opus RTP" --> CalleeAudio

    %% =========================
    %% FLOWS — Invite-link discovery
    %% =========================
    CallerUI -. "12. 'Share invite link'<br/>generate code" .-> API
    API -. "13. code → uid" .-> InviteSvc
    CalleeUI -. "14. open invite URL<br/>/invite/redeem?code=…" .-> API
    API -. "15. resolves to uid<br/>caller+callee now linked" .-> InviteSvc

    %% =========================
    %% FLOWS — Auth
    %% =========================
    CallerUI -. "onboarding:<br/>enter phone #" .-> PhoneAuth
    CalleeUI -. "onboarding:<br/>enter phone #" .-> PhoneAuth
    PhoneAuth -. "OTP verified" .-> API
    API -. "create / fetch user<br/>store fcm_token" .-> Users
    API -. "cache token for push" .-> FCMTokenDB

    %% =========================
    %% STYLING
    %% =========================
    classDef device fill:#e3f2fd,stroke:#1565c0,stroke-width:2px,color:#0d47a1
    classDef audio fill:#fff3e0,stroke:#e65100,stroke-width:2px,color:#bf360c
    classDef backend fill:#f3e5f5,stroke:#6a1b9a,stroke-width:2px,color:#4a148c
    classDef firebase fill:#fff8e1,stroke:#f57c00,stroke-width:2px,color:#e65100
    classDef livekit fill:#e8f5e9,stroke:#2e7d32,stroke-width:2px,color:#1b5e20

    class CallerUI,CallerFGS,CallerConn,CallerCallUI,CalleeUI,CalleeFGS,CalleeIncoming,CalleeConn,CalleeCallUI device
    class CallerAudio,CallerJNI,CallerRN,CallerAEC,CallerMic,CallerSpk,CalleeAudio,CalleeAEC,CalleeMic,CalleeSpk audio
    class API,InviteSvc,TokenSvc,RoomSvc,Users,Backend backend
    class FCM,PhoneAuth,FCMTokenDB,Firebase firebase
    class Edge,SFU,TURN,MediaPorts,LiveKit livekit
```

## Reading guide

| # | What happens | Where it runs |
|---|---|---|
| **Onboarding** | Phone # → Firebase OTP → backend creates user, stores FCM token, display name | App → Firebase → Backend |
| **1–7** | Caller taps Call → backend mints 2 LiveKit tokens, allocates room name, returns caller token + fires FCM data message to callee | App → Backend → Firebase → Callee |
| **8–9** | Both apps open WebSocket to `wss://call.example.com`, join the same room, publish mic + subscribe to peer's track | App → LiveKit Edge |
| **10–11** | SFU relays Opus RTP between the two peers (UDP 7882, TURN-over-443 fallback). **RNNoise runs only on the sender side, in the AudioBufferCallback before Opus encode** — callee receives already-cleaned audio | LiveKit SFU |
| **12–15** | Invite-link discovery: caller generates a short code, shares it, callee redeems it; both uids now linked | Backend → any messenger |

## What makes it the *end* product (vs. current state)

Today only **phases 0.5 + 2** are done: two phones on a LAN can talk, noise is removed, but URLs/tokens are typed by hand.

| Phase | Status | What the end product adds |
|---|---|---|
| **1** Dialer UI | ❌ | Contacts, call button, active-call UI |
| **3** `ConnectionService` + FCM wake | ❌ | Native call feel (full-screen ring over lockscreen, Bluetooth/audio focus, native call-log entry) — without becoming system default dialer |
| **3** VPS deploy | ❌ | Public `wss://` domain, TLS, TURN fallback, rotated secrets |
| **4** Backend + invite discovery | ❌ | Token issuance server-side, FCM push, invite links instead of manual URL typing |
| **5** OEM hardening | ❌ | Survives Redmi/Mi/OnePlus background-kill, permission UX, crash/latency monitoring |

The diagram above shows all five of those wired in — i.e. the end-state target, not the running prototype.