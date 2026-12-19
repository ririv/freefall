# Freefall Android

Native Android 11+ client for the Freefall Python Brain. No root, device
admin or hidden permissions. This is an experimental development build,
not a production app or a Play Store distribution.

## Connect remotely (recommended)

Run the Brain on a trusted server with a real model and local model API keys.
Set `drive_allowed = true` in the Brain's Freefall configuration to authorize
automated device input. Keep confirmations enabled so risky actions can ask
the user. Set the separate session authentication token; it is not an owner
token and does not grant owner privileges.

    export FREEFALL_SESSION_TOKEN="$(openssl rand -hex 32)"
    freefall serve --host 127.0.0.1 --port 8765 --provider <your-provider> --decider <your-decider>

Do not share the token publicly. Keep the Python WebSocket listener on
loopback and expose it through an HTTPS/TLS reverse proxy with a trusted
certificate that preserves the Authorization header and WebSocket upgrade.
For example, a Caddyfile on that server:

    brain.example.com {
        reverse_proxy /v1/session 127.0.0.1:8765
    }

Alternatively, terminate TLS in Brain directly using a certificate trusted by
Android:

    export FREEFALL_TLS_CERT=/path/to/fullchain.pem
    export FREEFALL_TLS_KEY=/path/to/privkey.pem
    freefall serve --host 0.0.0.0 --port 8765 --provider <your-provider>

Then use `wss://brain.example.com:8765/v1/session`. Direct TLS requires the
session token, cert and key. Never expose a cleartext Brain port to the Internet.

In the Android app enter `wss://brain.example.com/v1/session` and the token.
The APK validates TLS normally, requires a token for remote connections,
rejects cleartext remote endpoints/redirects, and does not save the token.
The Brain checks the token on every WebSocket when configured. For local
development, `adb reverse tcp:8765 tcp:8765` and
`ws://127.0.0.1:8765/v1/session` with the optional local token still work.

## Build

Build on Linux or macOS with JDK 17, Android SDK 35, Gradle 8.9, current stable Rust and NDK 27.2.12479018 (or set ANDROID_NDK_HOME to an installed NDK). Install the Rust targets first:

    rustup target add aarch64-linux-android x86_64-linux-android

Open this directory in Android Studio or run:

    gradle :app:testDebugUnitTest :app:assembleDebug
    adb install app/build/outputs/apk/debug/app-debug.apk

## Use

1. Enable Freefall accessibility in system settings. Configure endpoint/token.
2. Add the exact installed app package IDs separated by comma, up to 20.
   The first app opens at session start; `open "package.id"` can move between
   the chosen apps. No unapproved application can be opened or acted in.
3. Enter a text task or enable hold-to-talk. Keep automatic actions enabled
   for Drive; uncheck it to preview (Dry-run). Confirm the session disclosure.
4. Normal actions execute without per-action prompts. Brain risk confirmations
   remain interactive and default to denial unless approved. Stop always
   disconnects and cancels the current task.
5. To use voice, grant microphone permission when requested. Hold Talk in
   the overlay, release to submit 24 kHz mono PCM to Brain STT. You can issue
   another spoken request when the current task ends. With Live mode selected,
   leave the initial text task blank and configure a supported Brain Live
   provider; audio streams while Talk is held, with spoken model output.
   Recording is tied to a visible microphone foreground-service notification.

## Features and limitations

- Authenticated WSS to a configurable remote Brain; loopback remains optional.
- Screen/AX updates over v1 media and JSON wire; Android app scope is included
  in session creation and planner/Live prompt. Fresh named elements and
  matching foreground package are checked before input.
- Coordinate taps, double taps, swipes and drags, AX press/focus/set text,
  Back, opening user-approved apps, wait, inspect and text feedback.
- Automatic execution of routine actions after explicit session opt-in;
  no per-action client approval. No password/secure screen bypass.
- 30-second push-to-talk audio, optional Live multimodal backend, and PCM
  voice playback. Live depends on the configured server provider/API quota.
- Full-display screenshots may include system overlays and notifications;
  this is not app-only/private capture. Screen/audio may reach model provider.
  Leaving authorized apps pauses capture and stops after a short grace
  period; secure windows, loss of permissions/connection and Stop fail closed.
- Default capture uses the accessibility screenshot API. Optional MediaProjection
  uses system screen-sharing consent for faster snapshots. Coordinate actions
  revalidate accessible targets, with a recent image-region comparison for
  custom controls that expose no AX element. Split-screen, overlays,
  orientation changes mid-command and production
  signing remain limitations. Google Play restricts autonomous Accessibility
  API use; do not misrepresent this as a verified accessibility tool.
- CI tests parser and endpoint validation, builds a debug APK. Actual device
  compatibility, audio, network deployment and end-to-end real model tasks
  require device and server tests.



## Direct API mode (Android v0.3)

No Python process or Brain server is needed in this mode. Select **Direct
OpenAI-compatible API**, enter the HTTPS Base URL (usually ending in `/v1`),
API key, and an image-capable chat model ID, and select allowed applications.
The key is held in memory for the session, not embedded in the APK or stored.
The planner posts image and accessibility context to `/chat/completions`,
parses one validated command, observes the result, and repeats (24-step cap).
The API must accept image_url data URLs and return JSON text in
choices[0].message.content. The model and local keyword checks can request
confirmation for consequential operations; this is not a complete security
classifier. Dry-run and Stop remain available. Native Gemini/Anthropic
protocols are not implemented in direct mode; use a compatible gateway
or the existing remote Brain.

For direct voice, enable hold-to-talk and specify the transcription model
(e.g. whisper-1 on a supporting endpoint). Audio is encoded as a 24 kHz mono
WAV and uploaded to `/audio/transcriptions` on the same API base. A lightweight
energy-based VAD ends the utterance after 1.2 seconds of quiet (or release)
and skips clips with no detected speech. Android
TTS reads the final answer using the installed speech engine (which may use
its own network service). Direct Live/Realtime and standalone direct MCP
are not yet implemented; the existing remote modes remain available.

Adaptive screen sensing uses accessibility window/content/scroll events,
400 ms capture attempts during motion, 900 ms while idle, image luminance
and AX change detection, and a 1.2 s heartbeat to avoid repeated network
frames. The platform may rate-limit captures; interval errors are retried.
Select **High-rate screen capture** to opt into Android MediaProjection. The
system asks for display sharing permission and a foreground notification
offers Stop. During active motion the capture scheduler attempts a
frame every 160 ms (up to 6.25 attempts/sec); idle uses 900 ms. This is
change-gated JPEG snapshots, not encoded video. A worker discards
unrequested frames and only copies requested ones; the accessibility
screenshot API validates each window transition and periodically checks
for protected surfaces. Projection stops on display resize, revocation
or a protected screen; no automatic permission bypass or background restart.
Actual device frame rate, supported devices and direct API end-to-end behavior
need device tests.

## Independent decision model (v0.4)

In direct API mode select **Decisions API** (native /decisions, e.g. gpt-6-luna)
or **Compatible JSON API** (/chat/completions, a fast visual model). Local
rules remain available without a second API. Enter the decision model's
HTTPS base URL, key and model ID; leaving URL/key blank reuses the planner
credentials only for the exact same base URL. A different endpoint requires
its own key. Keys are never persisted.

The Android Brain starts a completion predicate and the next planner
request concurrently on the same observation. Before acting on a
mutating command, it asks for a risk score while any completion check is
still pending. A changed observation while a round is pending can trigger
a stale-plan predicate; affirmative answers cancel that round and re-plan.
A strong completion decision after execution can end the task early.
An explicit planner completion is checked against the decision model;
malformed/unavailable risk scores require review, and model decisions
never override device scope, secure-window, stale-element, or local risk
checks. Spoken requests can use an addressed-to-agent predicate after
transcription. No per-frame model call: a stale-plan check is capped to one
per planning round.

The direct Brain orchestration remains Kotlin. Starting in v0.5, media encoding
and the shared command grammar are backed by the upstream Rust client core
through JNI; Android applies its narrower command policy in addition. This is
not a complete Rust Brain port or Kotlin Multiplatform port. The transport-neutral DecisionQuestion/DecisionPolicy
contract is deliberately separate from Android services. The Python
Brain, protocol, and desktop clients remain unchanged. Direct Realtime
audio/video and Android-native MCP are not part of this update.

## Rust direct Brain development branch

The direct-mode Brain's request/response codecs, task reducer, decision/risk
policy, fact normalization, WAV encoding and result history now live in
`clients/brain/runtime`. The app uses that crate via the existing JNI library.
Kotlin supplies HTTPS transport, accessibility capture, input, microphone and
TTS. No Python service is needed for direct API mode. Remote Python mode stays
available as an optional compatibility mode. This migration is uncompiled in
the current workspace and does not yet replace upstream Live, all providers or
MCP transport. See `clients/brain/runtime/README.md` for current boundaries.

## Direct streamed models, Realtime audio and MCP

On the rust-brain branch the Start screen exposes optional planner SSE,
OpenAI-style Realtime model (push-to-talk + spoken Planner result), and an
authenticated MCP Streamable HTTP server with an exact tool allowlist.
Android uses Rust codecs for Realtime and MCP and its native network stack
to transport events. MCP tool calls feed the result into task history, with
approval for external tool calls; dry-run does not call tools. Keys are not
stored. All new code remains pending native build and device validation.
See the runtime README for standalone Rust server and remaining parity gaps.
