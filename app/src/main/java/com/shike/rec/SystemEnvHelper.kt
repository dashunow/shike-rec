package com.shike.rec

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat

data class EnvHealthStatus(
    val hasMic: Boolean,
    val hasNotify: Boolean,
    val hasAccessibility: Boolean,
    val ignoringBattery: Boolean
) {
    val readyCount: Int
        get() = listOf(hasMic, hasNotify, hasAccessibility, ignoringBattery).count { it }

    val isAllReady: Boolean
        get() = readyCount == 4
}

object SystemEnvHelper {
    const val REQ_CODE_RUNTIME_PERMISSIONS = 101

    fun configureSystemBars(activity: Activity) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        val isNight = (activity.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
        controller.isAppearanceLightStatusBars = !isNight
        controller.isAppearanceLightNavigationBars = !isNight
    }

    fun hasRecordPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.ACCESSIBILITY_ENABLED,
            0
        ) == 1
        if (!enabled) return false

        val expected = ComponentName(context, VolumeKeyAccessibilityService::class.java)
        val raw = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(raw)
        while (splitter.hasNext()) {
            val comp = ComponentName.unflattenFromString(splitter.next())
            if (comp == expected) return true
        }
        return false
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun inspectEnvHealth(context: Context): EnvHealthStatus {
        return EnvHealthStatus(
            hasMic = hasRecordPermission(context),
            hasNotify = hasNotificationPermission(context),
            hasAccessibility = isAccessibilityServiceEnabled(context),
            ignoringBattery = isIgnoringBatteryOptimizations(context)
        )
    }

    fun isZeroNetworkPermissionVerified(context: Context): Boolean {
        val pkgInfo = getSelfPackageInfo(context, PackageManager.GET_PERMISSIONS) ?: return false
        val requested = pkgInfo.requestedPermissions ?: return true
        val forbidden = setOf(
            Manifest.permission.INTERNET,
            Manifest.permission.ACCESS_NETWORK_STATE,
            "android.permission.ACCESS_WIFI_STATE"
        )
        return requested.none { it in forbidden }
    }

    fun getAppVersionName(context: Context): String {
        return getSelfPackageInfo(context, 0)?.versionName?.takeIf { it.isNotBlank() } ?: "1.1.2"
    }

    fun getAppVersionDisplay(context: Context): String {
        val pkgInfo = getSelfPackageInfo(context, 0)
        val vName = pkgInfo?.versionName?.takeIf { it.isNotBlank() } ?: "1.1.2"
        val vCode = pkgInfo?.let { PackageInfoCompat.getLongVersionCode(it) } ?: 3L
        return "V$vName (Build $vCode)"
    }

    private fun getSelfPackageInfo(context: Context, flags: Int): PackageInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(flags.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, flags)
            }
        }.getOrNull()
    }

    /**
     * 请求缺失的运行时权限（麦克风 + Android 13+ 通知权限）。
     * @return 若存在缺失权限并发起请求返回 true；若均已授予返回 false。
     */
    fun requestMissingRuntimePermissions(activity: Activity): Boolean {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            return false
        }
        ActivityCompat.requestPermissions(
            activity,
            missing.toTypedArray(),
            REQ_CODE_RUNTIME_PERMISSIONS
        )
        return true
    }

    fun acquirePartialWakeLock(
        context: Context,
        tag: String,
        timeoutMs: Long
    ): PowerManager.WakeLock? {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
        return pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply {
            setReferenceCounted(false)
            acquire(timeoutMs)
        }
    }

    fun releaseWakeLock(wakeLock: PowerManager.WakeLock?) {
        if (wakeLock != null && wakeLock.isHeld) {
            runCatching { wakeLock.release() }
        }
    }
}
