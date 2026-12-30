package com.example.jarvis

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

data class GarusInstalledApp(val label: String, val packageName: String)

object GarusAppAccess {
    private const val PREFS = "garus_app_access"
    private const val KEY_ALLOWED_PACKAGES = "allowed_packages"

    fun installedApps(context: Context): List<GarusInstalledApp> {
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = if (android.os.Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(launcher, 0)
        }
        return activities
            .map { GarusInstalledApp(it.loadLabel(pm).toString(), it.activityInfo.packageName) }
            .filter { it.packageName != context.packageName }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }


    /**
     * On first setup, preselect installed apps so voice control is useful immediately.
     * The user can remove any app in the in-app allowlist screen at any time.
     */
    fun ensureDefaultPackages(context: Context, installedPackages: Set<String>) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("defaults_initialised", false)) {
            prefs.edit()
                .putStringSet(KEY_ALLOWED_PACKAGES, installedPackages.toSet())
                .putBoolean("defaults_initialised", true)
                .apply()
            JarvisAccessibilityService.refreshPackageFilter()
        }
    }

    fun selectedPackages(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_ALLOWED_PACKAGES, emptySet())
            ?.toSet() ?: emptySet()

    fun isAllowed(context: Context, packageName: String?): Boolean =
        !packageName.isNullOrBlank() && packageName in selectedPackages(context)

    fun saveSelectedPackages(context: Context, packages: Set<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(KEY_ALLOWED_PACKAGES, packages.toSet())
            .apply()
        JarvisAccessibilityService.refreshPackageFilter()
    }
}
