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
        // 日志记录跟着调试开关走。Application 是进程内最早能读偏好的时机，
        // 先按偏好把闸设上；Activity 拿到 Prefs 后还会校准一次（两边读同一个文件/键）。
        // 读不到就当没开 —— 默认「平时不记录」。
        //
        // 文件名走 Prefs.debugOf()，不在这里硬编码：硬编码过，改一处漏一处的话，
        // 这里读到的永远是默认值，进程重启后调试模式就像「自己关了」。
        AppLog.setRecord(Prefs.debugOf(this))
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
