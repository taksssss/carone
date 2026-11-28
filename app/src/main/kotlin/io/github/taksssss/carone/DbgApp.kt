package io.github.taksssss.carone

import android.app.Application
import android.os.Build

/**
 * 进程级入口：赶在 Activity 之前装崩溃捕获，并盖第一阶段章。
 * 若最后阶段停在 Application.onCreate，说明问题在清单 / 主题 / 安装层面。
 */
class DbgApp : Application() {

    override fun onCreate() {
        super.onCreate()
        Crash.stage(this, "Application.onCreate")
        Crash.install(this)
        // 给「强杀车联组件」那条自救路径一个上下文
        CarPlusLauncher.attach(this)
        // 按厂商猜一次连接档位，仅从未手动选过时生效
        try {
            val p = Prefs(this)
            if (!p.connModeCustomized()) {
                val guess = Prefs.detectVendorMode(Build.MANUFACTURER, Build.BRAND)
                if (guess != null && guess != p.connMode()) {
                    p.setConnModeAuto(guess)
                    AppLog.i("APP", "Auto-picked connection mode " + Prefs.connModeTag(guess)
                            + " from device " + Build.MANUFACTURER + " " + Build.BRAND)
                }
            }
        } catch (e: Throwable) {
            AppLog.w("APP", "Could not auto-detect connection mode: " + e.javaClass.simpleName)
        }
        // 日志默认就记录，与调试开关无关；开关只管界面显示量
        AppLog.setRecord(true)
        AppLog.i(
            "APP", "Process started " + Ver.STAMP +
                " | " + Build.MANUFACTURER + " " + Build.MODEL +
                " | Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
        )
        if (Crash.readLast(this) != null) {
            AppLog.w(
                "APP", "Previous run crashed at stage " + Crash.stageOf(this) +
                    ", the report is already in the log panel"
            )
        }
    }
}
