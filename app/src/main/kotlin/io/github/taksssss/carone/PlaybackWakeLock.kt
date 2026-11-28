package io.github.taksssss.carone

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/**
 * 浏览器模式播放期间的唤醒锁：CPU（PARTIAL_WAKE_LOCK）+ WiFi（低延迟 WifiLock）各一份。
 * 生命周期跟随 WebSocket 客户端数而非 Activity 前后台；最后一路断开后延迟 5s 释放。
 */
object PlaybackWakeLock {
    private const val TAG = "WAKE"

    private const val RELEASE_DELAY_MS = 5000L

    private val handler = Handler(Looper.getMainLooper())
    private val releaseTask = Runnable { releaseNow() }

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var cpu: PowerManager.WakeLock? = null

    @Volatile
    private var wifi: WifiManager.WifiLock? = null

    @Volatile
    var held: Boolean = false
        private set

    /** 起浏览器服务前调一次；存 applicationContext，不受 Activity 重建影响。 */
    fun bind(ctx: Context) {
        appCtx = ctx.applicationContext
    }

    /** 幂等：多路页面同时播也只有一份锁。 */
    @Synchronized
    fun acquire() {
        handler.removeCallbacks(releaseTask)
        if (held) {
            return
        }
        val ctx = appCtx ?: run {
            AppLog.w(TAG, "Acquire before bind - no wake lock taken")
            return
        }
        var c: PowerManager.WakeLock? = null
        var w: WifiManager.WifiLock? = null
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            c = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "carone:playback")
            // 不引用计数：acquire/release 严格一对一
            c?.setReferenceCounted(false)
            c?.acquire()
        } catch (t: Throwable) {
            AppLog.w(TAG, "CPU wake lock failed: " + t.javaClass.simpleName)
            quietRelease(c)
            c = null
        }
        try {
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            w = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                    "carone:playback")
            w?.setReferenceCounted(false)
            w?.acquire()
        } catch (t: Throwable) {
            AppLog.w(TAG, "WiFi lock failed: " + t.javaClass.simpleName)
            quietRelease(w)
            w = null
        }
        cpu = c
        wifi = w
        if (c != null || w != null) {
            held = true
            AppLog.i(TAG, "Playback wake lock acquired (cpu=" + (c != null)
                    + " wifi=" + (w != null) + ")")
        }
    }

    /** 最后一路页面断开：延迟释放，给刷新/重连留空窗。 */
    fun releaseSoon() {
        handler.removeCallbacks(releaseTask)
        handler.postDelayed(releaseTask, RELEASE_DELAY_MS)
    }

    /** 停止浏览器服务 / 退出应用时立即释放。 */
    @Synchronized
    fun releaseNow() {
        handler.removeCallbacks(releaseTask)
        if (!held) {
            return
        }
        val c = cpu
        val w = wifi
        cpu = null
        wifi = null
        held = false
        quietRelease(c)
        quietRelease(w)
        AppLog.i(TAG, "Playback wake lock released")
    }

    private fun quietRelease(l: PowerManager.WakeLock?) {
        if (l == null) {
            return
        }
        try {
            l.release()
        } catch (t: Throwable) {
            AppLog.w(TAG, "CPU wake lock release failed: " + t.javaClass.simpleName)
        }
    }

    private fun quietRelease(l: WifiManager.WifiLock?) {
        if (l == null) {
            return
        }
        try {
            l.release()
        } catch (t: Throwable) {
            AppLog.w(TAG, "WiFi lock release failed: " + t.javaClass.simpleName)
        }
    }
}
