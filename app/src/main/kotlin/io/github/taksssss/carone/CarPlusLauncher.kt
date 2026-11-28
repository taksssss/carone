package io.github.taksssss.carone

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager

/**
 * 拉起厂商车联/互联 App，七条通道由它自己监听，我们不 bind、不 hook。
 * 四家包名与入口不同（OPPO/小米/vivo/荣耀）；后两家需在厂商页面点连接，故提供 [openVendorSettings] 兜底。
 * 包可见性：Android 11 起不声明 <queries> 时 getPackageInfo 一律抛 NameNotFoundException。
 */
object CarPlusLauncher {

    /** Car+ 本体（ColorOS 自带）。 */
    const val PKG_CAR_PLUS = "com.oplus.ocar"
    const val ACTIVITY_CARLIFE = "com.oplus.ocar.CarlifeActivity"

    /** 七通道由 OPPO 定制的 com.baidu.carlife.oppo 提供；原版 com.baidu.carlife 无关，不要探。 */
    const val PKG_CARLIFE_OPPO = "com.baidu.carlife.oppo"

    /** 应用上下文，供 [killBackground] 使用。 */
    @Volatile
    private var appCtx: Context? = null

    @JvmStatic
    fun attach(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    /** 显式组件：包名+类名+可选 action/extra；vivo WLAN 页必须带 CARLIFE_WLAN action。 */
    data class Comp(
        val pkg: String,
        val cls: String,
        val extras: Array<Pair<String, Int>> = emptyArray(),
        val action: String? = null
    )

    /** 一家厂商互联 App 的全部入口。 */
    data class Vendor(
        val name: String,
        val pkg: String,
        /** 拉起互联界面的候选组件，按优先级；也可能用包自己的 launchIntent。 */
        val launch: List<Comp>,
        /** 「去设置」的候选组件，按优先级。 */
        val settings: List<Comp>,
        /** 辅助包（装了其中任一个就算这家在，如 vivo 的 car.networking）。 */
        val alsoPkgs: List<String> = emptyList()
    ) {
        fun asIntent(c: Comp): Intent {
            val i = Intent()
            i.component = ComponentName(c.pkg, c.cls)
            if (c.action != null) {
                i.action = c.action
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            for (e in c.extras) {
                i.putExtra(e.first, e.second)
            }
            return i
        }

        fun launchIntent(ctx: Context): Intent? =
            ctx.packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    // 档位值取自 VendorDetect，与 Prefs 落盘值同源。
    private const val M_PLUS = VendorDetect.MODE_OPLUS
    private const val M_PEER = VendorDetect.MODE_PEER
    private const val M_XIAOMI = VendorDetect.MODE_XIAOMI
    private const val M_VIVO = VendorDetect.MODE_VIVO
    private const val M_HONOR = VendorDetect.MODE_HONOR

    private val VENDORS: Map<Int, Vendor> = mapOf(
        M_PLUS to Vendor(
            name = "Car+ 车联",
            pkg = PKG_CAR_PLUS,
            launch = listOf(Comp(PKG_CAR_PLUS, ACTIVITY_CARLIFE)),
            settings = listOf(
                Comp(
                    PKG_CAR_PLUS, "com.oplus.ocar.settings.connect.ConnectTypeRouteActivity",
                    arrayOf("protocol_type" to 3, "connect_type" to 1)
                ),
                Comp(
                    PKG_CAR_PLUS, "com.oplus.ocar.settings.connect.WirelessConnectGuideActivity",
                    arrayOf("type" to 3, "connect_type" to 1)
                )
            ),
            alsoPkgs = listOf(PKG_CARLIFE_OPPO)
        ),
        M_XIAOMI to Vendor(
            name = "CarWith",
            pkg = "com.miui.carlink",
            // 走 CarLife ADB 入口；机型没这个组件就退回主界面。
            launch = listOf(Comp("com.miui.carlink", "com.miui.carlink.castfwk.usb.CarlifeAdbActivity")),
            settings = listOf(Comp("com.carwith.launcher", "com.carwith.launcher.settings.phone.UCarScreenSettingsActivity")),
            alsoPkgs = listOf("com.carwith.launcher")
        ),
        M_VIVO to Vendor(
            name = "Jovi InCar",
            pkg = "com.vivo.carlauncher",
            // 带 CARLIFE_WLAN action 直达 WLAN 直连页；组件不存在时退回主界面。
            launch = listOf(
                Comp(
                    "com.vivo.carlauncher",
                    "com.vivo.connectguide.activity.connect.CarLifeWlanConnectActivity",
                    action = "vivo.carlauncher.intent.action.CARLIFE_WLAN"
                )
            ),
            settings = listOf(Comp("com.vivo.carlauncher", "com.vivo.carlauncher.setting.phone.JoviInCarSettingActivity")),
            alsoPkgs = listOf("com.vivo.car.networking")
        ),
        M_HONOR to Vendor(
            name = "荣耀车联",
            pkg = "com.hihonor.auto",
            // 两个候选按顺序校验 enabled/exported/权限，都不行再退主界面。
            launch = listOf(
                Comp("com.hihonor.auto", "com.hihonor.auto.settings.ManagerActivity"),
                Comp("com.hihonor.auto", "com.hihonor.auto.SupportCarListActivity")
            ),
            settings = listOf(Comp("com.hihonor.auto", "com.hihonor.auto.settings.ManagerActivity")),
            alsoPkgs = listOf("com.baidu.carlife.honor")
        )
    )

    @JvmStatic
    fun vendor(mode: Int): Vendor? = VENDORS[mode]

    @JvmStatic
    fun vendorName(mode: Int): String = VENDORS[mode]?.name ?: "厂商互联 App"

    /** 这家装了没：主包或任一辅助包出现就算在（辅助包是某些 ROM 上的真实入口）。 */
    @JvmStatic
    fun hasVendor(ctx: Context, mode: Int): Boolean {
        val v = VENDORS[mode] ?: return false
        val pkgs = ArrayList<String>()
        pkgs.add(v.pkg)
        pkgs.addAll(v.alsoPkgs)
        for (pkg in pkgs) {
            if (installed(ctx, pkg)) {
                return true
            }
        }
        return false
    }

    private fun installed(ctx: Context, pkg: String): Boolean = try {
        ctx.packageManager.getApplicationInfo(pkg, 0)
        true
    } catch (e: Throwable) {
        false
    }

    /** Intent 是否真能起来：组件存在、enabled、exported 且权限已授予（只靠 resolveActivity 不够）。 */
    private fun canStart(ctx: Context, intent: Intent): Boolean = try {
        val ai: ActivityInfo? = intent.resolveActivityInfo(ctx.packageManager, 0)
        if (ai == null || !ai.enabled || !ai.exported) {
            false
        } else if (ai.applicationInfo != null && !ai.applicationInfo.enabled) {
            false
        } else {
            val perm = ai.permission
            if (perm == null) {
                true
            } else {
                ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
            }
        }
    } catch (e: Throwable) {
        false
    }

    /** @return true 表示已发出 Intent（不代表已在厂商页面完成连接）。 */
    @JvmStatic
    fun launchVendor(ctx: Context, mode: Int): Boolean {
        val v = VENDORS[mode] ?: return false
        val candidates = ArrayList<Intent>()
        for (c in v.launch) {
            candidates.add(v.asIntent(c))
        }
        v.launchIntent(ctx)?.let { candidates.add(it) }
        for (intent in candidates) {
            if (canStart(ctx, intent)) {
                return try {
                    ctx.startActivity(intent)
                    AppLog.i("Link", "Launched " + v.name + " (" + intent.component + ")")
                    true
                } catch (e: Throwable) {
                    AppLog.w("Link", "Failed to launch " + v.name + ": " + e.javaClass.simpleName)
                    false
                }
            }
        }
        AppLog.w("Link", "No startable " + v.name + " component (installed=" + hasVendor(ctx, mode) + ")")
        return false
    }

    /** 跳厂商互联设置页：专用设置 Activity → 厂商主界面 → 系统设置 → false。 */
    @JvmStatic
    fun openVendorSettings(ctx: Context, mode: Int): Boolean {
        val v = VENDORS[mode]
        val candidates = ArrayList<Intent>()
        if (v != null) {
            for (c in v.settings) {
                candidates.add(v.asIntent(c))
            }
            v.launchIntent(ctx)?.let { candidates.add(it) }
        }
        val sys = Intent(android.provider.Settings.ACTION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        candidates.add(sys)
        for (intent in candidates) {
            // 系统设置一定可解析，但仍走 canStart 保持一致（个别车机裁掉了设置 App）
            if (canStart(ctx, intent)) {
                try {
                    ctx.startActivity(intent)
                    AppLog.i("Link", "Opened settings for " + vendorName(mode)
                            + " (" + intent.component + ")")
                    return true
                } catch (e: Throwable) {
                    // 这个候选起不来，换下一个（不直接 return，让兜底链继续走）
                    AppLog.w("Link", "Failed to open settings: " + e.javaClass.simpleName)
                }
            }
        }
        return false
    }

    /**
     * 强杀 Car+ 后台进程：上一轮会话没收干净时它会继续占着七端口，只能杀掉重启。
     * 只杀后台进程（KILL_BACKGROUND_PROCESSES 权限），调用时它正好在后台。
     * @return 是否发出请求（不保证系统执行）
     */
    @JvmStatic
    fun killBackground(reason: String): Boolean {
        val ctx = appCtx ?: return false
        return try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            if (am == null) {
                false
            } else {
                am.killBackgroundProcesses(PKG_CAR_PLUS)
                AppLog.w("Car+", "Killed the Car+ background process (" + reason + "): it kept the "
                        + "previous session open and would not listen again until restarted")
                true
            }
        } catch (e: Throwable) {
            AppLog.w("Car+", "Could not kill Car+ (" + reason + "): " + e.javaClass.simpleName
                    + " / " + e.message)
            false
        }
    }

    @JvmStatic
    fun hasCarPlus(ctx: Context): Boolean = try {
        ctx.packageManager.getActivityInfo(
            ComponentName(PKG_CAR_PLUS, ACTIVITY_CARLIFE), 0
        )
        true
    } catch (e: Throwable) {
        false
    }

    /** @return true 表示已发出 Intent（不代表已在厂商页面完成连接）。 */
    @JvmStatic
    fun launch(ctx: Context): Boolean {
        if (!hasCarPlus(ctx)) {
            AppLog.w(
                "Car+", "Cannot find $PKG_CAR_PLUS/$ACTIVITY_CARLIFE" +
                    " (this path requires ColorOS with Car+)"
            )
            return false
        }
        return try {
            val i = Intent()
            i.component = ComponentName(PKG_CAR_PLUS, ACTIVITY_CARLIFE)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            AppLog.i("Car+", "Launched $ACTIVITY_CARLIFE (" + describe(ctx) + ")")
            true
        } catch (e: Throwable) {
            AppLog.e("Car+", "Failed to launch Car+", e)
            false
        }
    }

    /** 一行说清两个包的安装情况，直接进启动日志。 */
    @JvmStatic
    fun describe(ctx: Context): String =
        "Car+ " + version(ctx, PKG_CAR_PLUS) +
            " / 车联组件 " + version(ctx, PKG_CARLIFE_OPPO)

    @JvmStatic
    fun version(ctx: Context, pkg: String): String = try {
        val pi = ctx.packageManager.getPackageInfo(pkg, 0)
        pi.versionName + "(" + pi.longVersionCode + ")"
    } catch (e: PackageManager.NameNotFoundException) {
        "未安装"
    } catch (e: Throwable) {
        "查询失败"
    }

    /** CarLife 界面所在的 Activity（仅用于日志，方便确认拉起来的是哪一个）。 */
    @JvmStatic
    fun carlifeActivityName(ctx: Context): String? = try {
        ctx.packageManager.getActivityInfo(
            ComponentName(PKG_CAR_PLUS, ACTIVITY_CARLIFE), 0
        ).name
    } catch (e: Throwable) {
        null
    }
}
