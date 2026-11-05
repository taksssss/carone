package com.taksss.carlinkmonitor

/**
 * 构建信息 —— 由 `build.sh` 每次覆盖生成，别手改。
 *
 * 为什么要这么麻烦：之前两次排查都栽在「手机上装的还是旧包，日志里看不出差别」。
 * 所以版本号要同时出现在三个地方 —— **桌面图标名 / 本页标题日志 / 构建时间戳**。
 */
object Ver {

    /** 版本名，与 APK 文件名、桌面图标名一致。 */
    const val VERSION = "0.1.0"

    /** 构建时间戳，精确到分钟。 */
    const val STAMP = "2026-11-06 01:46"
}
