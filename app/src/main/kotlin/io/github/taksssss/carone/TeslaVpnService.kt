package io.github.taksssss.carone

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import java.net.NetworkInterface

/**
 * Tesla 兼容：把固定地址（默认 6.6.6.6）变成「本机地址」。
 * 用 [VpnService.Builder] 建 tun 加 6.6.6.6/32 地址与路由，不转发流量、不挂读线程，只让内核认领该地址。
 * 第二个 tun（[PLACEHOLDER_ADDRESS]）让出「活动 VPN」槽位，防止被别的 VPN 挤掉。
 * 车机仍走 https；占着 VPN 槽位不能与真 VPN 共存，部分 ROM 会丢非本网段包。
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
            // 换地址必须先拆再建：tun 地址一次性建立，就地改会保留旧的。
            // 判据用「当前地址 / 有没有 anchor」，服务没停干净也会走到这里。
            if (anchor == null || address != addr) {
                closeAll()
            }
            if (anchor == null) {
                val a = establish(addr) ?: throw IllegalStateException("establish() returned null")
                anchor = a
                // 两份 FD：切换 VPN 时可能关掉其中一个，留一个接口就还在。
                anchorCopy = a.dup()
            }
            if (placeholder == null) {
                placeholder = establish(PLACEHOLDER_ADDRESS)
            }
            val present = hasAddress(addr)
            address = if (present) addr else null
            running = present
            if (present) {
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

    /** 建只有地址没有流量的 tun；allowFamily 双开避免 ROM 误标 IPv6 不可用。 */
    private fun establish(addr: String): ParcelFileDescriptor? =
        Builder()
            .setSession("CarOne Tesla 兼容")
            .allowFamily(OsConstants.AF_INET)
            .allowFamily(OsConstants.AF_INET6)
            .allowBypass()
            .addAddress(addr, 32)
            .addRoute(addr, 32)
            .establish()

    /** 地址是否真出现在某网卡；故意不看 isUp，anchor 接口本来就是 DOWN。 */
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
            // 某些 ROM 取网卡列表会抛 SecurityException，当没有处理。
            val ignored = t
            false
        }
    }

    override fun onRevoke() {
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
            val ignored = t
        }
    }

    companion object {
        /** 车机浏览器要求的固定地址。 */
        const val DEFAULT_ADDRESS = "6.6.6.6"

        /** 第二个 tun 地址：让出活动 VPN 槽位，不承载流量。 */
        private const val PLACEHOLDER_ADDRESS = "192.168.229.229"

        private const val ACTION_START = "io.github.taksssss.carone.TESLA_START"
        private const val ACTION_STOP = "io.github.taksssss.carone.TESLA_STOP"
        private const val EXTRA_ADDRESS = "address"

        /** 地址现在真的在某个网卡上；UI 只认这个。 */
        @Volatile
        var running = false
            private set

        @Volatile
        var address: String? = null
            private set

        /** 需要授权时返回须 startActivityForResult 的 Intent，否则 null。 */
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
