package ai.skydive.agent.permissions

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import ai.skydive.agent.accessibility.SkydiveAccessibilityService
import ai.skydive.agent.overlay.OverlayService
import ai.skydive.agent.service.SkydiveNotificationService

data class SkydivePermissionsState(
    val allFilesAndMedia: Boolean = false,
    val screenControl: Boolean = false,
    val floatingHelper: Boolean = false,
    val microphone: Boolean = false,
    val backgroundAlert: Boolean = false,
    val contacts: Boolean = false,
    val callPhone: Boolean = false,
    val writeSettings: Boolean = false,
    val dndPolicy: Boolean = false,
    val sendSms: Boolean = false,
    val notificationReader: Boolean = false,
    val batteryUnrestricted: Boolean = false,
    val liveScreenShare: Boolean = false,
    val pipFloatingPreferred: Boolean = false
) {
    val screenReady: Boolean
        get() = screenControl || liveScreenShare

    val floatingReady: Boolean
        get() = floatingHelper || pipFloatingPreferred

    val canContinue: Boolean
        get() = if (!ai.skydive.agent.BuildConfig.ENABLE_SCREEN_CONTROL) {
            microphone
        } else {
            screenReady && floatingReady && microphone
        }

    val coreReadyCount: Int
        get() = if (!ai.skydive.agent.BuildConfig.ENABLE_SCREEN_CONTROL) {
            if (microphone) 1 else 0
        } else {
            listOf(screenReady, floatingReady, microphone).count { it }
        }

    val missingCoreLabels: List<String>
        get() = buildList {
            if (ai.skydive.agent.BuildConfig.ENABLE_SCREEN_CONTROL) {
                if (!screenReady) add("Screen Control")
                if (!floatingReady) add("Floating Overlay")
            }
            if (!microphone) add("Microphone")
        }
}

object PermissionChecker {

    private const val EXTRA_FRAGMENT_ARG_KEY = ":settings:fragment_args_key"
    private const val EXTRA_SHOW_FRAGMENT_ARGS = ":settings:show_fragment_args"

    val SESSION_INSTALLER_PACKAGES = listOf(
        "com.mtv.sai",
        "pro.mtv.sai",
        "com.uptodown.installer",
        "com.apkmirror.helper.prod",
        "dev.zwander.installwithoptions"
    )
    private val UNRESTRICTED_INSTALLERS = SESSION_INSTALLER_PACKAGES.toSet() + setOf(
        "com.android.vending",
        "com.android.shell"
    )

    fun checkAll(context: Context): SkydivePermissionsState = SkydivePermissionsState(
        allFilesAndMedia = false,
        screenControl = ai.skydive.agent.BuildConfig.ENABLE_SCREEN_CONTROL && isAccessibilityEnabled(context),
        floatingHelper = ai.skydive.agent.BuildConfig.ENABLE_SCREEN_CONTROL && Settings.canDrawOverlays(context),
        microphone = hasPermission(context, Manifest.permission.RECORD_AUDIO),
        backgroundAlert = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            hasPermission(context, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            true
        },
        contacts = false,
        callPhone = false,
        writeSettings = false,
        dndPolicy = false,
        sendSms = false,
        notificationReader = false,
        batteryUnrestricted = isIgnoringBatteryOptimizations(context),
        liveScreenShare = ai.skydive.agent.BuildConfig.ENABLE_SCREEN_CONTROL &&
            ai.skydive.agent.vision.ScreenShareSessionHub.isActive(),
        pipFloatingPreferred = ai.skydive.agent.BuildConfig.ENABLE_SCREEN_CONTROL &&
            ai.skydive.agent.core.AgentPrefs.isPipFloatingPreferred(context)
    )

    fun hasAllFilesOrMedia(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
            return true
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            hasPermission(context, Manifest.permission.READ_MEDIA_VIDEO) ||
                hasPermission(context, Manifest.permission.READ_MEDIA_IMAGES) ||
                hasPermission(context, Manifest.permission.READ_MEDIA_AUDIO) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    hasPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED))
        } else {
            hasPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    fun isAccessibilityEnabled(context: Context): Boolean {
        if (SkydiveAccessibilityService.instance != null) return true
        val cn = ComponentName(context, SkydiveAccessibilityService::class.java)
        val expectedFull = cn.flattenToString()
        val expectedShort = cn.flattenToShortString()
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.split(':').any { raw ->
            val entry = raw.trim()
            entry.equals(expectedFull, ignoreCase = true) ||
                entry.equals(expectedShort, ignoreCase = true) ||
                (entry.startsWith("${context.packageName}/", ignoreCase = true) &&
                    entry.endsWith("SkydiveAccessibilityService", ignoreCase = true))
        }
    }

    fun isDndPolicyGranted(context: Context): Boolean = runCatching {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.isNotificationPolicyAccessGranted == true
    }.getOrDefault(false)

    fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun Intent.forContext(context: Context): Intent = apply {
        if (context !is android.app.Activity) {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun isRestrictedSideloadInstall(context: Context): Boolean {
        if (!ai.skydive.agent.BuildConfig.ENABLE_SCREEN_CONTROL || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return false
        }
        return runCatching {
            val info = context.packageManager.getInstallSourceInfo(context.packageName)
            val initiating = info.initiatingPackageName
            val installing = info.installingPackageName
            if (info.packageSource == android.content.pm.PackageInstaller.PACKAGE_SOURCE_STORE) {
                return@runCatching false
            }
            if (initiating == null && installing == null) {
                return@runCatching false
            }
            if (Build.VERSION.SDK_INT >= 36) {
                val android16Exempt = setOf(
                    "com.android.vending",
                    "com.android.shell",
                    "dev.zwander.installwithoptions"
                )
                return@runCatching installing !in android16Exempt
            }
            val flaggedFileSource = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                (info.packageSource == android.content.pm.PackageInstaller.PACKAGE_SOURCE_DOWNLOADED_FILE ||
                    info.packageSource == android.content.pm.PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE)
            if (!flaggedFileSource && (installing in UNRESTRICTED_INSTALLERS || initiating in UNRESTRICTED_INSTALLERS)) {
                return@runCatching false
            }
            true
        }.getOrDefault(true)
    }

    fun isAdvancedProtectionActive(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        return runCatching {
            val apm = context.getSystemService(
                android.security.advancedprotection.AdvancedProtectionManager::class.java
            )
            apm?.isAdvancedProtectionEnabled == true
        }.getOrDefault(false)
    }

    fun openSecuritySettings(context: Context) {
        pauseOverlayForSystemSettings(context)
        runCatching {
            context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).forContext(context))
        }.onFailure {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).forContext(context))
            }
        }
    }

    fun openDeveloperOptions(context: Context) {
        pauseOverlayForSystemSettings(context)
        Toast.makeText(
            context,
            "Turn ON Wireless debugging + bottom toggle 'Disable permission monitoring' (or 'Disable system optimization')",
            Toast.LENGTH_LONG
        ).show()
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).forContext(context)
            )
        }.onFailure {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).forContext(context))
            }
        }
    }

    fun isShizukuAppInstalled(context: Context): Boolean =
        runCatching {
            context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        }.getOrNull() != null

    fun openOrInstallShizuku(context: Context) {
        pauseOverlayForSystemSettings(context)
        val launchIntent = runCatching {
            context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        }.getOrNull()
        if (launchIntent != null) {
            launchIntent.forContext(context)
            runCatching { context.startActivity(launchIntent) }
            return
        }
        val marketIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse("market://details?id=moe.shizuku.privileged.api")
        ).forContext(context)
        runCatching { context.startActivity(marketIntent) }.onFailure {
            val webIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api")
            ).forContext(context)
            runCatching { context.startActivity(webIntent) }
        }
    }

    fun isOemHidingRestrictedSettingsMenu(
        sdkInt: Int = Build.VERSION.SDK_INT,
        manufacturer: String = Build.MANUFACTURER.orEmpty(),
        brand: String = Build.BRAND.orEmpty()
    ): Boolean {
        if (sdkInt < 35) return false
        val combined = "$manufacturer $brand".lowercase()
        return combined.contains("oneplus") ||
            combined.contains("oppo") ||
            combined.contains("realme")
    }

    fun findInstalledSessionInstaller(context: Context): String? {
        for (pkg in SESSION_INSTALLER_PACKAGES) {
            val launch = runCatching { context.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull()
            if (launch != null) return pkg
        }
        return null
    }

    fun openOrInstallSessionInstaller(context: Context, preferredPkg: String = "com.mtv.sai") {
        pauseOverlayForSystemSettings(context)
        val launchPkg = when {
            runCatching { context.packageManager.getLaunchIntentForPackage(preferredPkg) }.getOrNull() != null -> preferredPkg
            preferredPkg == "com.mtv.sai" -> findInstalledSessionInstaller(context)
            else -> null
        }
        if (launchPkg != null) {
            val launchIntent = runCatching { context.packageManager.getLaunchIntentForPackage(launchPkg) }.getOrNull()
            if (launchIntent != null) {
                launchIntent.forContext(context)
                Toast.makeText(
                    context,
                    "Select Tomodachi.apk from Downloads to install without restriction",
                    Toast.LENGTH_LONG
                ).show()
                runCatching { context.startActivity(launchIntent) }
                return
            }
        }
        val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$preferredPkg"))
            .forContext(context)
        runCatching { context.startActivity(marketIntent) }.onFailure {
            val webIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://play.google.com/store/apps/details?id=$preferredPkg")
            ).forContext(context)
            runCatching { context.startActivity(webIntent) }
        }
    }

    fun openAppInfoForCleanUninstall(context: Context) {
        Toast.makeText(
            context,
            "Tap Uninstall here first to clear Chrome's restriction, then install Tomodachi.apk inside SAI / APK Installer",
            Toast.LENGTH_LONG
        ).show()
        openAppInfoSettings(context)
    }

    /**
     * Suspends Tomodachi's floating overlay before opening sensitive system Settings screens so Android's
     * tapjacking protection ("an app is obscuring a permission request") never blocks the
     * Accessibility switch or App Info restricted-settings menu.
     */
    fun pauseOverlayForSystemSettings(context: Context) {
        if (ai.skydive.agent.BuildConfig.ENABLE_SCREEN_CONTROL) {
            OverlayService.stop(context.applicationContext)
        }
    }

    fun buildAccessibilitySettingsIntent(context: Context): Intent {
        val componentKey = ComponentName(context, SkydiveAccessibilityService::class.java).flattenToString()
        val args = Bundle().apply {
            putString(EXTRA_FRAGMENT_ARG_KEY, componentKey)
        }
        return Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            forContext(context)
            putExtra(EXTRA_FRAGMENT_ARG_KEY, componentKey)
            putExtra(EXTRA_SHOW_FRAGMENT_ARGS, args)
        }
    }

    fun openAllFilesSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(intent) }.onFailure {
                runCatching {
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
        }
    }

    fun openAccessibilitySettings(context: Context) {
        if (!isAccessibilityEnabled(context)) {
            pauseOverlayForSystemSettings(context)
        }
        val deepLinkOk = runCatching {
            context.startActivity(buildAccessibilitySettingsIntent(context))
            true
        }.getOrDefault(false)
        if (!deepLinkOk) {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .forContext(context)
                )
            }
        }
    }

    fun openOverlaySettings(context: Context) {
        if (!Settings.canDrawOverlays(context)) {
            pauseOverlayForSystemSettings(context)
        }
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                ).forContext(context)
            )
        }.onFailure {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).forContext(context)
                )
            }
        }
    }

    fun openWriteSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    fun openDndSettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    fun openNotificationReaderSettings(context: Context) {
        SkydiveNotificationService.openSettings(context)
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)

    fun openBatteryOptimizationSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }.onFailure {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    fun openAppInfoSettings(context: Context) {
        if (!isAccessibilityEnabled(context)) {
            pauseOverlayForSystemSettings(context)
        }
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                ).forContext(context)
            )
        }
    }
}
