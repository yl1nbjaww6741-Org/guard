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
        for (page in listOf("Wi-Fi", "Display", "Bluetooth", "Sound", "Storage"))
            assertFalse(page, hit(s, page, "com.android.settings.SubSettings", "On\nOff"))
        assertFalse(hit("com.oplus.battery", "Battery", text = "Battery usage\nContentGuard 4%\nStopped charging"))
        assertFalse(hit("com.android.chrome", "Accessibility", text = "ContentGuard uninstall"))
    }

    @Test fun unlockTakesTheFullWaitThenCloses() {
        var t = UnlockTimer().request(1000)
        t = t.tick(1000 + UnlockTimer.WAIT_MS - 1)
        assertEquals(UnlockTimer.Phase.WAITING, t.phase)
        t = t.request(t.lastTick).tick(1000 + UnlockTimer.WAIT_MS)
        assertEquals(UnlockTimer.Phase.OPEN, t.phase)
        assertEquals(UnlockTimer.Phase.LOCKED, t.tick(t.lastTick + UnlockTimer.OPEN_MS).phase)
    }

    @Test fun waitIsSevenDays() =
        assertEquals("7d 0h 0m", UnlockTimer().request(50).remaining())

    @Test fun rebootPausesWaitAndClosesWindow() {
        val w = UnlockTimer().request(5000).tick(8000).tick(10)
        assertEquals(UnlockTimer.Phase.WAITING, w.phase)
        assertEquals(3000, w.ranMs)
        assertEquals(UnlockTimer.Phase.LOCKED, UnlockTimer(UnlockTimer.Phase.OPEN, 0, 5000).tick(10).phase)
    }
}
