package com.lottery.miner

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/**
 * Optional, user-approved request to exempt this app from battery optimisation so
 * OEM power managers are less likely to stop a user-started mining session.
 *
 * This never starts mining, never changes worker counts, and never overrides the
 * app's thermal or battery safety limits. The user can decline; the app keeps working.
 */
internal object BackgroundRunPolicy {
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return try {
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: RuntimeException) {
            false
        }
    }

    /** System dialog asking the user to allow unrestricted background running. */
    fun requestIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:" + context.packageName)
        }

    /** Fallback: the system list of battery-optimisation settings. */
    fun settingsIntent(): Intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    fun buttonLabel(ignoring: Boolean): String =
        if (ignoring) "Background running allowed (battery optimization off) ✓"
        else "Allow background running (battery optimization is ON)"
}
