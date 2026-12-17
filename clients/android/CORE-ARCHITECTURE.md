# Brain portability

Current topology:
- Python Brain and existing desktop apps remain compatible with the v1 wire.
- Android is a native Kotlin app with an in-process direct planner, optional
  decision provider, audio transcription and system-specific device adapters.
- DecisionQuestion/DecisionPolicy defines the portable typed decision contract.
- DirectBrain and DecisionWire implement transport/provider boundaries. The
  AccessibilityService owns all Android UI and device actions.

Recommended migration (not implemented as a Rust library in v0.4):
1. Preserve language-neutral task, observation, action, result and decision
   contracts, and fixtures for API compatibility.
2. Extract orchestration and validation into a shared core with injected
   transports and device interfaces; make cancellation/session ownership
   explicit. Keep UI, capture, microphone, and device input native.
3. Choose Kotlin Multiplatform if Android/JVM is the principal target and
   native targets need only limited adaptation. For Swift, Windows, Linux,
   Android and Python consumers together, a Rust library with a small
   C-compatible or generated binding API is a reasonable longer-term choice.
   It adds native builds, FFI ownership, threading and distribution costs.
4. Port and verify one bounded state machine at a time against Python and
   Kotlin fixtures. Do not rewrite all providers and desktop clients at once.

Rust does not inherently improve remote model inference latency; the biggest
levers here are streaming, concurrent decisions, connection reuse, small
context payloads, and fresh observations.
