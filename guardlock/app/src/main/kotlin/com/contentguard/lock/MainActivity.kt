package com.contentguard.lock

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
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
        if (!store.armed) return renderArm(service)

        line("LOCKED")
        val pw = password("Password")
        button("Turn GuardLock off") {
            if (!store.disarm(pw.text.toString())) toast("Wrong password")
            render()
        }
    }

    private fun renderArm(service: Boolean) {
        line("3. Set a password. Locking starts at once. There is no way to reset a forgotten password.")
        val a = password("New password")
        val b = password("Repeat password")
        button("Lock") {
            when {
                !service -> toast("Turn on accessibility first")
                a.text.length < 8 -> toast("Use at least 8 characters")
                a.text.toString() != b.text.toString() -> toast("Passwords don't match")
                else -> { store.arm(a.text.toString()); render() }
            }
        }
    }

    private fun line(s: String) = box.addView(TextView(this).apply { text = s; textSize = 16f; setPadding(0, 12, 0, 12) })
    private fun button(s: String, go: () -> Unit) =
        box.addView(Button(this).apply { text = s; setOnClickListener { go() } })
    private fun password(h: String) = EditText(this).apply {
        hint = h
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        box.addView(this)
    }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
