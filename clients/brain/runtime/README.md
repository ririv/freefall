# Freefall Brain runtime (Rust)

This crate is the portable direct-mode Brain, fact normalization and model
wire adapter. It builds against the original `freefall-client-core` and
`freefall-gate` crates. The upstream `freefall-pycompat` dependency is Rust
code implementing Python-compatible text semantics; it does not embed or
launch Python.

The adapter can call `invoke(&Value)` in-process, or use the local executable
`freefall-brain-runtime` (one JSON request/response per line). It must provide
real network transport with TLS and credentials, capture, input, and optional
speech playback. Model keys never enter this crate. For Android these are
provided by the existing Kotlin / OkHttp platform backend via JNI.

## Implemented

- OpenAI-compatible multimodal planner and decision JSON adapters, including
  native Decisions API, typed response validation and invalid-risk fail-closed.
- Shared frame-pixel command grammar and upstream hard-deny / confirm text rules.
- Task reducer: speculative completion checks, risk check, stale-screen replan,
  one outstanding action, newer observation requirement, action result history,
  task limit, duplicate/stale response rejection.
- Bounded frame-local accessibility facts and decision context.
- PCM16 WAV serialization and transcription response parsing.
- MCP JSON-RPC initialize, list, call and reply codecs with explicit tool allowlist.
  The MCP transport, lifecycle integration and actual planner tool execution
  are **not implemented** yet.

## Not full upstream Brain parity

The direct Brain no longer needs Python. This crate is **not yet** a replacement
for the original upstream Python server, Live provider stack, streaming voice
and drawing, persistence, complete fact collection / memory, or MCP server.
Existing macOS/Windows/Linux clients are not automatically switched to this
runtime. The stdio executable provides a host bridge, not a WebSocket server.
The Python implementation is preserved for compatibility and parity work.

## Local validation

From the repository root on a machine with stable Rust, Android SDK/NDK and JDK:
```sh
cargo test --locked --manifest-path clients/Cargo.toml -p freefall-brain-runtime -p freefall-android-core
cargo run --locked --manifest-path clients/Cargo.toml -p freefall-brain-runtime
cd clients/android
rustup target add aarch64-linux-android x86_64-linux-android
gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

Source review and TOML validation only were possible in the migration workspace;
Rust/Android compile and end-to-end testing remain pending. No CI was invoked.
