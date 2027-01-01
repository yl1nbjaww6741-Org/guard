package com.contentguard.lock

import org.junit.Assert.*
import org.junit.Test

class LockLogicTest {
    private fun hit(pkg: String, title: String = "", cls: String = "", text: String = "") =
        ScreenRules.isSensitive(pkg, title, cls, text)
    private val s = ScreenRules.SETTINGS

    @Test fun blocksWaysToSwitchOff() {
        assertTrue(hit(s, "Accessibility"))
        assertTrue(hit(s, "Device admin apps"))
        assertTrue(hit(s, cls = "com.android.settings.applications.specialaccess.deviceadmin.DeviceAdminAdd"))
        assertTrue(hit(s, "App info", text = "ContentGuard\nForce stop\nUninstall"))
        assertTrue(hit(s, "GuardLock", text = "Use GuardLock"))
        assertTrue(hit("com.oplus.battery", "Battery", text = "ContentGuard\nForce stop"))
        assertTrue(hit("com.google.android.packageinstaller", text = "GuardLock\nDo you want to uninstall this app?"))
    }

    @Test fun leavesOrdinaryScreensAlone() {
        assertFalse(hit(s, "Settings", "com.android.settings.Settings", "Wi-Fi\nAccessibility\nApps"))
        assertFalse(hit(s, "App management", text = "Chrome\nContentGuard\nGuardLock"))
        assertFalse(hit(s, "App info", text = "Chrome\nForce stop\nUninstall"))
        assertFalse(hit("com.google.android.packageinstaller", text = "ContentGuard\nUpdate this app?"))
        assertFalse(hit("com.android.chrome", "Accessibility", text = "ContentGuard uninstall"))
    }
}
