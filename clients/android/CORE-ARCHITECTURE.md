# Shared client core and Brain portability

Android v0.5 reuses the upstream Rust workspace, not a separate Rust Brain.

```text
 Android platform (Kotlin)
   UI, accessibility, capture, audio, scoped execution
             |
   remote Python Brain (WS) OR direct planner/decider APIs
             |
   Wire and Lines -> JNI -> freefall-android-core
                             |
                      freefall-client-core
                      media / lines
```

- The Rust adapter is a small C ABI wrapper, linked into an Android JNI
  library for arm64-v8a and x86_64.
- Media headers use upstream Rust encoding. Command lines use the upstream
  parser as a required first check, followed by Android's stricter parser
  and existing scope, freshness, and device checks.
- Shared client core is not the Brain. The upstream Python Brain remains
  available remotely. The Kotlin direct API orchestration remains functional.
- Next: migrate portable session/state and decision logic with parity tests
  while retaining native platform backends. Upstream Rust Brain crates
  (lines, gate, pycompat) are partial building blocks, not a full provider
  and orchestration replacement.
- CI builds host and Android native libraries, tests the Rust adapter and
  Kotlin JNI integration, and builds an APK. Physical device validation is
  still required.

## Rust direct Brain runtime

The runtime development branch adds `clients/brain/runtime` to the upstream
workspace. Direct API mode uses a Rust task reducer for the task lifecycle,
completion and risk checks, replanning, result history and one-action-at-a-time
dispatch. Native Rust codecs produce provider requests and decode replies,
normalize frame-local facts and encode PCM WAV. Kotlin supplies HTTPS and
operating-system effects, including scope and freshness validation.

The earlier diagram describes the v0.5 baseline. In direct mode the actual
Brain now sits behind JNI, while model network I/O uses Android's TLS stack.
Remote Python mode is optional. Full upstream Brain parity, Live and MCP
transport have not yet been reached; see runtime README.

The next rust-brain changes connect the MCP client lifecycle, SSE planner
stream and Realtime push-to-talk to direct mode. The shared runtime also
has a v1 WebSocket server entry point for other platform clients, with
existing upstream protocol types, owner proof and safety checks. It is not
the complete upstream always-on Live or persistent task service yet.
