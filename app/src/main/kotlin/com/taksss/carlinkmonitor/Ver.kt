package com.taksss.carlinkmonitor

/**
 * 构建信息 —— 由 `build.sh` 每次覆盖生成，别手改。
 *
 * 版本名和构建时刻要同时出现在两个地方：关于页（读本文件）和启动日志第一行。
 * 排查时先对这两个值，能立刻确认跑的是哪个包，不用去翻 APK 的元数据。
 */
object Ver {

    /** 版本名，与 APK 文件名一致。 */
    const val VERSION = "0.2.0"

    /** 构建时间戳，精确到分钟。 */
    const val STAMP = "2026-11-06 12:09"
}
