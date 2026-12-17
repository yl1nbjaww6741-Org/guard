package com.contentguard.app.scope

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import com.contentguard.app.detect.KeywordBlocklist
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * SharedPreferences on purpose, not DataStore: after the first (async,
 * one-time) XML parse, every read is a synchronous in-memory map lookup,
 * which is what we need on the accessibility-event hot path. DataStore's
 * Flow-based API would force us to cache values ourselves anyway.
 */
class PrefsRepository(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var mode: ScopeMode
        get() {
            val raw = prefs.getString(KEY_MODE, null) ?: return ScopeMode.MONITOR_ALL_EXCEPT_WHITELIST
            return runCatching { ScopeMode.valueOf(raw) }.getOrDefault(ScopeMode.MONITOR_ALL_EXCEPT_WHITELIST)
        }
        set(value) {
            prefs.edit().putString(KEY_MODE, value.name).apply()
        }

    var nsfwThreshold: Float
        get() = prefs.getFloat(KEY_THRESHOLD, DEFAULT_THRESHOLD)
        set(value) {
            prefs.edit().putFloat(KEY_THRESHOLD, value.coerceIn(0f, 1f)).apply()
        }

    var dismissOnBlock: Boolean
        get() = prefs.getBoolean(KEY_DISMISS_ON_BLOCK, false)
        set(value) {
            prefs.edit().putBoolean(KEY_DISMISS_ON_BLOCK, value).apply()
        }

    /**
     * Minimum time between screenshots while a monitored app is open -
     * previously ScreenCapturer's own hardcoded THROTTLE_FLOOR_MS, now
     * user-tunable from Settings since it's a real latency-vs-battery trade
     * (see SETUP.md's "Tuned for detection speed over battery" / "Doubled
     * back up for battery" history) rather than a one-size-fits-all value.
     */
    var captureThrottleMs: Long
        get() = prefs.getLong(KEY_CAPTURE_THROTTLE_MS, DEFAULT_CAPTURE_THROTTLE_MS)
        set(value) {
            prefs.edit().putLong(KEY_CAPTURE_THROTTLE_MS, value.coerceIn(MIN_CAPTURE_THROTTLE_MS, MAX_CAPTURE_THROTTLE_MS)).apply()
        }

    /**
     * Kept in lockstep with [captureThrottleMs] rather than independently
     * configurable - it only ever needs to stay a little above the capture
     * throttle floor (see ContentGuardService.recheckStaticContent's doc
     * comment), or the periodic backstop would just spend ticks getting
     * throttled away for no benefit. A second slider for this specifically
     * would let the user create that exact bad configuration for no gain.
     */
    val staticRecheckIntervalMs: Long
        get() = captureThrottleMs + STATIC_RECHECK_MARGIN_MS

    /**
     * Floor between gate-4/4b accessibility-tree walks when no capture will
     * run - see ContentGuardService.processFrame's pre-scan gate. Applies in
     * every monitored app, not just browsers: gate 4b's explicit-keyword
     * matching runs everywhere, so the walk that feeds it needs pacing
     * everywhere too.
     *
     * Independently user-tunable, not derived from [captureThrottleMs] the
     * way it originally was. That derivation clamped this to a 300-500ms
     * range regardless of where the capture-cadence slider sat, on the
     * reasoning that gate 4/4b exist to catch something *typed* within half
     * a second. Once gate 4b moved to matching rendered on-screen text
     * instead of live keystrokes (see KeywordBlocklist's doc comment),
     * that half-second target stopped applying here - on-screen content
     * doesn't disappear the instant it renders the way a keystroke's
     * urgency does, so this can run far less often without meaningfully
     * hurting detection, in exchange for real battery savings: this walk
     * is hundreds of binder calls into the foreground app across up to 400
     * nodes, and real on-device logs showed roughly seven of them per
     * successful capture while scrolling Chrome at the old 300ms floor.
     * Default of [DEFAULT_TEXT_SCAN_MS] (3s) reflects that - a deliberately
     * more relaxed starting point than the capture-cadence default, not
     * just the old derived floor's ceiling. See RulesTab's "Text scan
     * interval" slider - lower is stricter (weakening move, password-gated
     * to raise), same convention as [captureThrottleMs].
     *
     * Shared with gate 4's *content*-based incognito fallback
     * (IncognitoDetector.matchingContentKeyword against the same walk's
     * visibleText, since they're the same walk) - raising this slider also
     * paces that fallback more loosely. Gate 4's primary detection (the
     * window-title check in onAccessibilityEvent) is a plain string match
     * on the title, not this walk, so it stays instant regardless of where
     * this slider sits; only the fallback that catches what the title check
     * misses gets slower.
     */
    var textScanIntervalMs: Long
        get() = prefs.getLong(KEY_TEXT_SCAN_INTERVAL_MS, DEFAULT_TEXT_SCAN_MS)
        set(value) {
            prefs.edit().putLong(KEY_TEXT_SCAN_INTERVAL_MS, value.coerceIn(MIN_TEXT_SCAN_MS, MAX_TEXT_SCAN_MS)).apply()
        }

    /**
     * Whether gate 5b blocks an app that has turned off screenshots/screen
     * capture for its own window (FLAG_SECURE), in *every* monitored app rather
     * than only in browsers. On by default - fail closed.
     *
     * The bypass this exists to close: gate 5b was browser-scoped, so any app
     * with its own "block screenshots" setting could turn it on and become
     * invisible to gates 5/6/7 while nothing looked for the blackout - the
     * capture succeeds, comes back flat black, the skin prefilter finds no
     * skin, and the cascade exits clean. Private browsing was covered; the
     * identical move in any other app was not.
     *
     * Turning this *off* is a weakening move (see
     * [PendingWeakenAction.SetBlockSecureWindowsEverywhere]) - password-gated,
     * and deferred like any other when delay-before-unlock is on. It exists at
     * all because the false-positive direction here is real and lands on apps
     * the user may genuinely need: banking, payment and password-manager apps
     * set the same flag legitimately. The narrower fix for those is to
     * whitelist the individual app (Apps tab), which is also why this isn't
     * left as a free toggle.
     *
     * Has no effect on API 30-33, where the platform can't be asked to confirm
     * FLAG_SECURE directly (takeScreenshotOfWindow is API 34+) - see
     * ContentGuardService.secureWindowChecksApply for why the app-wide
     * extension is tied to that confirmation rather than running on the pixel
     * heuristic alone.
     */
    var blockSecureWindowsEverywhere: Boolean
        get() = prefs.getBoolean(KEY_BLOCK_SECURE_WINDOWS_EVERYWHERE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_BLOCK_SECURE_WINDOWS_EVERYWHERE, value).apply()
        }

    /**
     * FrameDiffGate's own on/off switch - off by default, preserving
     * today's "gate 7 always runs" behavior until explicitly opted into.
     * See FrameDiffGate's class doc for the asymmetric skip design.
     */
    var frameDiffGateEnabled: Boolean
        get() = prefs.getBoolean(KEY_FRAME_DIFF_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_FRAME_DIFF_ENABLED, value).apply()
        }

    /** Max dHash Hamming distance (0-64 bits) for two frames to count as "the same picture." */
    var frameDiffHammingThreshold: Int
        get() = prefs.getInt(KEY_FRAME_DIFF_HAMMING, DEFAULT_FRAME_DIFF_HAMMING)
        set(value) {
            prefs.edit().putInt(KEY_FRAME_DIFF_HAMMING, value.coerceIn(0, 64)).apply()
        }

    /** Forced-refresh ceiling (count side): a cached BLOCKED verdict can only ride this many consecutive skips before a real inference runs again regardless of similarity. */
    var frameDiffMaxSkipCount: Int
        get() = prefs.getInt(KEY_FRAME_DIFF_MAX_SKIP_COUNT, DEFAULT_FRAME_DIFF_MAX_SKIP_COUNT)
        set(value) {
            prefs.edit().putInt(KEY_FRAME_DIFF_MAX_SKIP_COUNT, value.coerceIn(1, 100)).apply()
        }

    /** Forced-refresh ceiling (time side): ...or this many milliseconds since the last real inference, whichever comes first. */
    var frameDiffMaxSkipAgeMs: Long
        get() = prefs.getLong(KEY_FRAME_DIFF_MAX_SKIP_AGE_MS, DEFAULT_FRAME_DIFF_MAX_SKIP_AGE_MS)
        set(value) {
            prefs.edit().putLong(KEY_FRAME_DIFF_MAX_SKIP_AGE_MS, value.coerceIn(1000L, 120_000L)).apply()
        }

    // The defensive .toSet() copy (required - mutating the set instance
    // SharedPreferences hands back is documented undefined behavior) is
    // cached rather than re-made per call: getWhitelist/getMonitoredSet run
    // on every accessibility event via AppScopePolicy.shouldMonitor, and
    // getExplicitKeywords on every processed browser frame, so a fresh
    // HashSet copy each time was constant allocation churn on the hottest
    // paths. All writes in this single-process app flow through the
    // mutators below, each of which resets its cache.

    fun getWhitelist(): Set<String> =
        cachedWhitelist ?: (prefs.getStringSet(KEY_WHITELIST, null)?.toSet() ?: emptySet()).also { cachedWhitelist = it }

    /**
     * Packages the user has explicitly switched monitoring ON for from the
     * Apps tab while in MONITOR_ALL_EXCEPT_WHITELIST mode.
     *
     * Under that mode "monitored" is normally just the absence of a
     * whitelist entry, which carries no way to tell "never touched this
     * app" apart from "deliberately turned this app's monitoring on" - and
     * AppScopePolicy has one default-off carve-out (launcher/HOME-handler
     * packages, excluded so dwelling on the home screen doesn't run the
     * whole cascade every recheck tick) that the first of those should win
     * over and the second must not. Without this set, un-whitelisting a
     * package that also happens to register a HOME activity did nothing
     * observable: the Apps tab showed the toggle on, and gate 1 went on
     * exiting at GATE1_WHITELIST forever, so the app was never captured.
     *
     * Only [setWhitelisted] - the per-app toggle - records an override.
     * [setWhitelistedBulk]'s "Monitor all" deliberately doesn't (a category
     * sweep isn't a considered choice about the home screen specifically,
     * and silently re-enabling launcher monitoring for everyone who taps it
     * would undo that carve-out's whole point), though bulk-allowing does
     * clear overrides, so "Allow all" still fully un-monitors what it
     * covers. Mirrors MONITOR_ONLY_LISTED, where an explicit launcher entry
     * has always been respected.
     */
    fun getMonitorOverrides(): Set<String> =
        cachedMonitorOverrides
            ?: (prefs.getStringSet(KEY_MONITOR_OVERRIDES, null)?.toSet() ?: emptySet())
                .also { cachedMonitorOverrides = it }

    fun setWhitelisted(packageName: String, whitelisted: Boolean) {
        val next = getWhitelist().toMutableSet()
        if (whitelisted) next.add(packageName) else next.remove(packageName)
        // Turning monitoring on for one app is the explicit choice
        // getMonitorOverrides exists to record; turning it back off retracts
        // it, so re-whitelisting a launcher restores the default carve-out
        // rather than leaving a stale override behind for the next time it's
        // un-whitelisted.
        val nextOverrides = getMonitorOverrides().toMutableSet()
        if (whitelisted) nextOverrides.remove(packageName) else nextOverrides.add(packageName)
        prefs.edit()
            .putStringSet(KEY_WHITELIST, next)
            .putStringSet(KEY_MONITOR_OVERRIDES, nextOverrides)
            .apply()
        cachedWhitelist = null
        cachedMonitorOverrides = null
    }

    /** Same as [setWhitelisted] but one prefs write for the whole batch - the Apps tab's per-category bulk on/off. */
    fun setWhitelistedBulk(packageNames: Collection<String>, whitelisted: Boolean) {
        val next = getWhitelist().toMutableSet()
        if (whitelisted) next.addAll(packageNames) else next.removeAll(packageNames.toSet())
        val editor = prefs.edit().putStringSet(KEY_WHITELIST, next)
        // Asymmetric on purpose - see getMonitorOverrides. "Allow all"
        // clears any override it covers (so a previously overridden launcher
        // really does stop being monitored), "Monitor all" adds none.
        if (whitelisted) {
            val nextOverrides = getMonitorOverrides().toMutableSet()
            if (nextOverrides.removeAll(packageNames.toSet())) {
                editor.putStringSet(KEY_MONITOR_OVERRIDES, nextOverrides)
                cachedMonitorOverrides = null
            }
        }
        editor.apply()
        cachedWhitelist = null
    }

    /**
     * Flattened accessibility-service component names (same string form as
     * Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES itself) that
     * AccessibilityWatchdogService should restore alongside its own -
     * e.g. a separate screen-time app's accessibility service, so it
     * survives the same "hide apps"-style stripping ContentGuardService
     * defends itself against. Empty by default: this only ever protects a
     * service the user has explicitly opted into from SecurityTab, and
     * only one already enabled in system Accessibility settings at the
     * time they do so.
     */
    fun getExtraProtectedServices(): Set<String> =
        cachedExtraProtectedServices
            ?: (prefs.getStringSet(KEY_EXTRA_PROTECTED_SERVICES, null)?.toSet() ?: emptySet())
                .also { cachedExtraProtectedServices = it }

    fun setServiceProtected(component: String, protected: Boolean) {
        val next = getExtraProtectedServices().toMutableSet()
        if (protected) next.add(component) else next.remove(component)
        prefs.edit().putStringSet(KEY_EXTRA_PROTECTED_SERVICES, next).apply()
        cachedExtraProtectedServices = null
    }

    /**
     * Whole apps (package names) that need the password - plus, when
     * delay-before-unlock is on, its cooldown - before they can be used at
     * all; ContentGuardService's GATE_APP_GUARD. Meant for another blocker
     * app's own settings, so its protections can't be switched off on
     * impulse. Adding one is hardening (free); removing one is a weakening
     * move and goes through [PendingWeakenAction.SetAppPasswordGuarded].
     */
    fun getPasswordGuardedApps(): Set<String> =
        prefs.getStringSet(KEY_PASSWORD_GUARDED_APPS, null)?.toSet() ?: emptySet()

    fun setAppPasswordGuarded(packageName: String, guarded: Boolean) {
        val next = getPasswordGuardedApps().toMutableSet()
        if (guarded) next.add(packageName) else next.remove(packageName)
        val editor = prefs.edit().putStringSet(KEY_PASSWORD_GUARDED_APPS, next)
        if (!guarded) editor.remove(appGuardCooldownKey(packageName))
        editor.apply()
    }

    /**
     * Per-app counterpart of [settingsGuardCooldownEligibleAtMillis] for
     * [getPasswordGuardedApps] - persisted for the same reason (a restart
     * mustn't skip the wait), and per package so unlocking one guarded app
     * never opens another. 0 means no cooldown is running.
     */
    fun getAppGuardCooldownEligibleAtMillis(packageName: String): Long =
        prefs.getLong(appGuardCooldownKey(packageName), 0L)

    fun setAppGuardCooldownEligibleAtMillis(packageName: String, eligibleAt: Long) {
        prefs.edit().putLong(appGuardCooldownKey(packageName), eligibleAt).apply()
    }

    fun clearAppGuardCooldown(packageName: String) {
        prefs.edit().remove(appGuardCooldownKey(packageName)).apply()
    }

    private fun appGuardCooldownKey(packageName: String) = "app_guard_cooldown_eligible_at_$packageName"

    fun getMonitoredSet(): Set<String> =
        cachedMonitored ?: (prefs.getStringSet(KEY_MONITORED, null)?.toSet() ?: emptySet()).also { cachedMonitored = it }

    fun setMonitored(packageName: String, monitored: Boolean) {
        val next = getMonitoredSet().toMutableSet()
        if (monitored) next.add(packageName) else next.remove(packageName)
        prefs.edit().putStringSet(KEY_MONITORED, next).apply()
        cachedMonitored = null
    }

    /** Same as [setMonitored] but one prefs write for the whole batch - the Apps tab's per-category bulk on/off. */
    fun setMonitoredBulk(packageNames: Collection<String>, monitored: Boolean) {
        val next = getMonitoredSet().toMutableSet()
        if (monitored) next.addAll(packageNames) else next.removeAll(packageNames.toSet())
        prefs.edit().putStringSet(KEY_MONITORED, next).apply()
        cachedMonitored = null
    }

    /**
     * Gate 4b's active keyword set - starts from [KeywordBlocklist.EXPLICIT_KEYWORDS]
     * (the built-in default) until the user customizes it via Settings, at
     * which point the stored set becomes authoritative rather than layered
     * on top of the default. Editable the same way threshold/lockout/
     * whitelist already are - password-gated Settings, not a dedicated
     * on/off switch (see IncognitoDetector/KeywordBlocklist doc comments
     * for why this feature itself has no such switch).
     */
    fun getExplicitKeywords(): Set<String> =
        cachedExplicitKeywords
            ?: (prefs.getStringSet(KEY_EXPLICIT_KEYWORDS, null)?.toSet() ?: KeywordBlocklist.EXPLICIT_KEYWORDS)
                .also { cachedExplicitKeywords = it }

    fun setExplicitKeywords(keywords: Set<String>) {
        val normalized = keywords.map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
        prefs.edit().putStringSet(KEY_EXPLICIT_KEYWORDS, normalized).apply()
        cachedExplicitKeywords = null
    }

    fun addExplicitKeyword(keyword: String) {
        setExplicitKeywords(getExplicitKeywords() + keyword)
    }

    fun removeExplicitKeyword(keyword: String) {
        setExplicitKeywords(getExplicitKeywords() - keyword)
    }

    /** Reverts to the built-in default list by clearing the stored override entirely. */
    fun resetExplicitKeywordsToDefault() {
        prefs.edit().remove(KEY_EXPLICIT_KEYWORDS).apply()
        cachedExplicitKeywords = null
    }

    fun explicitKeywordsAreCustomized(): Boolean = prefs.contains(KEY_EXPLICIT_KEYWORDS)

    /**
     * Not real battery-percentage accounting - Android doesn't expose that
     * to third-party apps, only the OS's own battery stats (Settings >
     * Battery, or `adb shell dumpsys batterystats`) have that. This is a
     * proxy: counts of the operations that actually cost real battery, so
     * relative load is visible without pretending to be a number this app
     * can't actually measure. See ActivityTab's "Activity since last reset"
     * card.
     *
     * [nodeWalkCount] (an accessibility-tree walk - NodeInspector.scan())
     * is tracked separately from, and is far cheaper than, screenshot
     * capture and classifier inference - no bitmap, no native ONNX call,
     * just binder calls into the foreground app across up to 400 nodes.
     * Added specifically because gate 4b (KeywordBlocklist) now runs this
     * walk in every monitored app, not just browsers, at a fixed 300-500ms
     * pace independent of whether a capture happens - a real, if smaller,
     * battery cost that [screenshotCount]/[inferenceCount] alone can't show
     * at all, since neither of those changed. Without this counter, that
     * cost would be invisible to this screen even though it's the whole
     * reason this field exists.
     */
    data class UsageStats(
        val screenshotCount: Int,
        val inferenceCount: Int,
        val totalInferenceMs: Long,
        val blockCount: Int,
        val nodeWalkCount: Int,
        val sinceMillis: Long,
    ) {
        val avgInferenceMs: Double get() = if (inferenceCount == 0) 0.0 else totalInferenceMs.toDouble() / inferenceCount
    }

    /**
     * Off by default: routine gate-exit logging (GATE1/GATE2/GATE5/GATE6/
     * GATE7/GATE_NO_ROOT/GATE3 - the ones that fire on nearly every frame
     * with nothing to report) costs a DebugLogBuffer write - timestamp
     * formatting plus a synchronized deque insert - every single time,
     * regardless of whether anyone's watching the Debug log. Meaningful
     * events (blocks, incognito/keyword detection, lockouts, the Settings
     * guard) always log regardless of this flag, since those are rare and
     * worth keeping visible unconditionally. Turn this on only while
     * actively diagnosing something - same Debug log card in the Activity
     * tab, just opt-in for the noisy part.
     */
    var verboseLogging: Boolean
        get() = prefs.getBoolean(KEY_VERBOSE_LOGGING, false)
        set(value) {
            prefs.edit().putBoolean(KEY_VERBOSE_LOGGING, value).apply()
        }

    /**
     * Proof of life for ContentGuardService's live accessibility binding,
     * stamped by its own heartbeat loop every HEARTBEAT_INTERVAL_MS - see
     * ContentGuardService.heartbeatLoop. Exists because
     * `enabled_accessibility_services` (what AccessibilityWatchdogService's
     * ContentObserver watches) only tells you the service is *supposed* to
     * be bound, not that it actually still is - real-device testing found a
     * case where the setting stayed correct the entire time the live
     * binding was dead (most likely the whole process having been killed
     * by the OS/OEM without the accessibility subsystem cleanly deregistering
     * it first), which left the ContentObserver with nothing to react to and
     * the cascade silently dead until a full reboot. A stale heartbeat is
     * what lets AccessibilityWatchdogService notice that case too and force
     * a rebind even when nothing is actually missing from the enabled list -
     * see its checkHeartbeatAndKick.
     */
    var lastHeartbeatAtMillis: Long
        get() = prefs.getLong(KEY_LAST_HEARTBEAT_AT, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_HEARTBEAT_AT, value).apply()
        }

    /** Includes the not-yet-flushed in-memory deltas, so same-process readers (the Home/Activity tabs) always see current totals. */
    fun getUsageStats(): UsageStats = UsageStats(
        screenshotCount = prefs.getInt(KEY_SCREENSHOT_COUNT, 0) + pendingScreenshotCount.get(),
        inferenceCount = prefs.getInt(KEY_INFERENCE_COUNT, 0) + pendingInferenceCount.get(),
        totalInferenceMs = prefs.getLong(KEY_TOTAL_INFERENCE_MS, 0L) + pendingInferenceMs.get(),
        blockCount = prefs.getInt(KEY_BLOCK_COUNT, 0) + pendingBlockCount.get(),
        nodeWalkCount = prefs.getInt(KEY_NODE_WALK_COUNT, 0) + pendingNodeWalkCount.get(),
        sinceMillis = prefs.getLong(KEY_STATS_SINCE, 0L),
    )

    // recordScreenshot/recordInference/recordNodeWalk fire once per capture/
    // walk cycle (every ~captureThrottleMs for a capture, every
    // ~textScanIntervalMs for a walk, while a monitored app is on screen) -
    // the hottest sustained write path in the app. Each SharedPreferences
    // apply() rewrites the ENTIRE prefs XML (whitelist, keywords, pending
    // unlocks and all) to flash, so writing per event meant two full-file
    // disk writes every couple of seconds for as long as the user scrolled.
    // Counters now accumulate in process-wide atomics and flush at most once
    // per STATS_FLUSH_INTERVAL_MS (plus on screen-off and service destroy -
    // see ContentGuardService). Worst case on process death is losing the
    // last interval's counts of a diagnostic proxy, which DebugLogBuffer
    // already accepts for the same reason.

    fun recordScreenshot() {
        pendingScreenshotCount.incrementAndGet()
        maybeFlushUsageStats()
    }

    fun recordInference(latencyMs: Long) {
        pendingInferenceCount.incrementAndGet()
        pendingInferenceMs.addAndGet(latencyMs)
        maybeFlushUsageStats()
    }

    /**
     * One per completed NodeInspector.scan() (a walk of the accessibility
     * tree) - see [UsageStats.nodeWalkCount]'s doc comment for why this
     * exists as its own counter rather than being folded into
     * [screenshotCount]/[inferenceCount].
     */
    fun recordNodeWalk() {
        pendingNodeWalkCount.incrementAndGet()
        maybeFlushUsageStats()
    }

    fun recordBlock() {
        pendingBlockCount.incrementAndGet()
        // Blocks are rare and meaningful - flush immediately rather than
        // risk losing one to a process death within the batching window.
        flushUsageStats()
    }

    private fun maybeFlushUsageStats() {
        if (SystemClock.elapsedRealtime() - lastStatsFlushAt < STATS_FLUSH_INTERVAL_MS) return
        flushUsageStats()
    }

    /** Persists any accumulated counter deltas now. Safe to call from any thread; no-op when nothing is pending. */
    fun flushUsageStats() {
        lastStatsFlushAt = SystemClock.elapsedRealtime()
        val screenshots = pendingScreenshotCount.getAndSet(0)
        val inferences = pendingInferenceCount.getAndSet(0)
        val inferenceMs = pendingInferenceMs.getAndSet(0L)
        val blocks = pendingBlockCount.getAndSet(0)
        val nodeWalks = pendingNodeWalkCount.getAndSet(0)
        if (screenshots == 0 && inferences == 0 && inferenceMs == 0L && blocks == 0 && nodeWalks == 0) return
        prefs.edit()
            .putInt(KEY_SCREENSHOT_COUNT, prefs.getInt(KEY_SCREENSHOT_COUNT, 0) + screenshots)
            .putInt(KEY_INFERENCE_COUNT, prefs.getInt(KEY_INFERENCE_COUNT, 0) + inferences)
            .putLong(KEY_TOTAL_INFERENCE_MS, prefs.getLong(KEY_TOTAL_INFERENCE_MS, 0L) + inferenceMs)
            .putInt(KEY_BLOCK_COUNT, prefs.getInt(KEY_BLOCK_COUNT, 0) + blocks)
            .putInt(KEY_NODE_WALK_COUNT, prefs.getInt(KEY_NODE_WALK_COUNT, 0) + nodeWalks)
            .apply()
    }

    fun resetUsageStats() {
        pendingScreenshotCount.set(0)
        pendingInferenceCount.set(0)
        pendingInferenceMs.set(0L)
        pendingBlockCount.set(0)
        pendingNodeWalkCount.set(0)
        prefs.edit()
            .putInt(KEY_SCREENSHOT_COUNT, 0)
            .putInt(KEY_INFERENCE_COUNT, 0)
            .putLong(KEY_TOTAL_INFERENCE_MS, 0L)
            .putInt(KEY_BLOCK_COUNT, 0)
            .putInt(KEY_NODE_WALK_COUNT, 0)
            .putLong(KEY_STATS_SINCE, System.currentTimeMillis())
            .apply()
    }

    var lockoutDurationMinutes: Int
        get() = prefs.getInt(KEY_LOCKOUT_DURATION_MIN, DEFAULT_LOCKOUT_MINUTES)
        set(value) {
            prefs.edit().putInt(KEY_LOCKOUT_DURATION_MIN, value.coerceIn(1, 60)).apply()
        }

    // Adjustable so testing doesn't keep tripping a real lockout after a
    // couple of blocks - raise it for a longer test session, not a
    // permanent behavior change.
    var strikesToLockout: Int
        get() = prefs.getInt(KEY_STRIKES_TO_LOCKOUT, DEFAULT_STRIKES_TO_LOCKOUT)
        set(value) {
            prefs.edit().putInt(KEY_STRIKES_TO_LOCKOUT, value.coerceIn(1, 20)).apply()
        }

    /**
     * Records an explicit-content detection for [packageName] and, once
     * [strikesToLockout] such strikes land within a rolling 15-minute
     * window, locks that single app out for [lockoutDurationMinutes].
     * Returns true exactly when this call was the one that triggered the
     * lockout, so the caller can log it distinctly from an ordinary strike.
     */
    fun recordExplicitStrike(packageName: String): Boolean {
        val now = System.currentTimeMillis()
        val key = strikeKey(packageName)
        val recentStrikes = (prefs.getStringSet(key, null) ?: emptySet())
            .mapNotNull { it.toLongOrNull() }
            .filter { now - it < STRIKE_WINDOW_MS }
            .toMutableList()
        recentStrikes.add(now)

        if (recentStrikes.size >= strikesToLockout) {
            prefs.edit()
                .remove(key)
                .putLong(lockoutKey(packageName), now + lockoutDurationMinutes * 60_000L)
                .apply()
            return true
        }
        prefs.edit().putStringSet(key, recentStrikes.map { it.toString() }.toSet()).apply()
        return false
    }

    fun isLockedOut(packageName: String): Boolean = getLockoutUntil(packageName) > System.currentTimeMillis()

    fun getLockoutUntil(packageName: String): Long = prefs.getLong(lockoutKey(packageName), 0L)

    /** Package name -> lockout-expiry millis, for currently locked-out apps only. Debug/Settings display use. */
    fun getActiveLockouts(): Map<String, Long> {
        val now = System.currentTimeMillis()
        return prefs.all
            .mapNotNull { (key, value) ->
                if (!key.startsWith(KEY_LOCKOUT_PREFIX) || value !is Long) return@mapNotNull null
                if (value <= now) return@mapNotNull null
                key.removePrefix(KEY_LOCKOUT_PREFIX) to value
            }
            .toMap()
    }

    private fun strikeKey(packageName: String) = "$KEY_STRIKES_PREFIX$packageName"
    private fun lockoutKey(packageName: String) = "$KEY_LOCKOUT_PREFIX$packageName"

    /**
     * Gates ContentGuard's own Settings screen and (see ContentGuardService)
     * the system "Device admin apps" screen - without the latter, deactivating
     * device admin would undo the force-stop/uninstall protection with zero
     * friction. Stored as a salted SHA-256 hash, never the raw password.
     */
    fun hasPassword(): Boolean = prefs.contains(KEY_PASSWORD_HASH)

    fun setPassword(raw: String) {
        prefs.edit().putString(KEY_PASSWORD_HASH, hash(raw)).apply()
    }

    fun verifyPassword(raw: String): Boolean {
        val stored = prefs.getString(KEY_PASSWORD_HASH, null) ?: return false
        return stored == hash(raw)
    }

    private fun hash(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest((PASSWORD_SALT + raw).toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Anti-impulse cooldown: when on, a correct password doesn't weaken
     * protection immediately - see [PendingWeakenAction] and
     * [applyEligiblePendingWeakenActions]. Off by default, preserving
     * today's instant-apply-on-correct-password behavior exactly.
     */
    var delayBeforeUnlockEnabled: Boolean
        get() = prefs.getBoolean(KEY_DELAY_BEFORE_UNLOCK_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_DELAY_BEFORE_UNLOCK_ENABLED, value).apply()
        }

    /** One of the preset delay options (minutes) - see SecurityTab's picker. */
    var delayBeforeUnlockMinutes: Int
        get() = prefs.getInt(KEY_DELAY_BEFORE_UNLOCK_MINUTES, DEFAULT_DELAY_BEFORE_UNLOCK_MINUTES)
        set(value) {
            prefs.edit().putInt(KEY_DELAY_BEFORE_UNLOCK_MINUTES, value).apply()
        }

    /**
     * Anti-impulse cooldown for the OS-level guarded screens - Device admin
     * apps and the ColorOS per-app battery page with its own Force-stop
     * button (see ContentGuardService's GATE_SETTINGS_GUARD; Accessibility
     * settings deliberately isn't one of these any more - the watchdog
     * undoes any change there instantly regardless, so gating it bought
     * nothing). Deliberately separate from [PendingWeakenAction]:
     * there's no in-app setting to defer here, since the actual weakening
     * (deactivating accessibility/admin, tapping Force stop) happens
     * entirely on that external OS screen, outside this app's control, the
     * moment it becomes reachable. So this defers *reaching the screen*
     * itself - a correct password starts the cooldown; ContentGuardService
     * only actually grants access once it elapses. 0 means no cooldown is
     * running. Persisted (not just an in-memory flag) specifically because
     * force-stopping the app or rebooting must not let someone skip the
     * wait by restarting the process partway through it.
     */
    var settingsGuardCooldownEligibleAtMillis: Long
        get() = prefs.getLong(KEY_SETTINGS_GUARD_COOLDOWN_ELIGIBLE_AT, 0L)
        set(value) {
            prefs.edit().putLong(KEY_SETTINGS_GUARD_COOLDOWN_ELIGIBLE_AT, value).apply()
        }

    fun clearSettingsGuardCooldown() {
        prefs.edit().remove(KEY_SETTINGS_GUARD_COOLDOWN_ELIGIBLE_AT).apply()
    }

    /**
     * Same idea as [settingsGuardCooldownEligibleAtMillis], but for the
     * system per-app "Storage usage" page (Settings > Apps > ContentGuard >
     * Storage, with its Clear cache / Clear data buttons) - see
     * ContentGuardService's GATE_STORAGE_GUARD. Kept as its own value rather
     * than sharing the settings-guard one because this screen's delay is a
     * fixed [STORAGE_GUARD_DELAY_MS] (24h) regardless of
     * [delayBeforeUnlockEnabled]/[delayBeforeUnlockMinutes]: a shorter
     * cooldown started on App info must never also unlock this page.
     * Persisted for the same reason - restarting the process mustn't skip
     * the wait. 0 means no cooldown is running.
     */
    var storageGuardCooldownEligibleAtMillis: Long
        get() = prefs.getLong(KEY_STORAGE_GUARD_COOLDOWN_ELIGIBLE_AT, 0L)
        set(value) {
            prefs.edit().putLong(KEY_STORAGE_GUARD_COOLDOWN_ELIGIBLE_AT, value).apply()
        }

    fun clearStorageGuardCooldown() {
        prefs.edit().remove(KEY_STORAGE_GUARD_COOLDOWN_ELIGIBLE_AT).apply()
    }

    /**
     * A weakening action whose password challenge has already been passed,
     * but which [delayBeforeUnlockEnabled] defers rather than applying
     * immediately. Deliberately a small, serializable descriptor - not the
     * raw Compose closure the UI call site actually built (see
     * ContentGuardApp.applyOrChallenge) - because this has to survive app
     * restart, force-stop, and reboot: a closure can't be written to
     * SharedPreferences and reconstructed by a cold process, but "which
     * setting, what value" can.
     *
     * [SetPasswordHash] stores the new password's hash, never the raw
     * password - computed once at challenge time via [hashPasswordForPending],
     * so no plaintext secret ever sits in persisted state even transiently.
     *
     * Deliberately excludes the two OS-navigation gates (opening the
     * accessibility/device-admin settings screens, gated via
     * CGGatedButton) - those launch an external screen rather than change
     * any of ContentGuard's own state, so there's nothing here to defer or
     * persist; they stay instant-on-password as before.
     *
     * Multiple of these can be queued concurrently, each on its own
     * eligible-at clock - adjusting setting A, then B, then C (each its
     * own password entry) queues all three independently rather than the
     * newest replacing the others. See [setPendingWeakenAction]/
     * [slotKey] for the one exception: a second request for the exact same
     * setting (not just the same action type) still replaces its own
     * earlier entry, since re-adjusting one thing again should reset that
     * one thing's timer, not create a duplicate.
     */
    sealed class PendingWeakenAction {
        data class SetThreshold(val value: Float) : PendingWeakenAction()
        data class SetCaptureThrottleMs(val value: Long) : PendingWeakenAction()
        data class SetTextScanIntervalMs(val value: Long) : PendingWeakenAction()
        data class RemoveKeyword(val keyword: String) : PendingWeakenAction()
        object ResetKeywordsToDefault : PendingWeakenAction()
        data class SetStrikesToLockout(val value: Int) : PendingWeakenAction()
        data class SetLockoutDurationMinutes(val value: Int) : PendingWeakenAction()
        data class SetWhitelisted(val packageName: String, val whitelisted: Boolean) : PendingWeakenAction()
        data class SetMonitored(val packageName: String, val monitored: Boolean) : PendingWeakenAction()

        // Apps tab's per-category "Allow all" bulk action - one password
        // challenge for the whole batch rather than one per app (which
        // would mean re-entering the password dozens of times for a
        // system-apps category). packageNames is whatever was visible in
        // that section at tap time (current search/filter included), not
        // necessarily every app in the category.
        data class SetWhitelistedBulk(val packageNames: List<String>, val whitelisted: Boolean) : PendingWeakenAction()
        data class SetMonitoredBulk(val packageNames: List<String>, val monitored: Boolean) : PendingWeakenAction()
        data class SetScopeMode(val mode: ScopeMode) : PendingWeakenAction()
        data class SetPasswordHash(val hash: String) : PendingWeakenAction()

        // These two exist so the cooldown can't be trivially bypassed by
        // just turning itself off first: disabling delay-before-unlock, or
        // shortening its delay, is itself the weakening move for this
        // feature (see SecurityTab's toggle/picker) and goes through the
        // exact same password + deferral path as everything else it
        // protects. Enabling it, or lengthening the delay, stays free/
        // instant, same asymmetry as every other setting in this file.
        data class SetDelayBeforeUnlockEnabled(val enabled: Boolean) : PendingWeakenAction()
        data class SetDelayBeforeUnlockMinutes(val minutes: Int) : PendingWeakenAction()

        // Turning persistence ON for another app's accessibility service is
        // hardening (free, no challenge - see SecurityTab); turning it back
        // OFF removes that protection, so it's the weakening move here,
        // same asymmetry as SetWhitelisted/SetMonitored.
        data class SetServiceProtected(val component: String, val protected: Boolean) : PendingWeakenAction()

        // Turning gate 5b's app-wide reach OFF stops blocking apps that hide
        // their own screen from the cascade, which is the exact bypass that
        // setting exists to close - so it's the weakening direction here.
        // Turning it back on is free/instant, same asymmetry as everything
        // above. See [blockSecureWindowsEverywhere].
        data class SetBlockSecureWindowsEverywhere(val enabled: Boolean) : PendingWeakenAction()

        // Removing an app from the password-protected list (guarded=false)
        // is the weakening direction; adding one is free. See
        // [getPasswordGuardedApps].
        data class SetAppPasswordGuarded(val packageName: String, val guarded: Boolean) : PendingWeakenAction()
    }

    /** A pending unlock as actually persisted: the action plus when it becomes eligible. */
    data class PendingUnlock(val action: PendingWeakenAction, val eligibleAtMillis: Long)

    /** Precomputes a password's hash for [PendingWeakenAction.SetPasswordHash] - the same hash [setPassword] would store, just without writing it yet. */
    fun hashPasswordForPending(raw: String): String = hash(raw)

    /**
     * Persists [action] as one of potentially several concurrently pending
     * unlocks - adjusting setting A, then B, then C (each its own password
     * entry) queues all three independently, each on its own eligible-at
     * clock, rather than the newest overwriting the others the way a
     * single slot used to. A second request for the *same* setting (matched
     * by [PendingWeakenAction.slotKey] - e.g. the same package for
     * SetWhitelisted, the same keyword for RemoveKeyword) still replaces its
     * own earlier entry with a fresh eligible-at, same as before - only
     * genuinely different settings coexist.
     */
    fun setPendingWeakenAction(action: PendingWeakenAction, eligibleAtMillis: Long) {
        val next = getPendingUnlocks().filterNot { it.action.slotKey() == action.slotKey() } + PendingUnlock(action, eligibleAtMillis)
        savePendingUnlocks(next)
    }

    /** Every pending unlock currently queued, oldest first. */
    fun getPendingUnlocks(): List<PendingUnlock> {
        val count = prefs.getInt(KEY_PENDING_COUNT, -1)
        if (count < 0) return migrateLegacySinglePendingUnlock()
        return (0 until count).mapNotNull { i ->
            val type = prefs.getString(pendingTypeKey(i), null) ?: return@mapNotNull null
            val param = prefs.getString(pendingParamKey(i), "").orEmpty()
            val eligibleAt = prefs.getLong(pendingEligibleAtKey(i), 0L)
            decodePendingAction(type, param)?.let { PendingUnlock(it, eligibleAt) }
        }
    }

    /** Discards one specific pending unlock outright - the safe direction, always allowed with no challenge. Any other pending unlocks are untouched. */
    fun clearPendingWeakenAction(action: PendingWeakenAction) {
        savePendingUnlocks(getPendingUnlocks().filterNot { it.action.slotKey() == action.slotKey() })
    }

    /**
     * Applies every pending unlock whose [PendingUnlock.eligibleAtMillis]
     * has already passed, leaving any still-cooling-down ones queued.
     * Returns the actions actually applied (empty if none were eligible
     * yet). Called from ContentGuardService on service (re)connect and its
     * periodic recheck loop - both already running whenever the app is
     * alive at all, so this needs no new background infrastructure (no
     * AlarmManager/WorkManager), and re-evaluates correctly after restart,
     * force-stop, or reboot purely because it's driven off this persisted
     * state, not an in-memory timer.
     */
    fun applyEligiblePendingWeakenActions(): List<PendingWeakenAction> {
        // Fast path for the overwhelmingly common state - nothing queued
        // (and no legacy single-slot entry left to migrate). The service's
        // static-recheck loop calls this every couple of seconds for as
        // long as the screen is on, so prove "nothing to do" with two
        // in-memory lookups instead of building the PendingUnlock list
        // (and its per-entry string reads) on every tick.
        val storedCount = prefs.getInt(KEY_PENDING_COUNT, -1)
        if (storedCount == 0 || (storedCount < 0 && !prefs.contains(KEY_PENDING_ACTION_TYPE))) return emptyList()

        val now = System.currentTimeMillis()
        val (due, notYetDue) = getPendingUnlocks().partition { now >= it.eligibleAtMillis }
        if (due.isEmpty()) return emptyList()
        due.forEach { applyPendingAction(it.action) }
        savePendingUnlocks(notYetDue)
        return due.map { it.action }
    }

    private fun applyPendingAction(action: PendingWeakenAction) {
        when (action) {
            is PendingWeakenAction.SetThreshold -> nsfwThreshold = action.value
            is PendingWeakenAction.SetCaptureThrottleMs -> captureThrottleMs = action.value
            is PendingWeakenAction.SetTextScanIntervalMs -> textScanIntervalMs = action.value
            is PendingWeakenAction.RemoveKeyword -> removeExplicitKeyword(action.keyword)
            PendingWeakenAction.ResetKeywordsToDefault -> resetExplicitKeywordsToDefault()
            is PendingWeakenAction.SetStrikesToLockout -> strikesToLockout = action.value
            is PendingWeakenAction.SetLockoutDurationMinutes -> lockoutDurationMinutes = action.value
            is PendingWeakenAction.SetWhitelisted -> setWhitelisted(action.packageName, action.whitelisted)
            is PendingWeakenAction.SetMonitored -> setMonitored(action.packageName, action.monitored)
            is PendingWeakenAction.SetWhitelistedBulk -> setWhitelistedBulk(action.packageNames, action.whitelisted)
            is PendingWeakenAction.SetMonitoredBulk -> setMonitoredBulk(action.packageNames, action.monitored)
            is PendingWeakenAction.SetScopeMode -> mode = action.mode
            is PendingWeakenAction.SetPasswordHash -> prefs.edit().putString(KEY_PASSWORD_HASH, action.hash).apply()
            is PendingWeakenAction.SetDelayBeforeUnlockEnabled -> delayBeforeUnlockEnabled = action.enabled
            is PendingWeakenAction.SetDelayBeforeUnlockMinutes -> delayBeforeUnlockMinutes = action.minutes
            is PendingWeakenAction.SetServiceProtected -> setServiceProtected(action.component, action.protected)
            is PendingWeakenAction.SetBlockSecureWindowsEverywhere -> blockSecureWindowsEverywhere = action.enabled
            is PendingWeakenAction.SetAppPasswordGuarded -> setAppPasswordGuarded(action.packageName, action.guarded)
        }
    }

    // Two requests occupy the "same slot" if adjusting one again should
    // replace the other's still-pending entry rather than queue alongside
    // it - keyed by whatever makes them the same *setting*, not just the
    // same action type (SetWhitelisted for two different packages are two
    // different settings and must be able to coexist).
    private fun PendingWeakenAction.slotKey(): String = when (this) {
        is PendingWeakenAction.SetThreshold -> "SetThreshold"
        is PendingWeakenAction.SetCaptureThrottleMs -> "SetCaptureThrottleMs"
        is PendingWeakenAction.SetTextScanIntervalMs -> "SetTextScanIntervalMs"
        is PendingWeakenAction.RemoveKeyword -> "RemoveKeyword:$keyword"
        PendingWeakenAction.ResetKeywordsToDefault -> "ResetKeywordsToDefault"
        is PendingWeakenAction.SetStrikesToLockout -> "SetStrikesToLockout"
        is PendingWeakenAction.SetLockoutDurationMinutes -> "SetLockoutDurationMinutes"
        is PendingWeakenAction.SetWhitelisted -> "SetWhitelisted:$packageName"
        is PendingWeakenAction.SetMonitored -> "SetMonitored:$packageName"
        is PendingWeakenAction.SetWhitelistedBulk -> "SetWhitelistedBulk"
        is PendingWeakenAction.SetMonitoredBulk -> "SetMonitoredBulk"
        is PendingWeakenAction.SetScopeMode -> "SetScopeMode"
        is PendingWeakenAction.SetPasswordHash -> "SetPasswordHash"
        is PendingWeakenAction.SetDelayBeforeUnlockEnabled -> "SetDelayBeforeUnlockEnabled"
        is PendingWeakenAction.SetDelayBeforeUnlockMinutes -> "SetDelayBeforeUnlockMinutes"
        is PendingWeakenAction.SetServiceProtected -> "SetServiceProtected:$component"
        is PendingWeakenAction.SetBlockSecureWindowsEverywhere -> "SetBlockSecureWindowsEverywhere"
        is PendingWeakenAction.SetAppPasswordGuarded -> "SetAppPasswordGuarded:$packageName"
    }

    private fun pendingTypeKey(index: Int) = "pending_action_type_$index"
    private fun pendingParamKey(index: Int) = "pending_action_param_$index"
    private fun pendingEligibleAtKey(index: Int) = "pending_eligible_at_$index"

    private fun savePendingUnlocks(list: List<PendingUnlock>) {
        val oldCount = prefs.getInt(KEY_PENDING_COUNT, 0).coerceAtLeast(list.size)
        val editor = prefs.edit()
        list.forEachIndexed { i, pending ->
            editor.putString(pendingTypeKey(i), pending.action.typeTag())
            editor.putString(pendingParamKey(i), pending.action.paramValue())
            editor.putLong(pendingEligibleAtKey(i), pending.eligibleAtMillis)
        }
        for (i in list.size until oldCount) {
            editor.remove(pendingTypeKey(i))
            editor.remove(pendingParamKey(i))
            editor.remove(pendingEligibleAtKey(i))
        }
        // Also clears the pre-multi-slot legacy keys - migrateLegacySinglePendingUnlock()
        // already folded whatever they held into `list` by the time any
        // mutating call reaches here, so this is what actually completes
        // the one-time migration.
        editor.remove(KEY_PENDING_ACTION_TYPE)
        editor.remove(KEY_PENDING_ACTION_PARAM)
        editor.remove(KEY_PENDING_ELIGIBLE_AT)
        editor.putInt(KEY_PENDING_COUNT, list.size)
        editor.apply()
    }

    // Reads the old single-slot format (from before concurrently pending
    // unlocks were supported) - KEY_PENDING_COUNT being absent is the
    // signal this device hasn't been through the new format yet. Doesn't
    // persist anything itself; the next mutating call (setPendingWeakenAction/
    // clearPendingWeakenAction/applyEligiblePendingWeakenActions, all of
    // which go through savePendingUnlocks) writes the migrated list and
    // clears the legacy keys for good, so this fallback is only ever hit
    // once per device.
    private fun migrateLegacySinglePendingUnlock(): List<PendingUnlock> {
        val legacyType = prefs.getString(KEY_PENDING_ACTION_TYPE, null) ?: return emptyList()
        val param = prefs.getString(KEY_PENDING_ACTION_PARAM, "").orEmpty()
        val eligibleAt = prefs.getLong(KEY_PENDING_ELIGIBLE_AT, 0L)
        val action = decodePendingAction(legacyType, param) ?: return emptyList()
        return listOf(PendingUnlock(action, eligibleAt))
    }

    private fun PendingWeakenAction.typeTag(): String = when (this) {
        is PendingWeakenAction.SetThreshold -> "SetThreshold"
        is PendingWeakenAction.SetCaptureThrottleMs -> "SetCaptureThrottleMs"
        is PendingWeakenAction.SetTextScanIntervalMs -> "SetTextScanIntervalMs"
        is PendingWeakenAction.RemoveKeyword -> "RemoveKeyword"
        PendingWeakenAction.ResetKeywordsToDefault -> "ResetKeywordsToDefault"
        is PendingWeakenAction.SetStrikesToLockout -> "SetStrikesToLockout"
        is PendingWeakenAction.SetLockoutDurationMinutes -> "SetLockoutDurationMinutes"
        is PendingWeakenAction.SetWhitelisted -> "SetWhitelisted"
        is PendingWeakenAction.SetMonitored -> "SetMonitored"
        is PendingWeakenAction.SetWhitelistedBulk -> "SetWhitelistedBulk"
        is PendingWeakenAction.SetMonitoredBulk -> "SetMonitoredBulk"
        is PendingWeakenAction.SetScopeMode -> "SetScopeMode"
        is PendingWeakenAction.SetPasswordHash -> "SetPasswordHash"
        is PendingWeakenAction.SetDelayBeforeUnlockEnabled -> "SetDelayBeforeUnlockEnabled"
        is PendingWeakenAction.SetDelayBeforeUnlockMinutes -> "SetDelayBeforeUnlockMinutes"
        is PendingWeakenAction.SetServiceProtected -> "SetServiceProtected"
        is PendingWeakenAction.SetBlockSecureWindowsEverywhere -> "SetBlockSecureWindowsEverywhere"
        is PendingWeakenAction.SetAppPasswordGuarded -> "SetAppPasswordGuarded"
    }

    // Encodes each action's params as a single delimited string - deliberately
    // not JSON/a serialization library: one row, few fields, no nesting, and
    // this file already has no such dependency (PrefsRepository is plain
    // SharedPreferences throughout).
    private fun PendingWeakenAction.paramValue(): String = when (this) {
        is PendingWeakenAction.SetThreshold -> value.toString()
        is PendingWeakenAction.SetCaptureThrottleMs -> value.toString()
        is PendingWeakenAction.SetTextScanIntervalMs -> value.toString()
        is PendingWeakenAction.RemoveKeyword -> keyword
        PendingWeakenAction.ResetKeywordsToDefault -> ""
        is PendingWeakenAction.SetStrikesToLockout -> value.toString()
        is PendingWeakenAction.SetLockoutDurationMinutes -> value.toString()
        is PendingWeakenAction.SetWhitelisted -> "$packageName|$whitelisted"
        is PendingWeakenAction.SetMonitored -> "$packageName|$monitored"
        // Package names never contain "," or "|" (valid Android package
        // name characters are limited to letters, digits, '.', '_'), so a
        // comma-joined list followed by the flag is safe with no escaping.
        is PendingWeakenAction.SetWhitelistedBulk -> "${packageNames.joinToString(",")}|$whitelisted"
        is PendingWeakenAction.SetMonitoredBulk -> "${packageNames.joinToString(",")}|$monitored"
        is PendingWeakenAction.SetScopeMode -> mode.name
        is PendingWeakenAction.SetPasswordHash -> hash
        is PendingWeakenAction.SetDelayBeforeUnlockEnabled -> enabled.toString()
        is PendingWeakenAction.SetDelayBeforeUnlockMinutes -> minutes.toString()
        // Component names never contain "|" (valid Android package/class
        // name characters are letters, digits, '.', '_', '/'), so this is
        // safe with no escaping - same reasoning as SetWhitelisted above.
        is PendingWeakenAction.SetServiceProtected -> "$component|$protected"
        is PendingWeakenAction.SetBlockSecureWindowsEverywhere -> enabled.toString()
        is PendingWeakenAction.SetAppPasswordGuarded -> "$packageName|$guarded"
    }

    private fun decodePendingAction(type: String, param: String): PendingWeakenAction? = runCatching {
        when (type) {
            "SetThreshold" -> PendingWeakenAction.SetThreshold(param.toFloat())
            "SetCaptureThrottleMs" -> PendingWeakenAction.SetCaptureThrottleMs(param.toLong())
            "SetTextScanIntervalMs" -> PendingWeakenAction.SetTextScanIntervalMs(param.toLong())
            "RemoveKeyword" -> PendingWeakenAction.RemoveKeyword(param)
            "ResetKeywordsToDefault" -> PendingWeakenAction.ResetKeywordsToDefault
            "SetStrikesToLockout" -> PendingWeakenAction.SetStrikesToLockout(param.toInt())
            "SetLockoutDurationMinutes" -> PendingWeakenAction.SetLockoutDurationMinutes(param.toInt())
            "SetWhitelisted" -> {
                val (pkg, flag) = param.split("|", limit = 2)
                PendingWeakenAction.SetWhitelisted(pkg, flag.toBoolean())
            }
            "SetMonitored" -> {
                val (pkg, flag) = param.split("|", limit = 2)
                PendingWeakenAction.SetMonitored(pkg, flag.toBoolean())
            }
            "SetWhitelistedBulk" -> {
                val (pkgs, flag) = param.split("|", limit = 2)
                PendingWeakenAction.SetWhitelistedBulk(pkgs.split(",").filter { it.isNotBlank() }, flag.toBoolean())
            }
            "SetMonitoredBulk" -> {
                val (pkgs, flag) = param.split("|", limit = 2)
                PendingWeakenAction.SetMonitoredBulk(pkgs.split(",").filter { it.isNotBlank() }, flag.toBoolean())
            }
            "SetScopeMode" -> PendingWeakenAction.SetScopeMode(ScopeMode.valueOf(param))
            "SetPasswordHash" -> PendingWeakenAction.SetPasswordHash(param)
            "SetDelayBeforeUnlockEnabled" -> PendingWeakenAction.SetDelayBeforeUnlockEnabled(param.toBoolean())
            "SetDelayBeforeUnlockMinutes" -> PendingWeakenAction.SetDelayBeforeUnlockMinutes(param.toInt())
            "SetServiceProtected" -> {
                val (component, flag) = param.split("|", limit = 2)
                PendingWeakenAction.SetServiceProtected(component, flag.toBoolean())
            }
            "SetBlockSecureWindowsEverywhere" -> PendingWeakenAction.SetBlockSecureWindowsEverywhere(param.toBoolean())
            "SetAppPasswordGuarded" -> {
                val (pkg, flag) = param.split("|", limit = 2)
                PendingWeakenAction.SetAppPasswordGuarded(pkg, flag.toBoolean())
            }
            else -> null
        }
    }.getOrNull()

    companion object {
        // Process-wide, not per-instance, deliberately: several
        // PrefsRepository instances coexist in this one process (the
        // service, NsfwClassifierFactory, SettingsActivity) over the same
        // underlying SharedPreferences file, so per-instance accumulators
        // or caches would let one instance's view drift from another's.

        // Usage-stat deltas awaiting flushUsageStats() - see recordScreenshot.
        private val pendingScreenshotCount = AtomicInteger(0)
        private val pendingInferenceCount = AtomicInteger(0)
        private val pendingInferenceMs = AtomicLong(0L)
        private val pendingBlockCount = AtomicInteger(0)
        private val pendingNodeWalkCount = AtomicInteger(0)
        @Volatile
        private var lastStatsFlushAt = 0L

        // Cached copies of the hot-path string sets - see getWhitelist.
        // null means "re-read (and re-copy) from prefs on next get";
        // every mutator resets its set's cache to null.
        @Volatile
        private var cachedWhitelist: Set<String>? = null
        @Volatile
        private var cachedMonitorOverrides: Set<String>? = null
        @Volatile
        private var cachedMonitored: Set<String>? = null
        @Volatile
        private var cachedExplicitKeywords: Set<String>? = null
        @Volatile
        private var cachedExtraProtectedServices: Set<String>? = null

        private const val STATS_FLUSH_INTERVAL_MS = 60_000L

        private const val PREFS_NAME = "content_guard_prefs"
        private const val KEY_MODE = "scope_mode"
        private const val KEY_WHITELIST = "whitelist_packages"
        private const val KEY_MONITOR_OVERRIDES = "monitor_override_packages"
        private const val KEY_EXPLICIT_KEYWORDS = "explicit_keywords"
        private const val KEY_MONITORED = "monitored_packages"
        private const val KEY_EXTRA_PROTECTED_SERVICES = "extra_protected_accessibility_services"
        private const val KEY_THRESHOLD = "nsfw_threshold"
        private const val KEY_DISMISS_ON_BLOCK = "dismiss_on_block"
        private const val KEY_SCREENSHOT_COUNT = "stats_screenshot_count"
        private const val KEY_INFERENCE_COUNT = "stats_inference_count"
        private const val KEY_TOTAL_INFERENCE_MS = "stats_total_inference_ms"
        private const val KEY_BLOCK_COUNT = "stats_block_count"
        private const val KEY_NODE_WALK_COUNT = "stats_node_walk_count"
        private const val KEY_STATS_SINCE = "stats_since_millis"
        private const val KEY_LOCKOUT_DURATION_MIN = "lockout_duration_min"
        private const val KEY_STRIKES_TO_LOCKOUT = "strikes_to_lockout"
        private const val KEY_STRIKES_PREFIX = "strike_times_"
        private const val KEY_LOCKOUT_PREFIX = "lockout_until_"
        private const val KEY_PASSWORD_HASH = "password_hash"
        private const val KEY_CAPTURE_THROTTLE_MS = "capture_throttle_ms"
        private const val KEY_TEXT_SCAN_INTERVAL_MS = "text_scan_interval_ms"
        private const val KEY_VERBOSE_LOGGING = "verbose_logging"
        private const val KEY_LAST_HEARTBEAT_AT = "service_last_heartbeat_at_millis"
        private const val KEY_BLOCK_SECURE_WINDOWS_EVERYWHERE = "block_secure_windows_everywhere"
        private const val KEY_FRAME_DIFF_ENABLED = "frame_diff_gate_enabled"
        private const val KEY_FRAME_DIFF_HAMMING = "frame_diff_hamming_threshold"
        private const val KEY_FRAME_DIFF_MAX_SKIP_COUNT = "frame_diff_max_skip_count"
        private const val KEY_FRAME_DIFF_MAX_SKIP_AGE_MS = "frame_diff_max_skip_age_ms"
        private const val KEY_DELAY_BEFORE_UNLOCK_ENABLED = "delay_before_unlock_enabled"
        private const val KEY_DELAY_BEFORE_UNLOCK_MINUTES = "delay_before_unlock_minutes"
        // Legacy single-slot keys, read only by migrateLegacySinglePendingUnlock().
        private const val KEY_PENDING_ACTION_TYPE = "pending_weaken_action_type"
        private const val KEY_PENDING_ACTION_PARAM = "pending_weaken_action_param"
        private const val KEY_PENDING_ELIGIBLE_AT = "pending_weaken_eligible_at"
        private const val KEY_PENDING_COUNT = "pending_weaken_action_count"
        private const val KEY_SETTINGS_GUARD_COOLDOWN_ELIGIBLE_AT = "settings_guard_cooldown_eligible_at"
        private const val KEY_STORAGE_GUARD_COOLDOWN_ELIGIBLE_AT = "storage_guard_cooldown_eligible_at"

        /** Fixed delay for the Storage usage page guard - see [storageGuardCooldownEligibleAtMillis]. */
        const val STORAGE_GUARD_DELAY_MS = 24 * 60 * 60_000L

        private const val KEY_PASSWORD_GUARDED_APPS = "password_guarded_apps"
        private const val PASSWORD_SALT = "contentguard-v1-"
        const val DEFAULT_THRESHOLD = 0.80f
        const val DEFAULT_LOCKOUT_MINUTES = 1
        const val DEFAULT_STRIKES_TO_LOCKOUT = 3
        private const val STRIKE_WINDOW_MS = 15 * 60 * 1000L

        // 1800ms default matches ScreenCapturer's old hardcoded value - see
        // SETUP.md's capture-cadence history for how that number was
        // reached. Floor of 900ms because going lower buys nothing: that's
        // roughly the platform's own takeScreenshot() rate limit
        // (ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT), so the OS starts
        // rejecting calls before a lower slider value would even matter.
        const val DEFAULT_CAPTURE_THROTTLE_MS = 1800L
        const val MIN_CAPTURE_THROTTLE_MS = 900L
        const val MAX_CAPTURE_THROTTLE_MS = 5000L

        // Not private - SettingsActivity's capture-cadence card references
        // this directly so its description text can't drift from the
        // actual margin staticRecheckIntervalMs applies.
        const val STATIC_RECHECK_MARGIN_MS = 200L

        // See textScanIntervalMs. 3s default - deliberately more relaxed
        // than captureThrottleMs's default, on the reasoning that on-screen
        // text (what gate 4b now matches) doesn't need the same half-second
        // response time a live keystroke used to. MIN preserves the old
        // fast/aggressive floor (300ms) for anyone who wants the previous
        // behavior back; MAX (15s) is generous headroom for battery -
        // there's no structural half-second guarantee to protect here the
        // way there was for the old derived version, only a slower-to-catch
        // trade-off the slider makes explicit.
        const val DEFAULT_TEXT_SCAN_MS = 3_000L
        const val MIN_TEXT_SCAN_MS = 300L
        const val MAX_TEXT_SCAN_MS = 15_000L

        // FrameDiffGate defaults - see FrameDiffGate's own class doc for
        // why these three specifically (similarity threshold, and the two
        // forced-refresh ceilings).
        const val DEFAULT_FRAME_DIFF_HAMMING = 5
        const val DEFAULT_FRAME_DIFF_MAX_SKIP_COUNT = 8
        const val DEFAULT_FRAME_DIFF_MAX_SKIP_AGE_MS = 20_000L

        // Presets shown in SecurityTab's delay picker (minutes) - not user's
        // own custom value, deliberately: a fixed set of sensible cooldowns
        // rather than a free-typed number, so this can't be set to
        // something with no meaningful cooldown value.
        val DELAY_BEFORE_UNLOCK_PRESETS_MINUTES = listOf(1, 5, 15, 30, 60, 240, 720, 1440)
        const val DEFAULT_DELAY_BEFORE_UNLOCK_MINUTES = 5
    }
}
