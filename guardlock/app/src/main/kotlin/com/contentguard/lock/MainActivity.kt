package com.contentguard.lock

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var store: LockStore
    private lateinit var box: LinearLayout
    private val admin by lazy { ComponentName(this, LockAdminReceiver::class.java) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = LockStore(this)
        box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 48, 48, 48) }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(box) })
    }

    override fun onResume() { super.onResume(); render() }

    private fun render() {
        box.removeAllViews()
        val service = LockService.instance != null
        val isAdmin = getSystemService(DevicePolicyManager::class.java).isAdminActive(admin)
        val canRestore = checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
        line("Accessibility: ${if (service) "on" else "OFF"}")
        line("Uninstall protection: ${if (isAdmin) "on" else "OFF"}")
        line("Auto-restore (adb grant): ${if (canRestore) "on" else "not granted"}")
        if (!service) button("1. Turn on accessibility") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        if (!isAdmin) button("2. Turn on uninstall protection") {
            startActivity(
                Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                    .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, admin),
            )
        }
        if (BuildConfig.TRIAL && (store.armed || service || isAdmin)) {
            button("End trial (turns everything off)") {
                store.disarm()
                getSystemService(DevicePolicyManager::class.java).removeActiveAdmin(admin)
                LockService.instance?.disableSelf()
                box.postDelayed({ render() }, 500)
            }
        }
        if (!store.armed) return renderArm(service)

        store.saveProgress()
        val timer = store.timer()
        when (timer.phase) {
            UnlockTimer.Phase.LOCKED -> {
                line("LOCKED")
                button("Start ${UnlockTimer.WAIT_LABEL} unlock") { store.requestUnlock(); render() }
            }
            UnlockTimer.Phase.WAITING -> {
                line("LOCKED. Unlocks in ${timer.remaining()}, then stays open for ${UnlockTimer.OPEN_MS / 60_000} minutes.")
                button("Cancel unlock") { store.relock(); render() }
            }
            UnlockTimer.Phase.OPEN -> {
                line("UNLOCKED. Locks again in ${timer.remaining()}.")
                button("Lock now") { store.relock(); render() }
                button("Turn GuardLock off") { store.disarm(); render() }
            }
        }
    }

    private fun renderArm(service: Boolean) {
        line("3. Lock it. It starts at once, and undoing it has a ${UnlockTimer.WAIT_LABEL} wait.")
        button("Lock") { if (service) { store.arm(); render() } else toast("Turn on accessibility first") }
    }

    private fun line(s: String) = box.addView(TextView(this).apply { text = s; textSize = 16f; setPadding(0, 12, 0, 12) })
    private fun button(s: String, go: () -> Unit) =
        box.addView(Button(this).apply { text = s; setOnClickListener { go() } })
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
