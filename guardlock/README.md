# GuardLock

A small companion to the Android ContentGuard app. It doesn't scan anything;
it only keeps ContentGuard (and itself) from being switched off in Settings.

ContentGuard covers a sensitive page after the page opens and reports its
title, so fast taps can land first. GuardLock covers every Settings page as
it opens, reads it, and uncovers it only if it's harmless. Sensitive pages
(Accessibility, Device admin, either app's App info, battery or uninstall
screens) are sent to the home screen.

- **Unlocking**: password, then 24 hours of phone running time, then a
  10-minute window. Changing the clock doesn't shorten it.
- **Uninstall**: blocked by Device Admin. Asking to deactivate it locks the
  screen from Android's own callback, which doesn't depend on the cover.
- **Auto-restore (optional)**: with the grant below, either app's
  accessibility service is put back if it gets switched off.
  `adb shell pm grant com.contentguard.lock android.permission.WRITE_SECURE_SETTINGS`

Known limits: English screen text only; safe mode and adb aren't covered;
not yet tested on a real ColorOS device. A forgotten password means adb is
the only way out.

Build and test from the repo root: `./gradlew -p guardlock :app:testDebugUnitTest :app:assembleRelease`
(release output is unsigned on purpose).
