package com.contentguard.lock

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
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

    private val check = Runnable { checkShielded() }
    private val recheck = Runnable {
        if (locked && !promptUp && rootPackage() == pkg && sensitive()) showPrompt()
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
        } else if (from != pkg) {
            return
        }
        if (promptUp) return
        if (opened && ScreenRules.shieldFirst(from)) raiseShield()
        if (sensitive()) return showPrompt()
        if (opened && shieldUp) {
            checksLeft = CHECKS
            blankReads = 0
            handler.removeCallbacks(check)
            handler.postDelayed(check, CHECK_MS)
        }
    }

    private fun leave() {
        lowerShield()
        hidePrompt()
        // A half-finished home swipe can fire this while Settings stays open.
        handler.removeCallbacks(recheck)
        handler.postDelayed(recheck, 400)
    }

    /** Let taps through only after several clean reads: pages fill in late. */
    private fun checkShielded() {
        if (!shieldUp) return
        val root = rootPackage()
        if (root != null && !ScreenRules.watches(root)) return lowerShield()
        if (sensitive()) return showPrompt()
        if (readWindow().isNotBlank()) checksLeft-- else blankReads++
        when {
            checksLeft <= 0 -> lowerShield()
            blankReads >= MAX_BLANK_READS -> showPrompt() // unreadable: don't let it through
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
                LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, 0, PixelFormat.TRANSLUCENT,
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
        goHome() // leave() takes the prompt down once home has opened
        handler.postDelayed({ hidePrompt(); recheck.run() }, 800)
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
        return object : LinearLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
                if (event.action == KeyEvent.ACTION_UP) cancel()
                return true
            }
        }.apply {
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
        private val GUARD_SERVICE =
            ComponentName("com.contentguard.app", "com.contentguard.app.service.ContentGuardService")
        var instance: LockService? = null
            private set
    }
}
