package ai.skydive.agent.permissions

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.provider.Settings
import ai.skydive.agent.BuildConfig
import ai.skydive.agent.accessibility.SkydiveAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

object ShizukuPermissionUnlocker {

    const val SHIZUKU_PERMISSION_REQUEST_CODE = 4730

    enum class ShizukuReadyState {
        NOT_INSTALLED,
        INSTALLED_NOT_RUNNING,
        RUNNING_NEEDS_PERMISSION,
        READY
    }

    sealed class ShizukuUnlockOutcome {
        data object FullyEnabled : ShizukuUnlockOutcome()
        data object OverlayEnabledNeedsManualAccessibilityToggle : ShizukuUnlockOutcome()
        data object BlockedByAdvancedProtection : ShizukuUnlockOutcome()
        data class BlockedByOemPermissionMonitoring(val detail: String) : ShizukuUnlockOutcome()
        data class Error(val message: String) : ShizukuUnlockOutcome()
    }

    fun queryState(context: Context): ShizukuReadyState {
        if (!BuildConfig.ENABLE_SCREEN_CONTROL) return ShizukuReadyState.NOT_INSTALLED
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (alive) {
            val granted = runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            return if (granted) {
                ShizukuReadyState.READY
            } else {
                ShizukuReadyState.RUNNING_NEEDS_PERMISSION
            }
        }
        return if (PermissionChecker.isShizukuAppInstalled(context)) {
            ShizukuReadyState.INSTALLED_NOT_RUNNING
        } else {
            ShizukuReadyState.NOT_INSTALLED
        }
    }

    fun mergeEnabledAccessibilityServices(existing: String?, component: String): String {
        val shortTarget = ComponentName.unflattenFromString(component)?.flattenToShortString()
        val kept = existing.orEmpty()
            .split(':')
            .map { it.trim() }
            .filter { entry ->
                entry.isNotEmpty() &&
                    !entry.equals("null", ignoreCase = true) &&
                    !entry.equals(component, ignoreCase = true) &&
                    (shortTarget == null || !entry.equals(shortTarget, ignoreCase = true))
            }
        return (kept + component).joinToString(":")
    }

    suspend fun unlockAndEnableAll(context: Context): ShizukuUnlockOutcome = withContext(Dispatchers.IO) {
        if (PermissionChecker.isAdvancedProtectionActive(context)) {
            return@withContext ShizukuUnlockOutcome.BlockedByAdvancedProtection
        }
        val pkg = context.packageName
        if (!Regex("^[a-zA-Z0-9_.]+$").matches(pkg)) {
            return@withContext ShizukuUnlockOutcome.Error("Invalid package name")
        }
        val cn = ComponentName(context, SkydiveAccessibilityService::class.java).flattenToString()
        val currentServices = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        }.getOrNull()
        val mergedServices = mergeEnabledAccessibilityServices(currentServices, cn)
        if (!mergedServices.all { it.isLetterOrDigit() || it in "_./:$" }) {
            return@withContext ShizukuUnlockOutcome.Error("Unsafe accessibility component string")
        }
        val binder = runCatching { Shizuku.getBinder() }.getOrNull()
            ?: return@withContext ShizukuUnlockOutcome.Error("Shizuku is not running")

        val script = buildString {
            append("(cmd appops set $pkg ACCESS_RESTRICTED_SETTINGS allow || appops set $pkg ACCESS_RESTRICTED_SETTINGS allow) 2>&1; ")
            append("(cmd appops set $pkg SYSTEM_ALERT_WINDOW allow || appops set $pkg SYSTEM_ALERT_WINDOW allow) 2>&1; ")
            append("(cmd appops set $pkg BIND_ACCESSIBILITY_SERVICE allow || true) 2>&1; ")
            append("settings put secure enabled_accessibility_services '$mergedServices' 2>&1; ")
            append("settings put secure accessibility_enabled 1 2>&1")
        }

        val combinedOutput = runCatching {
            val service = IShizukuService.Stub.asInterface(binder)
            val proc = service.newProcess(arrayOf("sh", "-c", script), null, null)
            runCatching { proc.outputStream?.close() }
            val (stdout, stderr) = coroutineScope {
                val outD = async(Dispatchers.IO) {
                    runCatching {
                        proc.inputStream?.let { pfd ->
                            ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
                        }.orEmpty()
                    }.getOrDefault("")
                }
                val errD = async(Dispatchers.IO) {
                    runCatching {
                        proc.errorStream?.let { pfd ->
                            ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText() }
                        }.orEmpty()
                    }.getOrDefault("")
                }
                outD.await() to errD.await()
            }
            runCatching { proc.waitFor() }
            listOf(stdout.trim(), stderr.trim()).filter { it.isNotEmpty() }.joinToString("\n")
        }.getOrElse { t ->
            return@withContext ShizukuUnlockOutcome.Error(
                t.message ?: "Failed to execute Shizuku command"
            )
        }

        var overlayOk = false
        var a11yOk = false
        repeat(6) {
            overlayOk = Settings.canDrawOverlays(context)
            a11yOk = SkydiveAccessibilityService.instance != null ||
                PermissionChecker.isAccessibilityEnabled(context)
            if (overlayOk && SkydiveAccessibilityService.instance != null) return@repeat
            delay(250L)
        }
        overlayOk = Settings.canDrawOverlays(context)
        a11yOk = SkydiveAccessibilityService.instance != null ||
            PermissionChecker.isAccessibilityEnabled(context)

        when {
            overlayOk && a11yOk -> ShizukuUnlockOutcome.FullyEnabled
            overlayOk -> ShizukuUnlockOutcome.OverlayEnabledNeedsManualAccessibilityToggle
            combinedOutput.contains("SecurityException", ignoreCase = true) ||
                combinedOutput.contains("permission", ignoreCase = true) ||
                !overlayOk -> ShizukuUnlockOutcome.BlockedByOemPermissionMonitoring(combinedOutput.take(220))
            else -> ShizukuUnlockOutcome.Error(
                combinedOutput.ifBlank { "Shizuku command did not apply changes" }.take(220)
            )
        }
    }
}
