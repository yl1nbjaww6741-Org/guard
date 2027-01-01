package com.contentguard.lock

/** Pure decision logic for which screens are off limits while locked. */
object ScreenRules {
    const val SETTINGS = "com.android.settings"

    private val PROTECTED_LABELS = listOf("contentguard", "guardlock")
    private val INSTALLERS = setOf(
        "com.android.packageinstaller", "com.google.android.packageinstaller",
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
    )
    private val TITLES = listOf("accessibility", "device admin")
    private val CLASSES = listOf("deviceadmin", "accessibility")

    // Only count next to a protected app's name: plain app lists name the
    // apps too, and those should stay usable.
    private val CONTROLS = listOf(
        "force stop", "stop contentguard", "stop guardlock", "uninstall", "deactivate", "clear data", "clear storage", "clear cache",
        "use contentguard", "use guardlock", "turn off", "shortcut", "disable",
        "background activity", "auto launch",
    )

    /** Taps are blocked the instant a new screen opens, until it has been read. */
    fun shieldFirst(pkg: String) = pkg == SETTINGS || pkg == "com.oplus.battery"

    fun watches(pkg: String) =
        shieldFirst(pkg) || pkg in INSTALLERS || pkg.startsWith("com.oplus.") || pkg.startsWith("com.coloros.")

    /** [title] and [className] come from the event, [text] from the window's contents. */
    fun isSensitive(pkg: String, title: String, className: String, text: String): Boolean {
        if (!watches(pkg)) return false
        val t = title.lowercase()
        val body = text.lowercase()
        val named = PROTECTED_LABELS.any { it in t || it in body }
        if (pkg in INSTALLERS) return named && "uninstall" in "$t $body"
        val settingsPage = pkg == SETTINGS || "accessibility" in pkg
        if (settingsPage && TITLES.any { it in t }) return true
        if (settingsPage && CLASSES.any { it in className.lowercase() }) return true
        return named && CONTROLS.any { it in body }
    }
}
