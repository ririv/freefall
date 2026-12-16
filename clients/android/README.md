# Freefall Android (experimental)

Native Android 11+ client for the Freefall Python Brain. It uses the
AccessibilityService screenshot API, not MediaProjection, plus accessibility
nodes and touch gestures. No root, device admin or hidden permissions.

## Build

Open this directory in Android Studio (JDK 17, Android SDK 35); or use Gradle
8.9 and run:

    gradle :app:testDebugUnitTest :app:assembleDebug

Install the debug APK on a test device with USB debugging enabled:

    adb install app/build/outputs/apk/debug/app-debug.apk
    adb reverse tcp:8765 tcp:8765

In the root of this fork, install and start the Python brain on loopback
with a configured model provider and key. For a non-acting smoke test:

    freefall serve --provider fake:demo --decider local

For drive mode, use a real provider and set `drive_allowed = true` in your
local Freefall config (the default is false). Do not expose Brain on a public
interface. The APK only connects to 127.0.0.1:8765 through ADB reverse. No keys
are stored in the APK.

1. Open Freefall and enable its accessibility service in the system UI.
2. Enter the exact target package and a typed request. Leave drive unchecked
   for the first dry run. Read and accept the screen-sharing disclosure.
3. Open that target app yourself within 60 seconds. A visible overlay offers
   stop and displays progress. In drive mode every actual action requires a
   separate approval. The brain may also request risk confirmation.
4. Stop to disconnect. Leaving the target app, a password field, capture
   failure, connection failure, or 10 minutes elapsed also stops the session.

## v0.1 scope

- JPEG frames using v1 binary header; frame metadata, AX table and command ACKs.
- Read visible non-password elements of one bound foreground package.
- Strict DSL subset: coordinate tap, double tap, drag and swipe, AX press/focus
  and set text, wait, inspect/move as non-acting feedback, say/done.
- Coordinate gestures require an identifiable, still-matching accessible
  target; unsupported commands and stale elements fail closed.
- Dry-run default; drive requires explicit user opt-in and per-action approval.
- Full-display screenshots may include notifications/system UI; this is NOT
  Private/app-only capture. The selected target must be foreground. Avoid
  sensitive screens. Secure screenshot failures are not bypassed.
- No autonomous app switching, remote network listener, Live, voice input,
  background operation, drawing, multi-window support, or production signing
  yet. Orientation changes mid-command and custom inaccessible UI are not
  supported reliably. This preview has not been device-validated.
- Intended for local development/testing. Google Play restricts autonomous
  Accessibility API use; do not misrepresent this app as an accessibility tool
  for people with disabilities or distribute without reviewing policy.

## Verification

Unit tests cover binary header and strict command parsing. The Android workflow
builds a debug APK and runs those tests. Device acceptance: try dry-run, deny
an action, approve a tap on a test app, verify password screens stop capture,
switch apps to stop, and verify Stop prevents further actions.
