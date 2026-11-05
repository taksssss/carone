package com.taksss.carlinkmonitor

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager

/**
 * 拉起 Car+ 的原生 CarLife 界面 —— 七条通道由它自己监听起来，我们不 bind、不 hook。
 *
 * **为什么只能「拉起」不能「自己启动车联」**：CarLife 的服务端在车机里，本机这七个
 * 端口是 Car+ 作为**手机侧**建起来给投屏组件用的。Car+ 必须自己走完
 * 「进 CarlifeActivity → 建七通道」这条路，我们除了把它叫到前台、然后连上去，
 * 没有别的插手点。
 *
 * 包可见性：Android 11 起不声明 `<queries>` 或 `QUERY_ALL_PACKAGES`，
 * `getPackageInfo` 会一律抛 NameNotFoundException，于是装着的也被报成「未安装」。
 */
object CarPlusLauncher {

    /** Car+ 本体（ColorOS 自带）。 */
    const val PKG_CAR_PLUS = "com.oplus.ocar"
    const val ACTIVITY_CARLIFE = "com.oplus.ocar.CarlifeActivity"

    /**
     * 车联组件只有一个包名：`com.baidu.carlife.oppo`（OPPO 定制版，七通道由它提供）。
     *
     * 不要再探 `com.baidu.carlife`：那是百度原版 App，跟 Car+ 用的这个组件
     * 没有任何关系，探它只会每轮打一条 NameNotFoundException 的假警报。
     */
    const val PKG_CARLIFE_OPPO = "com.baidu.carlife.oppo"

    @JvmStatic
    fun hasCarPlus(ctx: Context): Boolean = try {
        ctx.packageManager.getActivityInfo(
            ComponentName(PKG_CAR_PLUS, ACTIVITY_CARLIFE), 0
        )
        true
    } catch (e: Throwable) {
        false
    }

    /** @return true 表示已发出 Intent（不代表用户真的点了「连接」）。 */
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
