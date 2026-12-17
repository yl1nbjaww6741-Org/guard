# Building ContentGuard from the command line

This project is Gradle-only - no Android Studio required. It was written and
committed from a sandboxed environment that has **no route to Google's
Maven/SDK servers** (`dl.google.com`, and `maven.google.com` which redirects
to it, are both blocked at the network-policy level there), so none of this
has actually been build-verified yet. Everything below is what you need to
do that on your own machine.

## 1. Install the Android SDK command-line tools

You need a JDK (17+; the project targets Java 17 bytecode) and the Android
command-line tools. If you don't already have an SDK installed:

```bash
# Pick an install location
export ANDROID_HOME="$HOME/Android/sdk"
mkdir -p "$ANDROID_HOME/cmdline-tools"

# Download "Command line tools only" for your OS from
# https://developer.android.com/studio#command-tools
# (this is the one URL you do need Android Studio's download page for -
# there's no versioned direct-download URL Google guarantees to keep stable)
unzip commandlinetools-*.zip -d "$ANDROID_HOME/cmdline-tools"
mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"

export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
```

Add the `export ANDROID_HOME=...` and `export PATH=...` lines to your shell
profile so they persist.

### Install the required packages

```bash
sdkmanager --licenses   # accept all

sdkmanager \
  "platform-tools" \
  "platforms;android-35" \
  "build-tools;35.0.0"
```

That's the full set - `compileSdk 35` / `targetSdk 35` needs `platforms;android-35`
and a matching `build-tools`. `minSdk 30` doesn't need its own platform
package; only compileSdk's platform is required to build.

## 2. Build

```bash
cd guard
./gradlew assembleDebug
```

The Gradle wrapper (`gradlew`, `gradle/wrapper/*`) is already committed and
points at Gradle 8.9, which is what AGP 8.6.1 (used in the root
`build.gradle.kts`) expects. First run will download Gradle 8.9 itself plus
AGP/Kotlin/Compose/ONNX Runtime dependencies from Google's and Maven Central's
repositories - this needs a normal, unrestricted internet connection.

Output APK: `app/build/outputs/apk/debug/app-debug.apk` (package id
`com.contentguard.app.dev`). This is a **development build**: a separate
app, signed with your machine's own auto-generated debug key, that installs
alongside the real one and can never replace it. The real app
(`com.contentguard.app`) only comes from the gated release - see "Release
signing" below.

`assets/320n.onnx` (gate 7's live model) is committed via Git LFS, so a
checkout that fetched LFS builds a fully working APK. A checkout *without*
LFS - `GIT_LFS_SKIP_SMUDGE=1`, or the `build` CI job, which skips LFS
deliberately - leaves a 133-byte pointer file in its place; `assembleDebug`
still succeeds, but the resulting APK runs with `StubNsfwClassifier` active
(gate 7 always scores 0, nothing ever gets blocked, the rest of the cascade
runs normally). `NO_CLASSIFIER` in the Activity tab's Debug log is how that
state announces itself, and the `publish` CI job hard-fails rather than
release such an APK - see "Verify LFS assets are real files, not pointers"
in `.github/workflows/build.yml`.

### Getting a build without building it yourself

Every push to the default branch that touches the app triggers
`.github/workflows/build.yml`. Its `publish` job (approval-gated, in the
`android-release` environment) builds the signed release APK and publishes
it as `ContentGuard.apk` on a single rolling GitHub Release tagged `latest`
(repo's Releases page) - not an Actions artifact. Actions
artifacts are billed against a separate, small per-account storage quota
that filled up fast under this project's push cadence
("Failed to CreateArtifact: Artifact storage quota has been hit", which
only clears on GitHub's own 6-12 hour recalculation cycle, not by deleting
old runs or waiting a few minutes); release assets use the repo's normal
storage instead, so this doesn't recur. The release's single APK asset is
overwritten (`gh release upload ... --clobber`) on every run rather than
creating a new release per push, so there's one stable URL to bookmark
instead of a growing list.

### Release signing (why only the gated release can update the app)

Android installs an update only if it is signed with the same key as the
installed app. So whoever can sign with that key can change the app on the
phone - including removing its protections. That key therefore lives
**only** in the GitHub `android-release` environment's secrets, which only
the approval-gated `publish` job can read, and only on the default branch.
Any other build (a laptop, a Claude session, adb) comes out unsigned or
signed with a different key, and the phone refuses it
(`INSTALL_FAILED_UPDATE_INCOMPATIBLE` / "App not installed").

Until 2026-12 a fixed debug key was committed at `app/debug.keystore` and
signed the installed app (`com.contentguard.app.debug`), so any checkout
could build an in-place update; that is how a one-off password reset was
shipped. That key is still in git history, which is why the release key is
a new one and the app moved to `com.contentguard.app` (one reinstall).

**Environment setup** (Settings > Environments > New environment
`android-release`):
- Required reviewers: you (or someone you trust).
- Deployment branches and tags: "Selected branches and tags", add only
  `claude/contentguard-macos-phase-0-47king`.
- Optional: a wait timer (e.g. 1440 minutes) so even an approved release
  takes 24h, matching the dashboard's ratchet.
- Secrets: `CG_RELEASE_KEYSTORE_BASE64`, `CG_RELEASE_KEYSTORE_PASSWORD`,
  `CG_RELEASE_KEY_ALIAS` (`contentguard`), `CG_RELEASE_KEY_PASSWORD` (same
  as the keystore password - PKCS12 uses one password).

**Generating the key** (once, on the Mac - `/usr/bin/openssl` is Apple's,
so Santa allows it):

```bash
cd ~ && umask 077
openssl req -x509 -newkey rsa:4096 -sha256 -days 10950 -nodes \
  -subj "/CN=ContentGuard Android" -keyout cg-key.pem -out cg-cert.pem
openssl pkcs12 -export -inkey cg-key.pem -in cg-cert.pem -name contentguard \
  -certpbe PBE-SHA1-3DES -keypbe PBE-SHA1-3DES -macalg sha1 \
  -out cg-android-release.p12      # prompts for the password
rm -P cg-key.pem cg-cert.pem
base64 -i cg-android-release.p12 | pbcopy   # paste as CG_RELEASE_KEYSTORE_BASE64
```

Keep one offline backup of `cg-android-release.p12` + its password (USB
stick in a drawer, or with the person who approves releases), then
`rm -P` the copy in `~`. Losing it means the app can never be updated
again without an uninstall (which wipes its settings). Never commit it.

### Downgrade protection

The fixed signing key above is what makes in-place updates possible at
all - but it also means a saved older APK (e.g. one built before some
protection was tightened) installs over the current one just as easily as
a newer one does, unless something stops it. Android's own installer
already refuses this (`INSTALL_FAILED_VERSION_DOWNGRADE`) whenever the new
APK's `versionCode` is lower than the installed one - but `versionCode`
was a static `1` on every build, so every APK this project ever produced
compared *equal*, not lower, and the check never actually fired. `app/build.gradle.kts`
now derives `versionCode` from build time (minutes since a fixed epoch)
instead, so each build is guaranteed strictly newer than the last and the
stock downgrade check finally has something to act on. This only blocks
the normal tap-to-install/`adb install -r` path - `adb install -d`
(explicit allow-downgrade) can still force it, but that needs USB
debugging enabled plus a connected computer, a materially higher-effort
bypass than resurfacing a saved APK file.

## 3. Install + enable, via adb

```bash
adb install -r ContentGuard.apk   # from the `latest` release
```

### Enable the accessibility service without tapping through the UI

```bash
adb shell settings put secure enabled_accessibility_services \
  com.contentguard.app/com.contentguard.app.service.ContentGuardService

adb shell settings put secure accessibility_enabled 1
```

Caveats:
- If you already have other accessibility services enabled, the `put`
  above will **overwrite** that list, not append to it. Read the current
  value first (`adb shell settings get secure enabled_accessibility_services`)
  and construct a `:`-separated string with both entries if so.
- ColorOS has been known to reset this setting back or prompt again when it
  detects a service was enabled "outside the Settings app" - if the `adb`
  approach doesn't stick, open Settings > Accessibility > ContentGuard
  manually once; after that first manual grant it should persist across
  `adb`-driven toggles.
- For a development build, use
  `com.contentguard.app.dev/com.contentguard.app.service.ContentGuardService`.

### Accessibility watchdog (survives ColorOS "Hide apps")

Confirmed via direct testing: using ColorOS's own "Hide apps" feature on
ContentGuard silently strips it out of `enabled_accessibility_services`
(same mechanism, in reverse, as the enable command above) - turning off
the whole cascade with no warning. `AccessibilityWatchdogService` (see
`docs/COLOROS.md` section 4 and the class's own doc comment) watches for
exactly this and restores it automatically, the same way MacroDroid was
confirmed to survive the identical action on the same device. This needs
one more one-time grant, same pattern as enabling accessibility itself:

```bash
adb shell pm grant com.contentguard.app android.permission.WRITE_SECURE_SETTINGS
```

(`com.contentguard.app.dev` for a development build). Without this grant,
the watchdog fails closed - it logs a warning and does nothing, rather
than crashing - so the rest of the app works normally either way; this
permission only affects whether "Hide apps" specifically gets undone
automatically.

Deliberately no way to turn this back off from within the app once
granted - same reasoning as the password-gated Settings/Accessibility
screens elsewhere in this project. If you ever need to genuinely disable
ContentGuard's accessibility (not just hide the app), stop
`AccessibilityWatchdogService` itself first
(`adb shell am stopservice com.contentguard.app/com.contentguard.app.service.AccessibilityWatchdogService`),
or it will just restore the setting again on its next check.

#### Persisting other apps' accessibility services too

The same watchdog can also restore a *different* app's accessibility
service - e.g. a separate screen-time app - if it ever gets stripped out
the same way. Security tab's "Also persist" card lists every accessibility
service currently enabled in system settings (other than ContentGuard's
own) and lets you opt individual ones in; turning one on is free, turning
one back off goes through the same password gate as the whitelist/monitor
toggles. It only ever protects a service already enabled in system
Accessibility settings at the time you opt it in - there's nothing to
persist otherwise, so enable the other app's accessibility service there
first.

### Force-stop / uninstall protection (Device Admin)

The Settings screen has an "Enable Protection" button under "Force-stop /
uninstall protection is OFF" that walks you through Android's own Device
Admin activation dialog - no adb step needed. This is regular Device Admin
(`DeviceAdminReceiver`), not Device Owner: no factory reset or MDM
enrollment required, and it's fully revocable at any time from Settings >
Security > Device admin apps.

Simply being an active administrator is what makes Android grey out
"Force stop" and "Uninstall" for this app system-wide (in Settings > Apps
and in the battery/app-info screens) - that protection comes from admin
status itself, not from any specific policy requested in
`device_admin_receiver.xml` (which deliberately requests none). Turning
it off requires deactivating device admin first, same as any other app
using this mechanism (this is also how most third-party parental-control
/ app-blocker apps achieve the same behavior).

### N-strikes lockout

The Settings screen has an "N-strikes lockout" card: an adjustable number
of `GATE8_BLOCK` hits (default 3, slider up to 20 - raise it for a longer
test session without tripping a real lockout) for the *same app* within a
rolling 15-minute window locks just that app (not the whole device) for
an adjustable duration (default 1 minute, slider up to 30). While locked
out, the cascade skips straight past gate 1 for that package - no
screenshot or inference runs - and switching back into the app re-shows
the fake-crash block immediately rather than waiting for a fresh
detection. Strikes and lockout state are tracked per-package in
`PrefsRepository` (`recordExplicitStrike`/`isLockedOut`); the strike count
itself is `strikesToLockout`.

On the specific strike that trips the lockout, `ContentGuardService` does
more than just show the block overlay: it navigates home immediately
(`GLOBAL_ACTION_HOME`, not waiting for the user to dismiss the fake-crash
dialog first) and then calls `ActivityManager.killBackgroundProcesses()`
on the offending package, so switching back to it via Recents finds a cold
start instead of resuming exactly where it was left. This only needs the
normal, install-time-granted `KILL_BACKGROUND_PROCESSES` permission - no
adb/root/Shizuku required - but it's documented by Android as a hint the
OS can decline, not a guaranteed kill the way Settings' own "Force Stop"
button is (that uses a signature-protected API third-party apps can't
call even with Shizuku's shell-level access). Every other (non-lockout)
block still just shows the overlay on dismissal, same as before.

### App password + Accessibility/Device Admin screen guard

The Settings screen has an "App password" card. Once set, it gates:

1. **Weakening changes within ContentGuard's own Settings screen** - see
   "Asymmetric protection" below; this replaced an earlier design where the
   whole screen was gated behind one upfront unlock.
2. **The system "Accessibility" and "Device admin apps" screens** -
   `ContentGuardService` checks the *window title* (from the
   `TYPE_WINDOW_STATE_CHANGED` event's own `text`, not a scan of all
   on-screen content) whenever `com.android.settings` is foreground, and
   if it matches, shows a full-screen password prompt
   (`PasswordGuardOverlayController`) before the real screen becomes
   usable - wrong password or cancel performs `GLOBAL_ACTION_HOME`.
   Deliberately keyed on the window title rather than a full text scan:
   an earlier version scanned all visible text and matched "Device admin
   apps" wherever it appeared, including as a search-suggestion chip on
   Settings' own search screen, which isn't the real screen at all and
   shouldn't trigger anything. Without this guard, opening either real
   screen and disabling the service/admin from system Settings would
   undo ContentGuard's protections with zero friction. The unlock
   persists until you leave the Settings app entirely, not per-screen.

No password set means both are open exactly as before - this is opt-in.
Stored as a salted SHA-256 hash in `PrefsRepository`, never the raw text.

**Third guarded screen, found via real-device testing**: ColorOS's own
per-app battery-management page (Settings > Battery > ContentGuard,
reached via a different path than the standard "App info" screen) has its
own "Force stop" button - and Device Admin's force-stop protection only
greys out the button on the standard AOSP App info page, not on this
separate OEM screen, so it was a live, unguarded way to kill the app.

First attempt added `"contentguard"` to `GUARDED_SETTINGS_TITLE_MARKERS`,
assuming the screen was hosted in `com.android.settings` like "Device
admin apps"/"Accessibility" are, with its own display label as the window
title. **Confirmed not working on real-device retesting.** Rather than
guess a third time (the Chrome incognito saga earlier in this project is
exactly the cautionary tale for that), added a temporary
`GATE_SETTINGS_GUARD_DEBUG title="..."` log line firing on every real
`TYPE_WINDOW_STATE_CHANGED` event regardless of package, and had the user
navigate to the screen with it running.

**Root cause, confirmed from that log**: both assumptions were wrong at
once. The screen is hosted in `com.oplus.battery` - a completely separate
package from `com.android.settings`, so the guard's package check could
never have matched regardless of title wording. And its window title is
just the generic `"Battery"`, shared by every app's battery page, not a
distinctive per-app string the way "Device admin apps"/"Accessibility"/
"ContentGuard" (the App info screen's title) are.

Fixed with two changes, since a title check can't distinguish "whose"
battery page this is: (1) `OPLUS_BATTERY_PACKAGE` added as a second
guarded package alongside `SETTINGS_PACKAGE` throughout
`onAccessibilityEvent` (the unlock-reset condition, and the guard-trigger
condition), and (2) for that package specifically, falls back to scanning
the screen's actual visible content (`NodeInspector.scan().visibleText`)
for the app's own name, the same way gate 4's content check works when a
title alone isn't enough to tell screens apart. The diagnostic log line
has been removed now that the real cause is fixed.

### Asymmetric protection: harden freely, weaken needs the password

The original design gated the *entire* Settings screen behind one upfront
password unlock (`PasswordUnlockScreen`) - reopening Settings at all meant
entering the password first, regardless of what you actually wanted to do
in there. Replaced on explicit request: there's no self-commitment reason
to add friction to making the app *stricter* - only loosening a setting is
the direction that matters to gate.

`SettingsScreen` now has no upfront gate at all - the screen (including the
debug log and usage stats) is always viewable. Each individual mutating
action is wrapped in `applyOrChallenge(weakening, onCancelled, apply)`:
if the change is classified as weakening *and* a password is set, it queues
the change and shows an inline `WeakenConfirmDialog` (a dialog over the
current screen, not a full-screen block) instead of applying it
immediately; hardening and neutral changes apply with no prompt at all.
Cancelling reverts any local slider state that had already moved ahead of
the persisted value (`onCancelled`), so the UI doesn't show an unsaved
value as if it had taken effect. No password set means everything is
open exactly as before - opt-in.

Per-setting classification:

| Setting | Hardening (free) | Weakening (needs password) |
|---|---|---|
| Scope mode | Monitor all except whitelist | Monitor only listed |
| Per-app monitoring toggle | Turning monitoring ON | Turning monitoring OFF |
| NSFW threshold | Lowering it | Raising it |
| Capture cadence | Lowering it (faster) | Raising it (slower) |
| Explicit keywords | Adding a keyword | Removing one / reset to default |
| Lockout duration | Raising it | Lowering it |
| Strikes to lockout | Lowering it | Raising it |
| Auto-dismiss on block | Either direction - not a strictness lever, doesn't change what gets blocked |
| App password | Setting one where none exists (bootstrap) | Changing an *existing* one |

That last row needed special handling: reusing the harden/weaken
classification for password changes would mean anyone could set their own
known password with zero friction once one already existed, then use it to
freely approve every other weakening action from then on - the one
self-defeating case this whole feature has to avoid. So changing an
already-set password always requires the current one first, independent
of the general classification scheme; only the bootstrap case (no
password yet) is unconditionally free.

The system-Settings guards above (Accessibility/Device admin/this app's
own OEM screens) are unaffected by this change - visiting those has no
"hardening" variant, so they stay gated exactly as before regardless of
whether a password is set.

### Gate 3 (image detection) also catches Compose-rendered content

`NodeInspector` originally only flagged a node as "image-like" by className
substring match (`ImageView`, `WebView`, `SurfaceView`, `TextureView`,
`VideoView`). Real-world testing found this missed actual explicit content
on Reddit's app, which is largely built with Jetpack Compose - Compose
doesn't expose those classic View class names in its accessibility tree at
all, so the whole cascade was exiting at `GATE3_NO_IMAGE_NODES` before ever
taking a screenshot. Gate 3 now also flags any large, childless, textless
node as image-like regardless of class name, which catches Compose-rendered
images/media generically. This trades a few extra screenshots on plain
screens (gates 6/7 still filter those out as safe) for not silently missing
real content - the right side to err on for what this app is for.

### Static content now gets caught, not just events

The cascade only ran when an `AccessibilityEvent` fired (scroll, content
change, app switch) - a user static on an already-rendered image generated
no further events at all, so real content could sit on screen indefinitely
without ever being re-scanned. `ContentGuardService.recheckStaticContent()`
now periodically (every 2s) re-queues a frame for whatever app is currently
foreground, independent of events. The frame channel is CONFLATED and
`ScreenCapturer` has its own throttle, so redundant ticks are cheap - they
just exit at `GATE5_CAPTURE_THROTTLED_OR_FAILED` when a real event already
triggered a capture recently.

### Gates 6/7 now analyze the image region, at native resolution

Real-world testing found explicit Reddit feed thumbnails weren't blocking
until the user opened the photo full-screen (or zoomed in). Two compounding
causes, found in two passes:

1. Gate 6's skin-tone check (and gate 7's classifier) ran on the *whole*
   screenshot - a feed thumbnail is a small fraction of a screen that's
   mostly text/white background/other posts, so its skin-tone ratio got
   diluted well under gate 6's 10% threshold.
2. Even after cropping to the detected image region, thumbnails still
   weren't reliably blocking - because that first crop happened *after*
   `ScreenCapturer` had already downscaled the whole frame to 640px. A
   small region cropped out of an already-downscaled frame is
   low-resolution twice over, which is exactly why zooming in (capturing
   the same content at genuinely higher native resolution) worked while
   standing still on the feed didn't.

Fixed by cropping at capture time instead: `ScreenCapturer.captureDownscaled()`
now takes an optional `cropRegion` (real screen pixel coordinates, same
space as `AccessibilityNodeInfo` bounds) applied to the *native-resolution*
screenshot before any downscaling, so a small region stays near its real
resolution instead of being squeezed through a low-res intermediate step.
`processFrame` passes the union of `NodeInspector`'s detected image bounds
as that crop region. Falls back to the full frame if there's nothing to
crop to. Known remaining limitation: a feed with several separate
thumbnails visible at once still unions across all of them rather than
checking each individually - flag it if misses persist in dense
list/compact feed views specifically.

### Gate 3 decoupled: permissive capture trigger vs strict crop region

A third real miss, found scrolling Reddit's feed: `GATE3_NO_IMAGE_NODES`
fired on essentially every frame, even though feed cards clearly have
thumbnails. Cause: Reddit's Compose UI likely uses accessibility semantics
merging (`mergeDescendants`), which collapses an image thumbnail and its
post title/metadata into a single node - that merged node has real visual
content but also carries its own text, failing the existing "childless and
no text" heuristic (added for the earlier Compose-detection fix) outright.
`NodeInspector` now tracks two separate signals instead of one:
`hasImages` (whether to bother capturing at all) is permissive - any node
at least 150x150px counts, regardless of children or text, since a node
that large is almost certainly real content. `imageBounds` (fed into
`ScreenCapturer`'s crop region) stays on the stricter heuristic, since
loosening that one would make the crop degenerate back to nearly the
whole screen. When a merged node trips `hasImages` but isn't specific
enough to produce real `imageBounds`, capture falls back to the whole
frame rather than skipping entirely - a real capture without an optimal
crop beats no capture at all.

### Keyboard opening/closing was hijacking the "foreground app" tracker

Real-world testing found a user could sit on a static explicit image
indefinitely with no block, then have it block instantly on the slightest
interaction. Cause: the on-screen keyboard (IME) fires its own
`TYPE_WINDOW_STATE_CHANGED` event with its own package
(`com.google.android.inputmethod.latin`) whenever it opens or closes.
`onAccessibilityEvent` treated any window-state-change to a different
package as a real app switch, so this event overwrote
`lastForegroundPackage` with the keyboard's package - meaning the periodic
static-content recheck (see above) then spent seconds re-querying the
*keyboard* instead of whatever app and image were actually still on
screen underneath it. Real app activities report as
`AccessibilityWindowInfo.TYPE_APPLICATION`; the IME (and other system/
overlay windows) don't - `onAccessibilityEvent` now checks this via the
service's own `windows` list and ignores window-state-change events from
non-application windows entirely, so they can no longer overwrite what
the cascade thinks is foreground.

### The launcher app is now visible in the Apps list

The Apps list in Settings was built from `queryIntentActivities()` against
`ACTION_MAIN` + `CATEGORY_LAUNCHER` - the intent apps register to show up
in the app drawer. The home/launcher app itself doesn't have its own
app-drawer icon; it registers under `CATEGORY_HOME` instead, so it never
appeared in the list at all - meaning it couldn't be found or whitelisted,
even though it was still being monitored/screenshotted like any other app
under "Monitor all except whitelisted" (confirmed via real logs showing
`com.android.launcher` reaching gates 6/7 repeatedly). `loadLaunchableApps()`
now also queries `CATEGORY_HOME` and merges the results (deduped by
package name); `AndroidManifest.xml`'s `<queries>` block had to declare
that intent too, or Android 11+ package visibility rules would silently
filter it back out even with the code change.

### Hidden/system packages and input methods are now visible in the Apps list too

Prompted directly by the Gboard false-monitoring bug above: even after
fixing the underlying cascade bug, there was still no way to *find*
`com.google.android.inputmethod.latin` (or any other package with no
launcher icon) in Settings to whitelist it as a belt-and-suspenders
measure - `loadLaunchableApps()` only ever queried `CATEGORY_LAUNCHER` +
`CATEGORY_HOME`, which by definition excludes input methods, background
services, and other OEM system packages.

`loadLaunchableApps()` now calls `PackageManager.getInstalledApplications()`
instead, returning every installed package regardless of launcher
visibility, tagged in the Apps list as "Input method" (cross-referenced
against `InputMethodManager.getInputMethodList()`) or "Hidden" (no
launcher/home intent) so they're easy to distinguish from ordinary apps.
Requires the `QUERY_ALL_PACKAGES` permission - Play Store restricts that
permission's use, but doesn't apply here since this app is only ever
sideloaded (see section 2's "Getting a build without building it
yourself"), never submitted to Play. A full unfiltered list of every
installed package can run into the hundreds once hidden/system ones are
included, so a search box was added above the (still collapsed-by-default)
list, filtering by label or package name - without it, finding one
specific package in that list would mean scrolling through all of them.

### Static-content recheck now queries live state, not a cached variable

A second, related instance of the IME hijacking bug: this time
`com.android.launcher` itself hijacked `lastForegroundPackage` for 4+
seconds while the user was still looking at a static Reddit photo - likely
a partial gesture-navigation swipe briefly showing the home screen behind
the current app. The launcher's window is a genuine `TYPE_APPLICATION`
window, so the earlier IME-specific fix (checking window type) didn't
catch this. Rather than special-case every possible spurious source,
`recheckStaticContent()` now queries `rootInActiveWindow` fresh on every
2s tick instead of trusting the event-driven `lastForegroundPackage`
field - asking the OS what's actually active right now sidesteps this
whole class of bug rather than enumerating causes one at a time.

### Tuned for detection speed over battery, per explicit request

Three timing constants were lowered together to minimize first-detection
latency, trading away some of the battery savings they were originally
tuned for:

- `ScreenCapturer.THROTTLE_FLOOR_MS`: 1500ms -> 900ms - back down to just
  under the platform's own screenshot rate limit
  (`ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`, roughly one call/second).
  Going lower than ~900ms buys nothing - the OS itself starts rejecting
  calls at that point.
- `ContentGuardService.STATIC_RECHECK_INTERVAL_MS`: 2000ms -> 1000ms - the
  periodic static-content fallback now fires twice as often, staying just
  above the new capture floor.
- `EventDebouncer.settleWindowMs`: 250ms -> 100ms - less delay between
  processing successive content-change events during scrolling.

Net effect: best-case first-detection latency drops from ~300-600ms to
roughly the same range but hit far more often (worst-case gap shrinks
from ~2s to ~1s), at a real, deliberate battery cost.

### Doubled back up for battery once detection became reliable

Once the pixel-based skin-region crop (`SkinTonePrefilter.analyze()`)
made per-frame detection reliable, the calculus above flipped: a slower
capture cadence now only costs latency, not whether explicit content gets
caught, since the classifier reliably catches it whenever it does get a
look. `ScreenCapturer.THROTTLE_FLOOR_MS` doubled 900ms -> 1800ms and
`ContentGuardService.STATIC_RECHECK_INTERVAL_MS` doubled 1000ms -> 2000ms
together, roughly halving capture+inference frequency for a real battery
win, at the cost of up to ~2s (from ~1s) before a fresh capture happens.
`EventDebouncer.settleWindowMs` (100ms) was left as-is - it wasn't part
of this specific trade.

### Static recheck now skips entirely while the screen is off

A full code review looking for battery opportunities found that
`recheckStaticContent()`'s 2-second timer loop had no check for whether
the screen was even on. `onAccessibilityEvent` is naturally quiet with the
screen off (no window-state changes occur), but this loop is timer-driven
and kept firing regardless - and accessibility services aren't Doze-
throttled the way ordinary apps are, so this ran on schedule 24/7,
including screen-off stretches (pocket, overnight charging), each tick
querying `rootInActiveWindow` and, since `rootInActiveWindow` can still
report the last-foreground app after the screen turns off, often actually
attempting a real screenshot capture and inference - the two most
expensive operations in the app - for a screen nobody could be looking at.

Unlike every other capture/interval trade in this section, this one is a
pure win, not a latency-vs-battery trade: a screen that's off has nothing
visible to detect, so there's no detection downside to skipping. Fixed
with a single `PowerManager.isInteractive` check at the top of the loop
body, before any capture is attempted - `ScreenCapturer`'s own 1800ms
throttle doesn't cover this case, since it's shorter than this loop's own
2000ms interval and so wouldn't actually suppress a screen-off capture
attempt the way it suppresses genuinely redundant same-second ticks while
the screen is in use.

### Static recheck was also missing the IME-window check the event path already had

A third instance of the IME-hijacking bug class (see "Keyboard opening/
closing was hijacking the 'foreground app' tracker" above), found from
real device logs: `com.google.android.inputmethod.latin` (Gboard) reaching
gates 5/6 repeatedly - `exit@GATE6_NO_SKIN_TONE` every ~2s - purely from
typing, with no monitored app ever opened. `onAccessibilityEvent` already
guards against IME windows via `isApplicationWindow(event.windowId)`, but
`recheckStaticContent()`'s direct `rootInActiveWindow` query never applied
that same check - and an IME window can genuinely become "the active
window" while it has input focus, not just via a spurious event, so this
wasn't just a redundant safety net. Fixed by applying the identical
`isApplicationWindow` check to this loop's `root.windowId` before
capture/scoring can happen at all.

### Capture cadence is now user-tunable instead of a hardcoded constant

`ScreenCapturer.THROTTLE_FLOOR_MS` and `ContentGuardService.STATIC_RECHECK_INTERVAL_MS`
were both hardcoded - every retune documented above ("Tuned for detection
speed over battery", "Doubled back up for battery") meant editing the
constant and shipping a new build, for a trade-off (detection latency vs.
battery) that's genuinely device/user-dependent rather than one-size-fits-all.

`PrefsRepository.captureThrottleMs` replaces `ScreenCapturer`'s constant,
editable from a new "Capture cadence" card in Settings (same slider
pattern as the NSFW threshold and lockout cards) - default unchanged at
1800ms, range 900ms (the platform's own `takeScreenshot()` rate-limit
floor, so lower buys nothing) to 5000ms. `PrefsRepository.staticRecheckIntervalMs`
is derived from it (`captureThrottleMs + 200ms`) rather than exposed as
its own slider - it only ever needs to stay a little above the capture
throttle floor (see `recheckStaticContent()`'s doc comment for why), so a
second independent slider would just let the user create that specific
bad configuration for no benefit. `ScreenCapturer` now takes a
`PrefsRepository` in its constructor and reads `captureThrottleMs` fresh
on every capture call, so a Settings change takes effect immediately, no
service restart needed.

### Text scan interval split off into its own slider, well above the capture-cadence range

`textScanIntervalMs` (paces gate 4b's accessibility-tree walk - see that
gate's own section below) started out *derived* from `captureThrottleMs`,
clamped to a 300-500ms range regardless of where the capture-cadence
slider sat. That derivation made sense while gate 4b matched live
keystrokes - it existed specifically to guarantee catching one within half
a second. Once gate 4b moved to matching rendered on-screen text instead
(same section below), that urgency no longer applied: on-screen content
doesn't need the same near-instant response a keystroke does, so tying
this to the capture-cadence slider's narrow range was leaving a real,
low-risk battery saving on the table - this walk is hundreds of binder
calls into the foreground app, and real on-device logs showed roughly
seven of them per successful capture while scrolling Chrome at the old
300ms floor.

Split into its own independent `PrefsRepository.textScanIntervalMs`
slider - Rules tab's "Text scan interval" card, same
weakening-needs-password convention as every other slider here (raising
the interval = scanning less often = the weakening move). Default raised
from the old floor's 300ms to 3000ms - a deliberate, explicit choice to
start from "battery-conscious" rather than "as fast as the old derivation
allowed," now that there's no half-second guarantee to protect. Range
extended to 300ms-15000ms (previously 300-500ms) to give the slider room
to actually matter.

Also capped `NodeInspector`'s `visibleText` collection at
`MAX_VISIBLE_TEXT_CHARS` (4000 chars) while here - a free efficiency win
with no detection trade-off, unlike the slider above. A dense feed/article
screen could otherwise push `visibleText` into the tens of KB, and every
keyword match (`IncognitoDetector.CONTENT_KEYWORDS`,
`KeywordBlocklist.EXPLICIT_KEYWORDS`) is a full scan of that string. A
matching keyword is essentially always going to appear, if it appears at
all, well within the first few thousand characters of on-screen content,
so this bounds the worst case without touching real-world recall.

### WebView was polluting the crop region in browsers

Real-world testing found explicit content in Chrome consistently scoring
low ("Safe for Work" dominating) while swiping through a page, but
blocking immediately on the slightest zoom - the opposite pattern from a
missed detection, and a strong signal the crop region itself was wrong
rather than the classifier being wrong. Cause: `IMAGE_CLASS_HINTS`
included `"WebView"`, which feeds the *strict* crop-region calculation
(`imageBounds`), not just the permissive "should we bother capturing"
check. Chrome renders an entire page inside one large `WebView`-classed
node spanning nearly the whole screen, so the crop region degenerated to
"the whole page" - diluting one specific photo among surrounding page
content, same as the earlier Reddit-feed dilution bug, except here the
crop mechanism couldn't help at all, because the "image" it found *was*
the whole page. Zooming in worked because the photo then fills the whole
WebView, making crop-to-page and crop-to-photo coincide by accident.
`WebView` removed from `IMAGE_CLASS_HINTS` entirely - gate 3's permissive
`hasSubstantialContent` check still triggers on browser content
regardless (a WebView's sheer size guarantees that), so this only
affects crop precision, not whether capture happens at all. Not fully
verified whether Chrome exposes individual DOM image elements to
`NodeInspector` in a form the remaining heuristics can target - if not,
capture falls back to the whole frame (same dilution risk, minus the
false confidence of a mislabeled "targeted" crop) - worth retesting to
confirm.

### Gate 6 now finds *where* skin is, not just *whether*, pixel-based

Real-world screenshots confirmed the root cause behind persistent misses
on both native Reddit and Chrome: a photo post's actual explicit content
typically occupies under half the screen, surrounded by real UI chrome
(header/toolbar, username/NSFW tag/title text, vote/comment buttons,
even the next post already peeking in) - sometimes with black
letterboxing bars around the photo itself on top of that. This dilutes
classifier confidence the same way regardless of whether the surrounding
app is native Compose (Reddit) or a rendered webpage (Chrome), and
accessibility-tree-based cropping (`NodeInspector`/`ScreenCapturer`'s
`cropRegion`) can't be made reliable across every framework - Reddit's
semantics-merging and Chrome's DOM/CSS rendering are two unrelated
reasons precise bounds aren't always available.

Rather than keep chasing framework-specific accessibility quirks,
`SkinTonePrefilter.analyze()` now buckets the captured frame into an 8x8
grid and returns the bounding region of wherever skin-toned pixels are
actually concentrated, not just a global yes/no ratio. `processFrame`
crops to that region (on top of whatever accessibility-based crop, if
any, already applied) before running the classifier. This works
identically no matter what drew the pixels, since it never touches the
accessibility tree at all - a real, pixel-level view of where the
explicit content actually is.

### Block dismissal goes back twice, then home

Tapping "OK" on the fake-crash dialog (or pressing back, if "Auto-dismiss
on block" is on) performs `GLOBAL_ACTION_BACK` **twice** (200ms apart, so
each transition actually finishes before the next fires) followed by
`GLOBAL_ACTION_HOME` (`ContentGuardService.dismissBlockedApp()`). One back
press alone often only closes an in-app photo/video viewer without
leaving the app itself - which meant Recents' task-switcher thumbnail for
that app could still show whatever explicit content was last rendered
right before the overlay went up, even though the overlay itself was
gone. Two back presses plus home closes that gap.

### Watching the cascade

```bash
adb logcat -s ContentGuardService ScreenCapturer NsfwClassifierFactory NudeNetDetector BlurOverlayController
```

Every processed event logs exactly one `exit@GATE...` line (see
`ContentGuardService.processFrame`), so you can see precisely how far each
screen got through the cascade - `GATE1_WHITELIST` / `GATE2_DEBOUNCE` mean
gate 1/2 stopped it, `GATE8_BLOCK` means it was blocked, etc.

### Gate 4: private/incognito browsing is blocked outright, browser-agnostic

Browsers set `FLAG_SECURE` on private/incognito windows specifically to
block screenshots and screen recording - which also blocks
`AccessibilityService.takeScreenshot()` (what `ScreenCapturer` uses) with
no exception for accessibility services. That means gates 5-7 (capture,
skin-tone prefilter, NN classifier) structurally cannot see into a private
tab at all, on any browser, ever - no amount of retuning fixes that,
because the classifier never gets a frame to look at.

`IncognitoDetector.kt` sidesteps this by detecting *presence* instead of
inspecting content, via two signals, both restricted to
`IncognitoDetector.BROWSER_PACKAGES`:

- **Title check (primary)**: `onAccessibilityEvent` matches
  `TITLE_KEYWORDS` against the window's own title on a
  `TYPE_WINDOW_STATE_CHANGED` event - confirmed against real on-device
  titles (Chrome): a regular tab reports `"Chrome: New tab"` (no match), an
  incognito tab reports `"Chrome: New Incognito tab"` (matches). Logs
  `GATE4_INCOGNITO_DETECTED title="..."` and blocks immediately.
- **Content fallback**: `processFrame()` matches the narrower
  `CONTENT_KEYWORDS` against `NodeInspector.scan().visibleText` (the same
  tree scan gate 3 already does every frame, restricted to nodes
  `isVisibleToUser()` reports as actually on screen - see point 3 below),
  for cases where the title alone didn't carry the signal. Logs
  `GATE4_INCOGNITO_DETECTED content keyword="..."`, naming the specific
  keyword that matched.

Both block with the same overlay as a real `GATE8_BLOCK` - same
persist-until-dismiss-or-app-switch behavior, no new UI.

**Real-world testing found two rounds of false positives before landing
here, both instructive:**

1. The first version checked every app (not just browsers) and matched a
   bare `"incognito"` against the *entire* accessibility tree's
   concatenated text - fired on ordinary Chrome browsing and on Gboard,
   which genuinely shows its own "Incognito mode" privacy indicator
   whenever the field it's typing into is flagged private (in any app),
   and this codebase has hit the general "the IME's own window briefly
   looks like the foreground package" bug class before. Fixed by
   restricting both checks to `BROWSER_PACKAGES`, and splitting
   `TITLE_KEYWORDS` (safe to include the bare word - a single short
   string, no concatenation risk) from a narrower `CONTENT_KEYWORDS`
   (multi-word phrases only, since Chrome's tab-switcher button reports an
   incognito tab *count* in its content description even at zero, so the
   bare word was present in the tree on ordinary pages too).
2. With those fixed, the *title* check then appeared to fire on every
   Chrome tab in one round of testing - but on-device logging
   (`GATE4_TITLE_DEBUG`, added specifically to check this rather than
   guess again) showed the title field is in fact clean and correct
   (`"Chrome: New tab"` vs. `"Chrome: New Incognito tab"`); that particular
   report was almost certainly an incognito tab left open from testing the
   previous fix, not a real false positive.
3. Even with the title logic confirmed correct in isolation, Chrome kept
   coming back fully blocked on real-device retesting, and the actual
   cause wasn't root-caused at the time - something about Chrome
   specifically was still misfiring somewhere beyond what
   `GATE4_TITLE_DEBUG` checked. Chrome's package IDs were temporarily
   commented out of `IncognitoDetector.BROWSER_PACKAGES` so normal Chrome
   use wasn't broken in the meantime.

   **Root cause, found on a later pass**: `NodeInspector.scan()`'s
   `visibleText` - despite the name - never actually checked
   `isVisibleToUser()`. It walked and concatenated text/contentDescription
   from *every* node reachable from the root, including anything off-screen
   or sitting in a collapsed/hidden panel, not just what was actually
   showing. The content-based check (unlike the title check) also ran
   continuously - every real event plus every 2s static-content recheck -
   with no debug logging of *which* keyword matched, so a stray
   `CONTENT_KEYWORDS` match anywhere in Chrome's tree had both a much wider
   surface to fire on and no way to diagnose it when it did. Fixed by (1)
   gating `NodeInspector`'s text collection on `isVisibleToUser()`, and (2)
   `IncognitoDetector.matchingContentKeyword()` now surfacing which keyword
   matched in the `GATE4_INCOGNITO_DETECTED content keyword="..."` log line.
   Chrome's package IDs are back in `BROWSER_PACKAGES` on that basis - if
   this recurs, the log now says which keyword fired instead of leaving
   another unexplained report to re-investigate from scratch.
4. Real-device testing (with a screenshot) found a real detection gap, not
   a false positive this time: entering incognito via Google's own account-
   chooser page (`accounts.google.com`'s "Go Incognito" / "Browse privately
   or sign in temporarily" option under the account picker, not Chrome's
   own 3-dot-menu "New Incognito Tab" item) wasn't blocked. That flow does
   open a real incognito tab, but navigates straight to a page instead of
   showing the blank "New Incognito tab" placeholder Chrome normally shows
   - so the resulting window title is just whatever page loaded, never
   containing the word "incognito" at all, and `TITLE_KEYWORDS`' bare-word
   match had nothing to catch. Added `"go incognito"`, `"browse privately"`,
   and `"you've gone incognito"` (Chrome's own well-known Incognito New Tab
   Page heading, for the case where an incognito tab does land on Chrome's
   own NTP) to both `TITLE_KEYWORDS` and `CONTENT_KEYWORDS`. This is
   inherently a text-matching approach, though, so it can only ever cover
   phrases actually observed or reasonably predicted - if incognito is
   entered via some other flow that lands directly on a third-party page
   with no incognito-related text anywhere in its title or visible content,
   neither check has anything to match. The existing `GATE5_CAPTURE_THROTTLED_OR_FAILED`
   log line (from `ScreenCapturer`'s own throttle *and* from `FLAG_SECURE`
   structurally blocking capture) repeating for a browser package with no
   preceding `GATE4_INCOGNITO_DETECTED` line is the diagnostic signal for
   this specific failure mode - it means capture is failing (consistent
   with a private tab) but gate 4 never caught it.

   **Correction, found while building gate 5b below**: `AccessibilityService
   .takeScreenshot(displayId, ...)` (what `ScreenCapturer` actually calls)
   does *not* fail/error on a `FLAG_SECURE` window the way this point
   assumed - confirmed against the platform CTS test suite
   (`AccessibilityTakeScreenshotTest`), where only the *window*-scoped
   `takeScreenshotOfWindow(windowId, ...)` (a different, newer method this
   app doesn't use) returns `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW`. The
   *display*-scoped call this app uses instead **succeeds**, returning a
   real bitmap with the secure window's own region rendered flat black -
   so `GATE5_CAPTURE_THROTTLED_OR_FAILED` was never actually the diagnostic
   signal for this; it just happened not to contradict the theory at the
   time. See gate 5b immediately below for the fix that's actually
   grounded in this corrected understanding.

Deliberately no Settings toggle to disable this - the point is that
private browsing can't be used to evade the rest of the cascade, so it
shouldn't have an easy in-app off switch any more than the password-gated
Settings/Accessibility screens do. Not wired into the N-strikes/lockout
counters or usage stats - it's an independent block, not treated as an
explicit-content strike.

**`BROWSER_PACKAGES` is a floor, not the whole story.** Real-world use
found a second gap beyond wording: `com.androidbull.incognito.browser`
(a real, always-private browser) wasn't in the hand-maintained list at
all, so every check above - gate 4, 4b, and 5b - was simply invisible to
it, whack-a-mole style. `IncognitoDetector.refreshInstalledBrowsers()`
closes this by querying `PackageManager` for every app that registers to
handle a plain `http`/`https` `ACTION_VIEW` intent - the same mechanism
Android's own "Open with" chooser and default-browser picker use to
decide what counts as a browser - and unions the result with
`BROWSER_PACKAGES`. `isBrowserPackage()` checks both sets, so a brand new
or niche browser is covered automatically once installed, not after being
individually reported. This app already holds `QUERY_ALL_PACKAGES` (see
`AndroidManifest.xml` - sideloaded-only distribution, so the Play Store
restriction on that permission doesn't apply), so the query sees every
installed app directly with no extra `<queries>` manifest declaration
needed.

Refreshed on service connect (covers anything installed while the service
wasn't running to hear about it), and otherwise driven by an
`ACTION_PACKAGE_ADDED` broadcast receiver registered in
`ContentGuardService.onServiceConnected()` (unregistered in `onDestroy()`) -
not a periodic timer. Updates of already-installed apps are deliberately
ignored: the receiver skips any broadcast carrying `EXTRA_REPLACING` and
doesn't listen for `ACTION_PACKAGE_REPLACED` at all, since a browser can
only *enter* the set on a first-time install, and app updates (Play Store
auto-update) fire constantly for no registry-relevant reason - they were
previously causing a full `BROWSER_REGISTRY_REFRESHED` walk on every
update. A first-time install is the only package event that can add a
browser, so there's no reason to re-query on a clock or on a version bump.
Registered via
`Context.registerReceiver()` rather than a manifest `<receiver>`
specifically because manifest-declared receivers for most implicit
broadcasts are restricted on Android 8+ - a context-registered one isn't,
and this only ever needs to exist while the service itself is alive
anyway. `RECEIVER_NOT_EXPORTED` is correct here (not
`RECEIVER_EXPORTED`): `ACTION_PACKAGE_ADDED` is a protected system
broadcast only the OS itself can send, so no other app needs to be able to
trigger this.

### Gate 4b: keyword-based blocking on rendered content, not just search intent

`KeywordBlocklist.kt` blocks an app outright the moment an explicit-content
keyword appears anywhere on screen - a page, a post, a caption, a title -
whether reached by typing a search, tapping a link or thumbnail, or just
scrolling into it. Same placement in `processFrame` as gate 4 above,
checked before GATE3's image-content check, for the same reason: this
should block regardless of whether an image is even on screen yet.

This gate has gone through three real designs, in order, each a direct
response to a concrete failure the previous one hit:

1. **Whole-page text, unscoped by app.** The original version matched
   `EXPLICIT_KEYWORDS` against every visible node's text - the same
   `NodeScanResult.visibleText` gate 4's content-check uses.
2. **Editable-field-only, browser-restricted.** Matching whole-page text
   with no further scoping is exactly what gate 4 (see above) already
   proved false-positive-prone: health/biology articles, sex-ed material,
   ordinary news coverage, and moderation-policy discussions can all
   legitimately contain these words. So this gate was narrowed to match
   only `NodeScanResult.inputFieldText` - text from editable/focused nodes,
   i.e. what's actively being typed, not incidental page content - and
   restricted to `IncognitoDetector.BROWSER_PACKAGES`, reusing gate 4's
   package check for convenience since the original use case was address
   bars. `inputFieldText` itself went through its own real-device bug
   history at this stage (a depth-capped, visibility-gated walk silently
   missing the field someone was actually typing into on Reddit and in at
   least one browser - fixed by also sourcing it from
   `root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)`, an OS-level lookup
   with no depth limit or visibility requirement).
3. **Back to whole-page text, unscoped by app - the current, settled
   design.** The narrower version's own gap became the active complaint:
   restricting to editable fields meant a post tapped rather than
   searched for, or a search box outside a small hand-maintained browser
   list (Play Store, Reddit, Instagram, ...), was never checked at all.
   Explicit, informed choice to trade back some of design 2's precision
   for design 1's coverage - full `EXPLICIT_KEYWORDS` list, matched against
   `visibleText`, in every monitored app, not just browsers.
   `inputFieldText` and its `findFocus` machinery were removed outright
   (nothing else used it) rather than kept alongside the whole-page match,
   since a superset of what it caught is now covered by (1). The
   false-positive risk design 2 was built to avoid is real and accepted,
   not overlooked - see `GATE4B_KEYWORD_BLOCKED keyword="..."` below for
   how it's kept diagnosable.

`KeywordBlocklist.EXPLICIT_KEYWORDS` favors high-precision terms - known
adult platform names (`pornhub`, `xvideos`, etc. - unambiguous by
themselves) and explicit-content genre phrases (`"xxx video"`, `"nude
pics"`, ...) - over bare anatomical terms, which show up constantly in
ordinary non-adult contexts and would be far noisier still against
whole-page text. Not exhaustive by design - a starting set of the terms
most likely to indicate adult content, not an attempt to enumerate every
possible adult site or slang term that exists. `ContentGuardService` logs
`GATE4B_KEYWORD_BLOCKED keyword="..."` on every block, naming the exact
term that matched - the same diagnose-from-logs pattern gate 4 already
established, and the main defense against this design's accepted
false-positive risk: a real false positive is a direct lookup (which term,
which app) instead of a re-investigation.

Not restricted to `IncognitoDetector.BROWSER_PACKAGES` - runs in every
monitored app, so a Reddit post title, an Instagram caption, or a Play
Store listing matches exactly the same as a browser tab does.

No dedicated on/off Settings toggle, same reasoning as gate 4 - but unlike
gate 4, the keyword list itself is editable: `PrefsRepository.getExplicitKeywords()`
starts from `KeywordBlocklist.EXPLICIT_KEYWORDS` until customized, at which
point the stored set replaces the default rather than layering on top of
it. The Settings screen's "Blocked keywords" card (password-gated, same as
every other Settings card) lets the developer add/remove terms and reset
back to the built-in list. This matters more here than it did for the
narrower, input-field-only design: removing a keyword that turns out to
match too broadly against rendered text (a term that also names a
mainstream news topic, say) is the intended escape hatch for this design's
accepted trade-off, not just a nice-to-have. Clearing every keyword still
functionally disables the gate entirely, the same way setting the NSFW
threshold to 1.0 already can for gates 6/7 - kept editable anyway because
a fixed, unreviewable list can't be tuned for false positives/negatives
actually observed on a real device.

### Gate 5b: FLAG_SECURE detection - asked of the platform, in every monitored app

Explicit user request: gate 4/4b's keyword matching only ever catches a
private/incognito tab if that browser's own UI happens to use wording one
of `TITLE_KEYWORDS`/`CONTENT_KEYWORDS` already lists - a real gap for any
browser using different phrasing, a different language, or one nobody's
tested against yet. `SecureContentDetector.kt` closes that gap
structurally instead of adding more keywords: Android renders *any*
`FLAG_SECURE` window as flat black to every capture path, platform-wide,
regardless of what that window's own text says - browsers set this flag on
private tabs for exactly this reason, so detecting the black-out itself
doesn't need to know anything about a given browser's incognito wording,
or even that the browser exists yet.

Requires both very low average brightness *and* very low variance
(`SecureContentDetector.MAX_AVG_LUMA` / `MAX_STD_DEV`), not just "dark" -
deliberately conservative, since an ordinary dark-themed page still has
real text/icon/border variation a true `FLAG_SECURE` cutout doesn't have
at all (nothing real was ever rendered into it).

#### The bypass that rewrote this gate

Real-world report: *"on my Android phone, some apps you can toggle turn off
screenshots and screen capture - if there's a toggle on the app, it lets me
view things without an incognito block."*

Correct, and it was a complete bypass of gates 5-7 for any app that isn't a
browser. The original gate above ran under `if (IncognitoDetector
.isBrowserPackage(pkg))`, because the only case it was built for was a
private/incognito tab. But `FLAG_SECURE` is not a browser feature - it's one
line any app can set, and a long list of them expose it as their own
user-facing switch ("block screenshots", "hide from recents and screen
recording", view-once/secret-chat modes, third-party gallery and vault apps,
and browsers' own settings in *both* directions - Firefox for Android even has
an "allow screenshots in private browsing" toggle that turns the flag off).

Flip such a switch in any monitored non-browser app and the entire cascade
walked off a cliff, quietly and with no log line to show it:

1. Gate 3 sees real image nodes in the accessibility tree - `FLAG_SECURE`
   doesn't hide the semantic tree, only pixels.
2. Gate 5's capture **succeeds** and returns a frame that is entirely flat
   black (see the "Correction" under gate 4 above - the display-scoped
   `takeScreenshot()` doesn't fail on a secure window, it just renders it
   black).
3. Gate 5b didn't look, because the package isn't a browser.
4. Gate 6's skin-tone prefilter finds no skin in an all-black frame, and the
   cascade exits at `GATE6_NO_SKIN_TONE` - the single most routine,
   least-suspicious exit there is.

So the app reported itself healthy, the Debug log looked normal, and the
screen was never examined at all. Worth naming plainly: this is the
fail-*open* direction, and it was reachable from a toggle inside the app
being monitored, needing no password, no root, and no ADB.

#### What it does now

**Ask the platform, don't infer from pixels.** `AccessibilityService
.takeScreenshotOfWindow(windowId, ...)` (API 34+) returns
`ERROR_TAKE_SCREENSHOT_SECURE_WINDOW` for exactly one reason, checked against
AOSP rather than assumed: `AccessibilityInteractionController
.takeScreenshotOfWindowUiThread()` tests `mViewRootImpl.getWindowFlags() &
FLAG_SECURE` and refuses. That is the same bit the app set when its toggle was
switched on - a direct answer, not a threshold. `ScreenCapturer
.probeWindowSecure()` wraps it and returns `Secure` / `NotSecure` /
`Unknown(errorCode)`; the success path's full-window `HardwareBuffer` is closed
immediately, since only the outcome matters.

Two AOSP details this depends on, both verified in
`AbstractAccessibilityServiceConnection`:

- The 333ms request interval is tracked **separately** for the two APIs, and
  per window id for this one (`mRequestTakeScreenshotOfWindowTimestampMs` vs
  `mRequestTakeScreenshotTimestampMs`). A probe therefore can't consume the
  display capture's budget, so no settle delay is needed between them and a
  probe can never cause a `GATE5_CAPTURE_FAILED errorCode=3` in the same cycle.
- A DRM *surface* inside a non-secure window (streaming video) does **not**
  trigger the secure-window error - only the window flag does. That's the
  behavior we want: Netflix renders black to a display capture but isn't an app
  hiding its whole UI from the guard.

**Runs before gate 3 and before any capture.** An app blocking capture has
hidden everything gates 5/6/7 could have scored, whether or not its tree
exposes image-shaped nodes this frame - so "no image nodes" is no longer a hole
to fall through (it was: the pixel half of this gate can only run when gate 3
passes *and* a capture succeeds, which left any app rendering into a
canvas/surface, or just not labelling its views, invisible).

**Applies in every monitored app**, not just browsers -
`ContentGuardService.secureWindowChecksApply()`:

- Browsers: always, as before.
- Every other monitored app: when `PrefsRepository.blockSecureWindowsEverywhere`
  is on (**default on** - fail closed) *and* the platform can confirm
  `FLAG_SECURE` directly. On API 30-33, where `takeScreenshotOfWindow` doesn't
  exist, this deliberately stays browser-only rather than blocking an entire
  device's apps on a pixel heuristic. The one real device this runs on
  (ColorOS 16 / Android 16, see `docs/COLOROS.md`) is well past that floor.

**The pixel heuristic is now evidence, not a verdict.** `SecureContentDetector`
still runs on every captured frame in scope, but a flat-black frame no longer
blocks on its own where the platform can be asked. Instead it marks the window
for an immediate re-probe (`SecureWindowTracker` drops `NOT_SECURE`'s re-probe
interval from 10s to 3s on suspicion), so a `FLAG_SECURE` raised *mid-window* -
a secret chat opened, a private tab switched to - is confirmed and blocked on
the next cycle (~one capture interval) rather than blocked on a guess now.
Nothing is lost by waiting: a flat-black frame has no content for gates 6/7 to
read anyway. Where no definitive answer is available (API < 34, or a probe that
came back `UNKNOWN`), pixels are all there is and this does block on them - but
only after `MIN_UNCONFIRMED_SUSPICIOUS_FRAMES` (2) in a row, which is what
separates a real hidden screen from a splash screen, an app-transition frame,
or a pure-black AMOLED theme. A confirmed `NOT_SECURE` retires any run of black
frames that preceded it, so an accumulated count can't be spent later on the
first `UNKNOWN`.

Probes are paced, not per-frame: a verdict is cached per (package, window) and
only *acted on* while it's inside its own re-probe interval, so
`shouldProbe() == false` is itself the statement "this cached verdict is still
current". Acting on the cache matters as much as probing does - without it,
dismissing the block overlay on a secure window would leave that app unblocked
until the next probe came due. For the common case (an ordinary, capturable
window) the cost is one window screenshot per 10s per app, against a display
capture every 1.8s.

Only the app's own window is ever judged: `secureWindowVerdict()` skips
anything `isApplicationWindow()` rejects, so a secure IME or overlay window
sitting on top of the foreground app can't get that app blocked - the same
class of false positive this codebase already hit with Gboard (see
`IncognitoDetector`'s doc comment).

#### Escape hatch, and why it's shaped this way

Blocking every app that hides its screen is the *right* default for this app's
purpose but it will occasionally land on something legitimate - banking,
payments, a password manager, a work profile app. Two ways out, both
password-gated, both the existing machinery rather than a new one:

1. **Whitelist the individual app** (Apps tab). Preferred: it's narrow, and an
   app you'd exempt from screen-capture blocking is usually one you don't want
   scanned at all.
2. **Turn "Block hidden screens" off** (Rules tab). This is the blunt
   instrument - it restores the old browser-only behavior device-wide. Turning
   it *off* is a weakening move, so it takes the password and is deferred by
   delay-before-unlock like every other weakening move
   (`PendingWeakenAction.SetBlockSecureWindowsEverywhere`); turning it back on
   is free and instant, the same asymmetry as every other control.

Deliberately **not** a separate "these apps may hide their screen" exemption
list. It would be a third scope list to maintain alongside the whitelist and
the monitored set, for a case the whitelist already covers, and per this
class's own history (`BROWSER_PACKAGES`) a hand-maintained package list is
whack-a-mole that a built-in seed would only make look finished.

#### Diagnostics

| Log line | Means |
| --- | --- |
| `exit@GATE5B_SECURE_WINDOW_CONFIRMED windowId=... browser=...` | The platform confirmed `FLAG_SECURE` on this window. The block path that closes the reported bypass. |
| `exit@GATE5B_SECURE_CONTENT_DETECTED ... frames=N unconfirmed` | Blocked on pixels alone after N consecutive flat-black frames - API < 34, or repeated `UNKNOWN` probes. |
| `WINDOW_SECURITY_PROBE verdict=UNKNOWN windowId=... errorCode=...` | Logged **unconditionally**: this window can't be checked definitively, which silently drops the gate back to pixels. A sustained run of it is the signal that something (an OEM restriction, a wedged app UI thread) is degrading this gate - same reasoning as `GATE5_CAPTURE_FAILED`. `errorCode=-1` is the lost-callback sentinel. |
| `WINDOW_SECURITY_PROBE verdict=SECURE\|NOT_SECURE ...` | Verbose-only. Every probe that got a real answer. |
| `SECURE_CONTENT_CHECK avgLuma=... stdDev=...` | Verbose-only. Every pixel evaluation, so a missed detection or an unexpected hit on real dark-mode content is a threshold lookup rather than a guess. |
| `SECURE_CONTENT_SUSPECTED ... awaitingProbe=true` | Verbose-only. A black frame that's waiting for the platform's answer instead of blocking. |

The `SecureContentDetector` thresholds have still never been tuned on a real
device - but they now matter far less than they did, since on Android 14+ they
only decide *when to ask*, not *whether to block*. If
`GATE5B_SECURE_WINDOW_CONFIRMED` never fires on an app whose screenshot toggle
is demonstrably on, check for `WINDOW_SECURITY_PROBE verdict=UNKNOWN` first
(the platform declining to answer), then whether the app is monitored at all
(`GATE1_WHITELIST`).

## 4. The TFLite backend (removed)

Gate 7 originally shipped as a skeleton `TFLiteNsfwClassifier` reading a
`assets/nsfw.tflite` you were expected to convert yourself (GantMan/nsfw_model
MobileNetV2, via `tools/convert_nsfw_model.py`). That was superseded by
section 5's NudeNet 320n ONNX detector, and the TFLite path has now been
removed entirely: the asset was never committed, so the branch could not
activate in any shipped build, while `libtensorflowlite_jni.so` was packaged
into every APK regardless - ~14MB across the four ABIs that used to be built.

`tools/convert_nsfw_model.py` is kept, since it is the only record of the
conversion recipe. To restore the backend, recover `TFLiteNsfwClassifier.kt`
and the two `org.tensorflow:*` dependencies from git history and re-add the
branch in `NsfwClassifierFactory.create()` - it was the third and last link
in that chain, after NudeNet and the legacy `nsfw.onnx`.

## 5. NudeNet 320n - detection instead of classification (live, gate 7 default)

Gate 7 previously ran `prithivMLmods/siglip2-mini-explicit-content`, a
whole-image 5-class classifier. That was replaced because the underlying
problem was **taxonomy, not model quality**: a whole-image classifier makes
one global judgement, and "gym clothes" vs. real nudity share the same
dominant visual signal (skin area + body shape) - no amount of threshold
tuning on a single scalar score reliably separates them.

`notAI-tech/NudeNet` v3's `320n` model is a body-part **detector**
(YOLOv8-family, ~7MB ONNX, bundled directly in the `nudenet` PyPI wheel -
no external download needed) instead of a whole-image classifier. Exposed
vs. covered is encoded directly in its 18-label set (e.g. gym clothes -> a
`*_COVERED` label -> never blocks), so the safe/unsafe distinction is a
rule over labels, not a tuned threshold over one global score.

### Model + runtime

- **Asset**: `app/src/main/assets/320n.onnx`, extracted as-is from the
  `nudenet` PyPI package (`pip download nudenet --no-deps`, unzip the
  wheel, the model is at `nudenet/320n.onnx`). **FP32, not quantized** -
  INT8 would need a static calibration dataset made of exactly the content
  this app exists to avoid collecting, and quantization degrades
  small-object recall worst, which is already this model's weakest point
  (see "Known limitation" below).
- **Execution provider**: XNNPACK (`OrtSession.SessionOptions.addXnnpack()`,
  confirmed present in `onnxruntime-android:1.27.0`'s Java API via
  `javap` against the real AAR from Maven Central), 2 threads
  (`intra_op_num_threads`), CPU EP as automatic fallback if XNNPACK init
  fails - same fallback pattern as every other gate-7 backend in this
  project. Deliberately **not** NNAPI (deprecated on Android 15) and
  **not** the NPU (its fixed per-call wake cost dominates for this
  cascade's tiny, sporadic inferences).
- **Input**: 320x320, NCHW float32, RGB, values in [0,1]. Letterboxed by
  padding to a square on the **bottom/right only** (black fill, no
  centering) then resizing - confirmed from `nudenet.py`'s own
  `_read_image`/`cv2.copyMakeBorder` + `cv2.dnn.blobFromImage` recipe in
  the PyPI package, not assumed.
- **Output**: `output0`, shape `[1, 22, 2100]` - confirmed by loading the
  actual ONNX graph and running it (`onnxruntime.InferenceSession.get_outputs()`
  plus a real inference call). 4 box channels (`cx, cy, w, h`, absolute
  320-space pixel coordinates, already grid+stride decoded in the graph) +
  18 class-confidence channels (already sigmoid-activated in-graph -
  confirmed by the output range on a random-noise input). **NMS is not
  baked into the graph** - `NudeNetDetector` runs its own greedy
  class-agnostic NMS (IoU 0.45, 0.2 candidate cutoff before NMS), matching
  `nudenet.py`'s own `cv2.dnn.NMSBoxes(boxes, scores, 0.25, 0.45)` call.

### Label-set gate, not a scalar threshold

`NudeNetGatePolicy.DEFAULT_BLOCK_THRESHOLDS` (in `NudeNetDetector.kt`) is
the only place block-list membership and per-label thresholds live -
config-driven the same way `SiglipNsfwClassifier`'s (now removed)
`DEFAULT_CLASS_POLICIES` was, a constructor-overridable map rather than
scattered `if (label == ...)` checks. Only four labels gate blocking by
default, each at 0.5: `FEMALE_GENITALIA_EXPOSED`, `MALE_GENITALIA_EXPOSED`,
`BUTTOCKS_EXPOSED`, `ANUS_EXPOSED`. Every other label - all `*_COVERED`
labels, `BELLY_EXPOSED`, `ARMPITS_EXPOSED`, `FEET_EXPOSED`, `FACE_MALE`,
`FACE_FEMALE` - is absent from the map, which means it never blocks
regardless of confidence.

**`FEMALE_BREAST_EXPOSED`/`MALE_BREAST_EXPOSED` are excluded from
`DEFAULT_BLOCK_THRESHOLDS` itself** (NudeNet has a documented tendency to
mislabel male chests as `FEMALE_BREAST_EXPOSED`, which for a cascade that
also sees a lot of sport/gym content risked making shirtless men the
dominant false-positive source), **but `NsfwClassifierFactory` currently
opts back in to `FEMALE_BREAST_EXPOSED` specifically** -
`BLOCK_FEMALE_BREAST_EXPOSED = true` at the top of
`NsfwClassifierFactory.kt` merges
`NudeNetGatePolicy.FEMALE_BREAST_EXPOSED_THRESHOLD` into the thresholds
passed to `NudeNetDetector`'s constructor, live as of this commit. This
means real female breast exposure now blocks, at the accepted cost that
NudeNet's gender-misclassification bug can still occasionally flag a
shirtless man as `FEMALE_BREAST_EXPOSED` too - watch for that specific
false-positive pattern. `MALE_BREAST_EXPOSED` stays off
(`NsfwClassifierFactory.BLOCK_MALE_BREAST_EXPOSED = false`) - flip that
constant too if you also want to block on that label after testing. Both
breast labels are always detected and logged regardless of whether they
gate blocking.

`NudeNetDetector.scoreNsfw()` (the `NsfwClassifier` interface method the
existing cascade calls) returns 1f if any block-listed label's detection
score exceeds its threshold, else 0f - same "always trips the app's
capped-at-1.0 `nsfwThreshold` slider" trick `SiglipNsfwClassifier` used, so
the label-set decision is authoritative regardless of where that slider
sits, without needing to touch `ContentGuardService`'s existing
threshold-compare line or any persisted setting.

### Per-frame logging + timing instrumentation

Every call to `NudeNetDetector.detect()`/`scoreNsfw()` logs one line (tag
`NudeNetDetector`, also mirrored to `DebugLogBuffer` for the Settings
"Debug log" card): the source package, the analyzed region's pixel
dimensions, every post-NMS detection (label + score + box), the block
decision, which execution provider actually served the inference, and a
preprocess/inference/decision timing breakdown.
`ContentGuardService.processFrame()` separately logs the capture-phase
timing (`captureMs`) right before calling into the classifier, so the full
capture -> preprocess -> inference -> decision chain is visible together
in `adb logcat -s NudeNetDetector ContentGuardService` (or the Debug log
card), tagged by the same package on every line.

### Known limitation, deliberately not worked around yet

320x320 is roughly a 4x downscale from a 1272px-class screen, and YOLO's
stride-8 detection head needs ~16px at *model* resolution to fire on
something - back-projected to the real screen, that's about 64px. A
fullscreen photo or video is unaffected; a small feed thumbnail may go
undetected. Rather than guess at a fix before real usage data justifies
the extra cost, the per-frame logging above exists specifically so
miss-rate can be measured first. `NudeNetDetector.TILED_ESCALATION_ENABLED`
is a disabled-by-default stub flag for a future 2x2 tiled-inference
escalation pass (`maybeRunTiledEscalation()`) - it's an unwired hook, not
an implementation; don't flip it until tiled inference is actually built
there.

## 6. Self-commitment: requiring the account owner's approval before any real change takes effect

This app is deliberately hard to loosen from *inside* itself (no in-app
off-switch for incognito detection, no way to disable the accessibility
watchdog from Settings) - but none of that stops someone from just asking
Claude Code (or editing the Kotlin directly) to loosen a threshold and
push a new build. The gap is closed at the CI/release level instead:
nothing reaches the real `latest` release, the real deployed
Worker, or the real remote D1 database, without the account owner
(`yl1nbjaww6741` - the real GitHub account, confirmed via this repo's own
collaborator list, `role_name: admin`) actually approving it.

**First attempt (superseded)**: `.github/CODEOWNERS` + classic branch
protection (Settings > Branches, "Require a pull request before merging"
+ "Require review from Code Owners"). This still exists in the repo, but
**branch protection enforcement on a private repo needs a paid GitHub
plan** - it showed as configured but not actually enforced on the free
tier. `.github/CODEOWNERS` is left in place (harmless, currently inert) in
case this repo ever goes to a paid plan or public, at which point it
starts enforcing automatically with no further changes needed. Also fixed
in place, found while widening this to the whole repo: the file had
`@yl1nbajww6741` (transposed letters) the entire time, not the real
`@yl1nbjaww6741` - confirmed against the real collaborator list, not
assumed. Meant that even if branch protection *had* been enforced, "Require
review from Code Owners" would have resolved to no one at all, silently.
Corrected, and widened from four files under `app/src/main/kotlin/.../detect,service`
to the whole repo (`* @yl1nbjaww6741`) - still inert today for the same
paid-plan reason, but now at least accurate if that ever changes.

**What's actually live**: `build.yml` is split into two jobs. `build`
always runs immediately on every push to `main` - compiles the APK, no
gate, so there's a fast pass/fail signal same as before. `publish`
(the job that actually creates/updates the `latest` release) targets
a GitHub *environment* named `release` with a required reviewer - this is
a deployment protection rule, a different feature from branch protection,
and is not gated behind a paid plan the way branch protection is on
private repos. `publish` rebuilds from scratch rather than receiving
`build`'s output via `actions/upload-artifact` - an early version tried
that hand-off and it hit the same account-wide Actions artifact storage
quota failure this project had already worked around once for the
release download itself, so the workflow now avoids touching that quota
anywhere. The Gradle cache (already configured) makes the second build
cheap. The `publish` job pauses in the Actions run's own UI until the
named reviewer clicks approve; nothing about pushing to `main` itself
is blocked, but the push alone doesn't produce a usable build - only an
approved `publish` job does.

_Update 2026-12: the APK `publish` job now targets its own environment,
`android-release` (same required reviewer, deployment restricted to the
default branch), because it holds the release signing key - see "Release
signing" near the top. It builds from the default branch, not `main`._

**Extended to every other consequential workflow, same mechanism, same
reviewer, no new setup needed**: the APK isn't the only thing a push to
this repo can make real. `deploy-worker.yml`'s `deploy` job pushes
arbitrary code straight to the real, live Cloudflare Worker
(`panel.lukep009.download`) - bypassing the password gate/ratchet
entirely, since deploy access has always implied that. `apply-d1-migration.yml`'s
`migrate` job runs arbitrary SQL against the real remote D1 database. Both
were, until now, entirely ungated - a push (or a tag push) was enough on
its own, no approval anywhere. Both are now split the same way `build.yml`
already was: an ungated job first (`typecheck` / `resolve`) giving a fast
pass/fail signal with no side effects, then a gated job
(`deploy` / `migrate`) that targets the *same* `release` Environment and
reviewer already set up for the APK below - reused, not duplicated, since
it's the identical "a human approves before this becomes live" property
either way. No new environment, no new one-time setup - approving any of
the three now goes through the exact same Actions-tab prompt to the same
person.

**Still not covered, and can't be without a paid plan**: a plain commit to
`main` that isn't code any of these three workflows acts on - a doc
change, a comment, anything that doesn't trigger a deploy/publish/migrate
job - lands with no approval at all, same as it always has. That's the
real, honest limit of an Environment-based gate: it protects specific
*jobs*, not the git history itself. Getting actual "no commit reaches
`main` without review" would need the paid-plan branch protection this
section already found doesn't work here today.

**One-time setup, via github.com** (no API/CLI covers this - repo
environments aren't exposed by the GitHub MCP tools this project's
sessions have access to):

1. **Settings > Environments > New environment**, name it exactly
   `release` (must match `environment: release` in `build.yml`).
2. Under **"Deployment protection rules"**, enable **"Required
   reviewers"** and add the trusted second person.
3. Save.

**What changes day to day**: a push to `main` still lands immediately (no
PR step, unlike the superseded approach above) and the `build` job runs
right away, but the workflow run sits at `publish` marked "Waiting" until
the reviewer opens that run in the Actions tab and approves it - GitHub
notifies them the same way it would for any requested review, subject to
their own notification settings actually being on. Only after that
approval does the APK actually land on the `latest` release URL
people download from.

_Live test (2026-07-17): confirming the required-reviewer gate holds after re-save._

## ColorOS / OPPO Find X9 Pro notes

See [`docs/COLOROS.md`](docs/COLOROS.md) for battery-optimization exemption,
Super Power Saving mode, and rebind guidance specific to this device.
