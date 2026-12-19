# Rust Brain runtime (no Python runtime)

The upstream Rust workspace now contains a shared task reducer, model wire
adapters, frame facts, direct voice events, and MCP request/response codecs.
The upstream `freefall-client-core`, `freefall-gate` and `freefall-pycompat`
are reused. Pycompat here is Rust code, not a Python process.

## Entry points

- Android direct API: `freefall-brain-runtime` via the existing JNI library;
  Android supplies HTTPS/WebSocket, capture, audio and input.
- `freefall-brain-runtime`: local JSON-lines host bridge.
- `freefall-brain-server`: v1 WebSocket text/task host for desktop clients and
  Android remote mode. Uses the system curl executable as HTTPS transport;
  no Python. Loopback with optional TLS reverse proxy and session token.

### Android direct mode

Set the planner HTTPS base URL/model/key, optionally a Decisions or compatible
JSON decision model. Planner SSE streams are validated in Rust; an incomplete
stream cannot dispatch a command. Configure a realtime model to stream
push-to-talk PCM over an OpenAI-style Realtime socket and speak Planner results.
The STT model must be supported by that Realtime provider. With no realtime
model, REST STT and Android TTS remain available.

For MCP, enter a Streamable HTTP endpoint, separate key if necessary and exact
allowed tool names. Android initializes the session, lists tools, filters the
catalog through Rust, calls approved tools, and feeds bounded results back to
the Rust task history. The model cannot select arbitrary servers, credentials,
or unapproved tool names. External tool calls ask for approval; normal UI
navigation remains automatic. Dry-run never sends tools/call. Server-initiated
MCP requests, subscriptions, OAuth and stdio transport are not supported.

### Standalone server

On a machine with stable Rust and curl:
```sh
export FREEFALL_PLANNER_BASE=https://api.example.com/v1
export FREEFALL_PLANNER_MODEL=your-vision-model
# Set FREEFALL_PLANNER_KEY in your secret manager or shell environment.
cargo run --locked --manifest-path clients/Cargo.toml -p freefall-brain-runtime --bin freefall-brain-server
```

Connect an existing v1 client to ws://127.0.0.1:8765/v1/session.
Optional DECIDER_BASE, DECIDER_MODEL, DECIDER_KEY use the FREEFALL_ prefix.
FREEFALL_DECIDER_PROTOCOL selects decisions (default) or structured.
Use a trusted TLS reverse proxy with FREEFALL_SESSION_TOKEN (32+ characters)
for a remote deployment. No plain-text remote bind. Drive additionally needs
FREEFALL_ALLOW_DRIVE=1, an owner/session token, and client consent. The
upstream owner handshake and probe endpoint are implemented. The server uses
the existing frame/AX/command/result wire, one action at a time; it refuses
stale frames, scope loss, and held-input commands.

## Remaining upstream parity gaps

This is not yet a full substitute for every upstream Python Brain feature:
the server host is text/task oriented, does not implement its own Live/STT
provider transport, MCP server, persistent memory, routines, drawing, task
history activation, or every upstream model provider. Desktop clients can
connect to the new host but their launchers have not been ported to start it
automatically. Android Realtime is push-to-talk plus Planner-result audio, not
upstream's always-on multimodal agent. Native Gemini/Qwen/Anthropic/Codex
providers are not ported. Python remains optional for those original features.

## Local validation

```sh
cargo test --locked --manifest-path clients/Cargo.toml -p freefall-brain-runtime -p freefall-android-core
cargo build --locked --manifest-path clients/Cargo.toml -p freefall-brain-runtime --bins
cd clients/android
rustup target add aarch64-linux-android x86_64-linux-android
gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

The migration workspace has no Rust compiler/Cargo or Android SDK/Gradle
toolchain. The changes were source-reviewed and manifests checked; the tests,
native binaries, actual provider requests, and devices have not been run.
No CI was invoked.
