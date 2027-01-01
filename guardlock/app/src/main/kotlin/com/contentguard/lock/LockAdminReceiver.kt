package com.contentguard.lock

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent

class LockAdminReceiver : DeviceAdminReceiver() {
    /**
     * Android calls this, and waits for it, before deactivating - so unlike
     * an overlay it can't be out-tapped. Lock the screen on the spot.
     */
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence? {
        if (!LockStore(context).armed || LockService.instance?.unlocked == true) return null
        LockService.instance?.goHome()
        runCatching { context.getSystemService(DevicePolicyManager::class.java).lockNow() }
        return context.getString(R.string.admin_warning)
    }
}
