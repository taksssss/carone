package io.github.taksssss.carone

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.SystemClock

/**
 * 车机蓝牙连上（ACTION_ACL_CONNECTED）→ 触发自动接收，不抢前台。
 * Android 12+ 需要 BLUETOOTH_CONNECT 运行时权限，无权限则安静不注册，不影响手动连接流程。
 */
object BluetoothAutoLink {
    private const val TAG = "AutoLink"
    private const val DEBOUNCE_MS = 5_000L

    private var receiver: BroadcastReceiver? = null
    private var lastTriggerAt = 0L

    /** @return true 表示真的注册上了；false 表示没权限或系统不支持。 */
    @JvmStatic
    fun register(ctx: Context, onCarBluetooth: () -> Unit): Boolean {
        if (receiver != null) {
            return true
        }
        if (ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
            != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            AppLog.i(TAG, "Bluetooth auto-link not registered (BLUETOOTH_CONNECT not granted)")
            return false
        }
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (BluetoothDevice.ACTION_ACL_CONNECTED != intent.action) {
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastTriggerAt < DEBOUNCE_MS) {
                    return
                }
                lastTriggerAt = now
                val dev: BluetoothDevice? = try {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                } catch (t: Throwable) {
                    val ignored = t
                    null
                }
                AppLog.i(TAG, "Car Bluetooth connected ("
                        + (dev?.address ?: "unknown") + ") - auto receive triggered")
                try {
                    onCarBluetooth()
                } catch (t: Throwable) {
                    AppLog.w(TAG, "Auto receive callback failed: " + t.javaClass.simpleName)
                }
            }
        }
        val filter = IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                ctx.registerReceiver(r, filter)
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "Cannot register Bluetooth receiver: " + t.javaClass.simpleName)
            return false
        }
        receiver = r
        AppLog.i(TAG, "Bluetooth auto-link registered")
        return true
    }

    @JvmStatic
    fun unregister(ctx: Context) {
        val r = receiver ?: return
        receiver = null
        try {
            ctx.unregisterReceiver(r)
        } catch (t: Throwable) {
            val ignored = t
        }
    }
}
