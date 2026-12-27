package com.editerya.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.Locale

enum class OemAppLaunchKind {
    NONE,
    HONOR_HUAWEI,
    XIAOMI,
    OPPO_REALME_ONEPLUS,
    VIVO_IQOO,
    ASUS,
    MEIZU
}

data class OemAppLaunchTarget(
    val kind: OemAppLaunchKind,
    val component: ComponentName
)

/**
 * Detects genuine OEM App Launch / Auto-Start background management screens using PackageManager
 * resolution so the "App Launch" setup step is ONLY shown on phones that actually ship one
 * (Honor/Huawei, Xiaomi/Redmi/POCO, OPPO/Realme/OnePlus, Vivo/iQOO, Asus, Meizu) — never on
 * Pixel, Samsung One UI, Sony, Motorola, Nothing, or AOSP devices where Android Battery
 * Optimization alone governs background execution.
 */
object OemBackgroundSupport {

    private val CANDIDATES: List<OemAppLaunchTarget> = listOf(
        // Honor MagicOS
        OemAppLaunchTarget(
            OemAppLaunchKind.HONOR_HUAWEI,
            ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
        ),
        OemAppLaunchTarget(
            OemAppLaunchKind.HONOR_HUAWEI,
            ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.appcontrol.activity.StartupAppControlActivity")
        ),
        OemAppLaunchTarget(
            OemAppLaunchKind.HONOR_HUAWEI,
            ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.optimize.process.ProtectActivity")
        ),
        // Huawei EMUI / HarmonyOS
        OemAppLaunchTarget(
            OemAppLaunchKind.HONOR_HUAWEI,
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")
        ),
        OemAppLaunchTarget(
            OemAppLaunchKind.HONOR_HUAWEI,
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity")
        ),
        OemAppLaunchTarget(
            OemAppLaunchKind.HONOR_HUAWEI,
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity")
        ),
        // Xiaomi / Redmi / POCO (HyperOS / MIUI)
        OemAppLaunchTarget(
            OemAppLaunchKind.XIAOMI,
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
        ),
        // OPPO / Realme / OnePlus (ColorOS / OxygenOS)
        OemAppLaunchTarget(
            OemAppLaunchKind.OPPO_REALME_ONEPLUS,
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")
        ),
        OemAppLaunchTarget(
            OemAppLaunchKind.OPPO_REALME_ONEPLUS,
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity")
        ),
        OemAppLaunchTarget(
            OemAppLaunchKind.OPPO_REALME_ONEPLUS,
            ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")
        ),
        OemAppLaunchTarget(
            OemAppLaunchKind.OPPO_REALME_ONEPLUS,
            ComponentName("com.oplus.battery", "com.oplus.powermanager.fuelgaue.PowerUsageModelActivity")
        ),
        // Vivo / iQOO
        OemAppLaunchTarget(
            OemAppLaunchKind.VIVO_IQOO,
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")
        ),
        OemAppLaunchTarget(
            OemAppLaunchKind.VIVO_IQOO,
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")
        ),
        // Asus
        OemAppLaunchTarget(
            OemAppLaunchKind.ASUS,
            ComponentName("com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity")
        ),
        // Meizu
        OemAppLaunchTarget(
            OemAppLaunchKind.MEIZU,
            ComponentName("com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity")
        )
    )

    fun resolveAppLaunchTarget(context: Context): OemAppLaunchTarget? {
        val pm = context.packageManager ?: return null
        for (candidate in CANDIDATES) {
            val intent = Intent().setComponent(candidate.component)
            // Use flags = 0 (not MATCH_DEFAULT_ONLY) because explicit OEM startup manager
            // activities often omit CATEGORY_DEFAULT in their manifests.
            val resolved = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(0L))
                } else {
                    @Suppress("DEPRECATION")
                    pm.resolveActivity(intent, 0)
                }
            }.getOrNull() ?: continue
            val actInfo = resolved.activityInfo ?: continue
            val perm = actInfo.permission
            val permAllowed = perm.isNullOrBlank() ||
                ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
            if (actInfo.exported && permAllowed) {
                return candidate
            }
        }
        return null
    }

    private fun isPackageInstalled(context: Context, packageName: String): Boolean {
        val pm = context.packageManager ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
            true
        }.getOrDefault(false)
    }

    fun hasOemAppLaunchManager(context: Context): Boolean =
        resolveAppLaunchKind(context) != OemAppLaunchKind.NONE

    fun resolveAppLaunchKind(context: Context): OemAppLaunchKind {
        resolveAppLaunchTarget(context)?.let { return it.kind }
        if (isHonorOrHuaweiDevice() &&
            (isPackageInstalled(context, "com.hihonor.systemmanager") ||
                isPackageInstalled(context, "com.huawei.systemmanager"))
        ) {
            return OemAppLaunchKind.HONOR_HUAWEI
        }
        return OemAppLaunchKind.NONE
    }

    fun buildAppLaunchIntent(context: Context): Intent? {
        val target = resolveAppLaunchTarget(context) ?: return null
        return Intent().apply {
            component = target.component
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun getCurrentInstallTime(context: Context): Long {
        return runCatching {
            val pm = context.packageManager
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            pkgInfo.firstInstallTime.takeIf { it > 0L } ?: 1L
        }.getOrDefault(1L)
    }

    fun isHonorOrHuaweiDevice(): Boolean {
        val mfr = Build.MANUFACTURER.orEmpty().lowercase(Locale.US)
        val brand = Build.BRAND.orEmpty().lowercase(Locale.US)
        return mfr.contains("honor") || mfr.contains("huawei") ||
            brand.contains("honor") || brand.contains("huawei")
    }
}
