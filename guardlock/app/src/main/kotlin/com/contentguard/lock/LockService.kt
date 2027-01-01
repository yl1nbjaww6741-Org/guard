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
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView

/**
 * Cover first, read second. Every new Settings screen is covered as soon as
 * it opens and only uncovered once its contents have been read and found
 * harmless; a sensitive one is sent to the home screen instead. Everything
 * runs synchronously on the main thread - no coroutine hop before the cover.
 */
class LockService : AccessibilityService() {
    private lateinit var store: LockStore
    private val handler = Handler(Looper.getMainLooper())
    private val windows by lazy { getSystemService(WindowManager::class.java) }
    private var cover: View? = null
    private var coverUp = false
    private var pkg = ""
    private var title = ""
    private var className = ""
    private var checksLeft = 0
    private var blankReads = 0

    private val check = Runnable { checkCovered() }
    private val tick = object : Runnable {
        override fun run() {
            if (store.armed) store.timer() // keeps the unlock wait counting
            handler.postDelayed(this, 60_000)
        }
    }
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) = restoreServices()
    }

    override fun onServiceConnected() {
        instance = this
        store = LockStore(this)
        addCover()
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer,
        )
        handler.removeCallbacks(tick)
        handler.post(tick)
        restoreServices()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val from = event.packageName?.toString() ?: return
        val opened = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        if (!ScreenRules.watches(from)) {
            // Left Settings. Our own cover and the keyboard don't count.
            if (opened && coverUp && from != packageName && rootPackage() == from) uncover()
            return
        }
        // Other system apps are only read when a screen opens, for battery.
        if (!opened && !ScreenRules.coverFirst(from)) return
        if (!store.locked) return uncover()

        if (opened) {
            pkg = from
            title = event.text.joinToString(" ")
            className = event.className?.toString().orEmpty()
            if (ScreenRules.coverFirst(from)) showCover()
        } else if (from != pkg) {
            return
        }
        if (sensitive()) return bounce()
        if (opened && coverUp) {
            checksLeft = CHECKS
            blankReads = 0
            handler.removeCallbacks(check)
            handler.postDelayed(check, CHECK_MS)
        }
    }

    /** Uncover only after several clean reads: pages fill in after they open. */
    private fun checkCovered() {
        if (!coverUp) return
        // Settings already closed: never leave the cover over another app.
        val root = rootPackage()
        if (root != null && !ScreenRules.watches(root)) return uncover()
        if (sensitive()) return bounce()
        if (readWindow().isNotBlank()) checksLeft-- else blankReads++
        when {
            checksLeft <= 0 -> uncover()
            blankReads >= MAX_BLANK_READS -> bounce() // unreadable: leave, don't reveal
            else -> handler.postDelayed(check, CHECK_MS)
        }
    }

    private fun sensitive() = ScreenRules.isSensitive(pkg, title, className, readWindow())

    fun bounce() {
        if (!::store.isInitialized) return
        showCover()
        handler.removeCallbacks(check)
        // Back closes the page so Recents can't reopen it; Home leaves.
        performGlobalAction(GLOBAL_ACTION_BACK)
        performGlobalAction(GLOBAL_ACTION_HOME)
        handler.postDelayed({ performGlobalAction(GLOBAL_ACTION_HOME) }, 300)
        handler.postDelayed({ uncoverIfGone() }, 900)
    }

    private fun uncoverIfGone() {
        if (!coverUp) return
        val root = rootPackage()
        if (root != null && (ScreenRules.coverFirst(root) || sensitive())) bounce() else uncover()
    }

    private fun rootPackage() = rootInActiveWindow?.packageName?.toString()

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

    // The cover stays attached and is switched on by changing its flags,
    // which is quicker than building and adding a window each time.
    private fun params(up: Boolean) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            if (up) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        PixelFormat.TRANSLUCENT,
    ).apply { alpha = if (up) 1f else 0f }

    private fun addCover() {
        if (cover != null) return
        val view = TextView(this).apply {
            text = "GuardLock"
            gravity = Gravity.CENTER
            setTextColor(Color.GRAY)
            setBackgroundColor(Color.BLACK)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        runCatching { windows.addView(view, params(false)) }.onSuccess { cover = view }
    }

    private fun showCover() {
        if (coverUp) return
        addCover()
        val view = cover ?: return
        runCatching { windows.updateViewLayout(view, params(true)) }.onSuccess { coverUp = true }
    }

    private fun uncover() {
        handler.removeCallbacks(check)
        if (!coverUp) return
        runCatching { windows.updateViewLayout(cover, params(false)) }
        coverUp = false
    }

    /** Needs the optional adb grant; without it this does nothing. */
    private fun restoreServices() {
        if (!::store.isInitialized || !store.locked) return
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
        restoreServices() // switched off: put ourselves straight back
        contentResolver.unregisterContentObserver(observer)
        handler.removeCallbacksAndMessages(null)
        cover?.let { runCatching { windows.removeView(it) } }
        cover = null
        instance = null
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val CHECK_MS = 100L
        private const val CHECKS = 3
        private const val MAX_BLANK_READS = 30
        private val GUARD_SERVICE =
            ComponentName("com.contentguard.app", "com.contentguard.app.service.ContentGuardService")
        var instance: LockService? = null
            private set
    }
}
