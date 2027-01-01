package com.contentguard.lock

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Block taps first, read second. As each Settings screen opens, an invisible
 * layer swallows taps until the screen has been read; then it is lifted, or
 * replaced by the locked screen. Everything runs synchronously on the main
 * thread, with no delay before the layer goes up.
 */
class LockService : AccessibilityService() {
    private lateinit var store: LockStore
    private val handler = Handler(Looper.getMainLooper())
    private val windowManager by lazy { getSystemService(WindowManager::class.java) }

    private var shield: View? = null
    private var shieldUp = false
    private var promptUp = false
    private lateinit var message: TextView
    private lateinit var request: Button
    private val prompt by lazy { buildPrompt() }

    private var pkg = ""
    private var title = ""
    private var className = ""
    private var checksLeft = 0
    private var blankReads = 0
    private var away = false // another app, or Recents, is in front of Settings
    private var blocked = false // the last Settings page read was off limits
    private var backsLeft = 0
    private var lastBackAt = 0L
    private var pollsLeft = 0

    private val check = Runnable { checkShielded() }
    private val returnPoll = object : Runnable {
        override fun run() {
            settingsReturned()
            if (away && pollsLeft-- > 0) handler.postDelayed(this, POLL_MS)
        }
    }
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = restoreServices()
    }
    private val locked get() = store.locked
    private val tick = object : Runnable {
        override fun run() {
            store.saveProgress()
            if (promptUp) if (locked) refreshPrompt() else hidePrompt()
            handler.postDelayed(this, 60_000)
        }
    }

    override fun onServiceConnected() {
        instance = this
        store = LockStore(this)
        addShield()
        handler.removeCallbacks(tick)
        handler.post(tick)
        prompt // built now so the first show is quick
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer,
        )
        restoreServices()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) return settingsReturned()
        val from = event.packageName?.toString() ?: return
        val opened = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (!ScreenRules.watches(from)) {
            // Only a real app window counts as leaving, not a keyboard or toast.
            if (opened && isAppWindow(event.windowId)) leave()
            return
        }
        // Other system apps are only read when a screen opens, for battery.
        if (!opened && !ScreenRules.shieldFirst(from)) return
        if (!locked) return lowerShield()

        if (opened) {
            pkg = from
            title = event.text.joinToString(" ")
            className = event.className?.toString().orEmpty()
            away = false
        } else if (from != pkg || away) {
            return
        }
        if (opened && ScreenRules.shieldFirst(from) && !promptUp) raiseShield()
        blocked = sensitive()
        when {
            blocked && !promptUp -> block()
            blocked && opened -> closePage() // backed out onto another blocked page
            opened && shieldUp -> startChecks()
        }
    }

    private fun startChecks() {
        checksLeft = CHECKS
        blankReads = 0
        handler.removeCallbacks(check)
        handler.postDelayed(check, CHECK_MS)
    }

    /** Covers the page and also closes it, so Recents has nothing to reopen. */
    private fun block() {
        blocked = true
        backsLeft = MAX_BACKS
        showPrompt()
        closePage()
    }

    private fun closePage() {
        if (backsLeft-- <= 0) return
        lastBackAt = SystemClock.elapsedRealtime()
        performGlobalAction(GLOBAL_ACTION_BACK)
    }

    private fun leave() {
        // Our own Back can exit Settings; keep the message up when it does.
        if (promptUp && SystemClock.elapsedRealtime() - lastBackAt < 1500) return
        away = true
        lowerShield()
        hidePrompt()
        // Coming back from Recents may not report a new page, so watch for it.
        pollsLeft = MAX_POLLS
        handler.removeCallbacks(returnPoll)
        handler.postDelayed(returnPoll, POLL_MS)
    }

    private fun settingsReturned() {
        if (!ScreenRules.shieldFirst(pkg)) return
        val front = rootPackage() ?: return
        if (front != pkg) {
            if (!ScreenRules.watches(front)) away = true
            return
        }
        if (!away) return
        away = false
        handler.removeCallbacks(returnPoll)
        if (!locked || promptUp) return
        raiseShield()
        // It may be a different page by now. If its title can't be read, the
        // old one stands, so a page that was blocked stays blocked.
        val now = windows.firstOrNull { it.isActive }?.title?.toString().orEmpty()
        if (now.isNotBlank() && now != title) {
            title = now
            className = ""
        }
        blocked = sensitive()
        if (blocked) block() else startChecks()
    }

    /** Let taps through only after several clean reads: pages fill in late. */
    private fun checkShielded() {
        if (!shieldUp) return
        val root = rootPackage()
        if (root != null && !ScreenRules.watches(root)) return lowerShield()
        if (sensitive()) return block()
        if (readWindow().isNotBlank()) checksLeft-- else blankReads++
        when {
            checksLeft <= 0 -> lowerShield()
            blankReads >= MAX_BLANK_READS -> block() // unreadable: don't let it through
            else -> handler.postDelayed(check, CHECK_MS)
        }
    }

    private fun sensitive() = ScreenRules.isSensitive(pkg, title, className, readWindow())
    private fun rootPackage() = rootInActiveWindow?.packageName?.toString()
    private fun isAppWindow(id: Int) =
        windows.any { it.id == id && it.type == AccessibilityWindowInfo.TYPE_APPLICATION }

    fun goHome() {
        performGlobalAction(GLOBAL_ACTION_HOME)
    }

    private fun readWindow(): String {
        val root = rootInActiveWindow ?: return ""
        if (root.packageName?.toString() != pkg) return ""
        val out = StringBuilder()
        var left = 400
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (left-- <= 0 || depth > 40) return
            n.text?.let { out.append(it).append('\n') }
            n.contentDescription?.let { out.append(it).append('\n') }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        return out.toString()
    }

    // The shield stays attached and is switched by changing its flags, which
    // is quicker than adding a window each time.
    private fun shieldParams(up: Boolean) = LayoutParams(
        LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            if (up) 0 else LayoutParams.FLAG_NOT_TOUCHABLE,
        PixelFormat.TRANSLUCENT,
    )

    private fun addShield() {
        if (shield != null) return
        val view = View(this).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        runCatching { windowManager.addView(view, shieldParams(false)) }.onSuccess { shield = view }
    }

    private fun raiseShield() {
        if (shieldUp) return
        addShield()
        val view = shield ?: return
        runCatching { windowManager.updateViewLayout(view, shieldParams(true)) }.onSuccess { shieldUp = true }
    }

    private fun lowerShield() {
        handler.removeCallbacks(check)
        if (!shieldUp) return
        runCatching { windowManager.updateViewLayout(shield, shieldParams(false)) }
        shieldUp = false
    }

    private fun showPrompt() {
        if (!promptUp) {
            refreshPrompt()
            val params = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
                // Not focusable, so Back reaches and closes the page underneath.
                LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
            )
            runCatching { windowManager.addView(prompt, params) }
                .onSuccess { promptUp = true }
                .onFailure { goHome() }
        }
        lowerShield()
    }

    private fun hidePrompt() {
        if (!promptUp) return
        runCatching { windowManager.removeViewImmediate(prompt) }
        promptUp = false
    }

    private fun cancel() {
        goHome()
        handler.postDelayed({
            lastBackAt = 0
            if (rootPackage() == pkg && sensitive()) block() else leave()
        }, 600)
    }

    private fun refreshPrompt() {
        val timer = store.timer()
        val waiting = timer.phase == UnlockTimer.Phase.WAITING
        message.text = if (waiting) "Locked. Unlocks in ${timer.remaining()}."
            else "Locked. Unlocking has a ${UnlockTimer.WAIT_LABEL} wait."
        request.text = if (waiting) "Cancel unlock" else "Start ${UnlockTimer.WAIT_LABEL} unlock"
    }

    private fun buildPrompt(): View {
        val pad = (24 * resources.displayMetrics.density).toInt()
        message = TextView(this).apply { setTextColor(Color.BLACK); textSize = 16f }
        request = Button(this).apply {
            setOnClickListener {
                if (store.timer().phase == UnlockTimer.Phase.WAITING) store.relock() else store.requestUnlock()
                refreshPrompt()
            }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(pad, pad, pad, pad)
            addView(message)
            addView(Button(context).apply { text = "Go back"; setOnClickListener { cancel() } })
            addView(request)
        }
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(pad, pad, pad, pad)
            addView(card)
        }
    }

    /** Needs the optional adb grant; without it this does nothing. */
    private fun restoreServices() {
        if (!::store.isInitialized || !locked) return
        val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        val on = Settings.Secure.getString(contentResolver, key).orEmpty().split(':').filter { it.isNotBlank() }
        val parsed = on.mapNotNull { ComponentName.unflattenFromString(it) }
        val missing = listOf(ComponentName(this, LockService::class.java), GUARD_SERVICE)
            .filter { it !in parsed && installed(it.packageName) }
        if (missing.isEmpty()) return
        runCatching {
            Settings.Secure.putString(contentResolver, key, (on + missing.map { it.flattenToString() }).joinToString(":"))
            Settings.Secure.putInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        }
    }

    private fun installed(p: String) =
        p == packageName || runCatching { packageManager.getPackageInfo(p, 0) }.isSuccess

    override fun onDestroy() {
        restoreServices() // switched off while locked: go straight back on
        contentResolver.unregisterContentObserver(observer)
        handler.removeCallbacksAndMessages(null)
        hidePrompt()
        shield?.let { runCatching { windowManager.removeView(it) } }
        shield = null
        instance = null
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val CHECK_MS = 80L
        private const val CHECKS = 3
        private const val MAX_BLANK_READS = 30
        private const val MAX_BACKS = 4
        private const val POLL_MS = 50L
        private const val MAX_POLLS = 1200 // one minute
        private val GUARD_SERVICE =
            ComponentName("com.contentguard.app", "com.contentguard.app.service.ContentGuardService")
        var instance: LockService? = null
            private set
    }
}
