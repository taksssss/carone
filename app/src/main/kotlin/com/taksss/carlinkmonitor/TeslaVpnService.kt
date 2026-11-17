package com.taksss.carlinkmonitor

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import java.net.NetworkInterface

/**
 * Tesla 兼容：让一个固定地址（默认 `6.6.6.6`）成为**本机地址**。
 *
 * ## 它要解决的是哪一步
 *
 * 有的车机浏览器被限制成只能访问一个固定地址（Tesla 上是 `6.6.6.6`），而手机在
 * 热点网段里是 `192.168.x.x` —— 车机照着那个地址打过来，手机的网卡上根本没有它，
 * 包进来就被丢了。
 *
 * ## 怎么做到不需要 root
 *
 * 用公开的 [VpnService.Builder] 建一个 tun，把 `6.6.6.6/32` 加在**地址**上、
 * 同时加一条 `6.6.6.6/32` 的路由。这一步只是让内核认为「这是我自己拥有的地址」，
 * 于是发往 `6.6.6.6:5678` 的连接会走本地投递，落到监听 `0.0.0.0` 的那个 socket 上。
 *
 * **tun 上不挂任何读线程**，也不给默认路由：没有任何流量真的被 VPN 转发出去，
 * `allowBypass()` 也开着。它唯一的作用就是「这块地址归我」。
 *
 * 再建第二个 tun（[PLACEHOLDER_ADDRESS]）是跟着 wheelplay 的做法：Android 同一用户
 * 只允许一个「活动 VPN」，后建立的会把前一个挤成非活动接口，但**地址仍然留在接口上**。
 * 这样我们的第一个 tun 不会被别的 VPN 接管，也不会去抢系统的 VPN 槽位语义。
 *
 * ## 和 http 无关
 *
 * 车机那边照样用 **https**（自签证书点一次「继续前往」）。实测 Tesla 车机浏览器
 * 接受这一步，所以这里不需要明文通道，也就没有「非安全上下文拿不到 WebCodecs」
 * 那类问题 —— 页面走的还是同一条 WebCodecs 链路。
 *
 * ## 已知边界
 *
 * - 占了本用户的 VPN 槽位，不能和真正的 VPN 同时用（系统限制）。
 * - `6.6.6.6` 是公网地址形式：地址/路由一旦被系统回收，客户端的包可能发往上游。
 *   所以 [running] 靠 [hasAddress] 实测，不看「配置过了」这件事。
 * - 部分 ROM 会在热点侧丢弃发往非本网段地址的包，这种机器上本模式无效。
 */
class TeslaVpnService : VpnService() {

    private var anchor: ParcelFileDescriptor? = null
    private var anchorCopy: ParcelFileDescriptor? = null
    private var placeholder: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            closeAll()
            stopSelf()
            return START_NOT_STICKY
        }
        val addr = intent?.getStringExtra(EXTRA_ADDRESS) ?: DEFAULT_ADDRESS
        apply(addr)
        return START_NOT_STICKY
    }

    private fun apply(addr: String) {
        try {
            // **换地址必须先拆再建**：tun 上的地址是一次性建立的，就地改只会
            // 保留旧的那一个 —— 现场表现就是「改了地址、一直提示正在配置」。
            // 服务还没停干净时也会走到这里（连续两次 startService），所以判据用
            // 「当前地址 / 有没有 anchor」，而不是「服务是不是刚起来」。
            if (anchor == null || address != addr) {
                closeAll()
            }
            if (anchor == null) {
                val a = establish(addr) ?: throw IllegalStateException("establish() returned null")
                anchor = a
                // 两份 FD：系统在切换 VPN 时可能关掉其中一个，只要还有一个接口就还在
                anchorCopy = a.dup()
            }
            if (placeholder == null) {
                placeholder = establish(PLACEHOLDER_ADDRESS)
            }
            val present = hasAddress(addr)
            address = if (present) addr else null
            running = present
            if (present) {
                // 端口由浏览器模式的设置决定，这里不猜（日志里那份可能是旧值）
                AppLog.i("WEB", "Tesla compat: " + addr + " is a local address now")
            } else {
                AppLog.w("WEB", "Tesla compat: the system did not keep " + addr
                        + " as a local address")
            }
        } catch (t: Throwable) {
            AppLog.w("WEB", "Tesla compat failed: " + t.javaClass.simpleName
                    + (t.message?.let { ": " + it } ?: ""))
            closeAll()
            stopSelf()
        }
    }

    /**
     * 建一个「只有地址、没有流量」的 tun。
     *
     * `allowFamily` 两个都开：只允许 IPv4 时，个别 ROM 会把接口标记成 IPv6 不可用。
     * `allowBypass` 让其它应用能绕过这个 VPN（我们本来就没转发）。
     */
    private fun establish(addr: String): ParcelFileDescriptor? =
        Builder()
            .setSession("车联小屏 Tesla 兼容")
            .allowFamily(OsConstants.AF_INET)
            .allowFamily(OsConstants.AF_INET6)
            .allowBypass()
            .addAddress(addr, 32)
            .addRoute(addr, 32)
            .establish()

    /** 地址是不是真的出现在某个网卡上。**故意不看 isUp**：anchor 接口本来就是 DOWN 的。 */
    private fun hasAddress(addr: String): Boolean {
        return try {
            val all = NetworkInterface.getNetworkInterfaces() ?: return false
            for (nif in all) {
                for (a in nif.inetAddresses) {
                    if (a.hostAddress == addr) {
                        return true
                    }
                }
            }
            false
        } catch (t: Throwable) {
            // 取网卡列表在某些 ROM 上会抛 SecurityException，那就当没有
            val ignored = t
            false
        }
    }

    override fun onRevoke() {
        // 用户撤掉了 VPN 授权：清干净，别留一个半死的接口
        AppLog.w("WEB", "Tesla compat: VPN permission revoked")
        closeAll()
        running = false
        address = null
        stopSelf()
    }

    override fun onDestroy() {
        closeAll()
        super.onDestroy()
    }

    private fun closeAll() {
        closeQuietly(anchor)
        anchor = null
        closeQuietly(anchorCopy)
        anchorCopy = null
        closeQuietly(placeholder)
        placeholder = null
        running = false
    }

    private fun closeQuietly(fd: ParcelFileDescriptor?) {
        if (fd == null) {
            return
        }
        try {
            fd.close()
        } catch (t: Throwable) {
            // 已经被系统关掉会抛，正常
            val ignored = t
        }
    }

    companion object {
        /** 车机浏览器要求的固定地址。 */
        const val DEFAULT_ADDRESS = "6.6.6.6"

        /** 第二个 tun 的地址：只为了把「活动 VPN」让出去，不承载任何流量。 */
        private const val PLACEHOLDER_ADDRESS = "192.168.229.229"

        private const val ACTION_START = "com.taksss.carlinkmonitor.TESLA_START"
        private const val ACTION_STOP = "com.taksss.carlinkmonitor.TESLA_STOP"
        private const val EXTRA_ADDRESS = "address"

        /** 地址现在真的在某个网卡上。UI 只认这个，不认「开关是开的」。 */
        @Volatile
        var running = false
            private set

        @Volatile
        var address: String? = null
            private set

        /** 需要用户授权时返回一个必须 startActivityForResult 的 Intent，否则 null。 */
        fun requestPermission(ctx: Context): Intent? = VpnService.prepare(ctx)

        fun start(ctx: Context, addr: String = DEFAULT_ADDRESS) {
            val i = Intent(ctx, TeslaVpnService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_ADDRESS, addr)
            try {
                ctx.startService(i)
            } catch (t: Throwable) {
                AppLog.w("WEB", "Cannot start Tesla compat service: " + t.javaClass.simpleName)
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.startService(Intent(ctx, TeslaVpnService::class.java).setAction(ACTION_STOP))
            } catch (t: Throwable) {
                AppLog.w("WEB", "Cannot stop Tesla compat service: " + t.javaClass.simpleName)
            }
            running = false
            address = null
        }
    }
}
