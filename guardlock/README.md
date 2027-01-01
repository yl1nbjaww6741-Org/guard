# GuardLock

A small companion to the Android ContentGuard app. It doesn't scan anything;
it only keeps ContentGuard (and itself) from being switched off in Settings.

ContentGuard covers a sensitive page after the page opens and reports its
title, so fast taps can land first. GuardLock puts an invisible, tap-blocking
layer over every Settings page as it opens, reads the page, then either lifts
the layer or shows a locked screen (Accessibility, Device admin, and either
app's App info, battery or uninstall screens).

- **Unlocking**: no password. Start an unlock, wait 7 days, then it stays open
  for 24 hours. The wait counts phone running time, so changing the clock
  doesn't shorten it; time switched off doesn't count.
- **Uninstall**: blocked by Device Admin. Asking to deactivate it locks the
  screen from Android's own callback, which doesn't depend on the overlay.
- **Auto-restore (optional)**: with the grant below, either app's
  accessibility service is put back if it gets switched off.
  `adb shell pm grant com.contentguard.lock android.permission.WRITE_SECURE_SETTINGS`

Known limits: English screen text only; safe mode and adb aren't covered;
not yet tested on a real ColorOS device.

`:app:assembleTrial` builds a try-out version: same blocking, 2-minute wait, and
an "End trial" button that always works.

Build and test from the repo root: `./gradlew -p guardlock :app:testDebugUnitTest :app:assembleRelease`
(release output is unsigned on purpose).
