package com.taksss.carlinkmonitor

import android.app.Application
import android.os.Build

/**
 * 唯一的进程级入口 —— 只干一件事：**赶在 Activity 之前把崩溃捕获装上**。
 *
 * 为什么不让 [DbgActivity] 自己装：Activity 的 `onCreate` 里装已经太晚，
 * 只要它前面任何一步（主题解析、窗口属性、类加载）抛异常，就等于没有任何记录。
 * Application 的 `onCreate` 是能拿到的最早时机。
 *
 * 顺手盖第一个阶段章（[Crash.stage]）：如果下次读到「最后阶段 =
 * Application.onCreate」，说明崩在 Application 自身或更早 —— 那就不是业务代码的问题，
 * 而是清单 / 主题 / 安装层面的事，排查方向完全不同。
 */
class DbgApp : Application() {

    override fun onCreate() {
        super.onCreate()
        Crash.stage(this, "Application.onCreate")
        Crash.install(this)
        // 给「强杀车联组件」那条自救路径一个上下文（见 CarPlusLauncher.killBackground）
        CarPlusLauncher.attach(this)
        // 日志**默认就记录**，和调试开关无关：用户在没开调试的时候撞上问题，
        // 日志也得在手上（导出就是现场）。调试开关只管界面上显示多少东西。
        // 开销：后台线程每秒批量刷一次、单文件 1MB 上限、最多 5 个文件。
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
