package com.taksssss.carone

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkInfo
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 仪表投屏的 Wi-Fi Direct 连接层（移植自 CarWithin 的 P2pController）。
 *
 * 为什么不直接按 IP 连：仪表开的是 P2P 热点，IP 每次都变；只有从 P2P 组主身份
 * 核对过设备名/MAC 才拿路由，避免连到同网段的别的设备。
 * 所有 manager 回调与状态都在主线程，route 在身份核对完成前不外泄。
 */
@SuppressLint("MissingPermission")
internal class ClusterP2p(
    private val context: Context,
    private val listener: Listener
) {
    /** 已核对身份的路由；连接期间为 null。 */
    data class Route(
        val name: String,
        val mac: String,
        val iface: String,
        val local: Inet4Address,
        val remote: Inet4Address,
        val network: Network?
    )

    interface Listener {
        fun log(message: String)
        fun peers(list: List<WifiP2pDevice>)
        fun route(route: Route?)
        fun status(message: String, connecting: Boolean)
    }

    private val main = Handler(Looper.getMainLooper())
    private val manager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var channel: WifiP2pManager.Channel? = null
    private var targetName: String? = null
    private var targetMac: String? = null
    private var wantedPattern: String? = null
    private var route: Route? = null
    private var generation = 0
    private var verification = 0
    private var closed = false
    private var connecting = false
    private var awaitingGroup = false

    /** 一次扫描持续 12 秒，期间每 1.5 秒重新发现一次，用户能看到真实的扫描过程。 */
    private var scanUntil = 0L
    private var scanGeneration = 0
    private var scanPeers: List<WifiP2pDevice> = emptyList()
    private val scanTick = object : Runnable {
        override fun run() {
            if (closed || connecting || route != null || scanUntil <= 0L) {
                return
            }
            val left = scanUntil - SystemClock.elapsedRealtime()
            if (left <= 0L) {
                stopScan()
                val message = if (scanPeers.isEmpty()) {
                    "未搜到仪表，点击重新扫描"
                } else {
                    "扫描完成，请选择要连接的仪表"
                }
                listener.log(message)
                listener.status(message, false)
                return
            }
            listener.status("正在扫描仪表…（" + ((left + 999) / 1000) + " 秒）", false)
            discoverOnce(scanGeneration)
            main.postDelayed(this, SCAN_TICK_MS)
        }
    }

    private companion object {
        const val SCAN_WINDOW_MS = 12000L
        const val SCAN_TICK_MS = 1500L
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val enabled = i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) ==
                        WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    listener.log(if (enabled) "P2P 可用" else "P2P 未启用，请检查 Wi-Fi 和系统定位开关")
                    if (!enabled) {
                        fail("请开启 Wi-Fi 后重试")
                    }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> refreshPeers()
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val info = i.getParcelableExtra<NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
                    if (info != null && !info.isConnected) {
                        if (route != null) {
                            fail("P2P 链路已断开")
                        }
                    } else {
                        verify(generation)
                    }
                }
            }
        }
    }

    init {
        if (manager != null) {
            try {
                channel = manager.initialize(context, Looper.getMainLooper()) {
                    channel = null
                    fail("P2P 系统通道已关闭，请重新打开 App")
                }
            } catch (t: Throwable) {
                // 系统 P2P 服务不可用或被厂商裁权限时，initialize 会抛 SecurityException；
                // 这里吞掉并保留 channel=null，让 ready() 报「P2P 服务不可用」，不让主线程闪退。
                listener.log("P2P 初始化失败：" + (t.message ?: t.javaClass.simpleName))
            }
        }
        val f = IntentFilter()
        f.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
        f.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
        f.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, f)
        }
    }

    private fun ready(): Boolean {
        val m = manager
        val ch = channel
        if (closed || m == null || ch == null) {
            listener.log("此设备的 P2P 服务不可用")
            return false
        }
        val permission = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            listener.log("请先授予附近 Wi-Fi / 定位权限")
            return false
        }
        return true
    }

    /** 权限名由 Activity 申请，这里只提供当前系统需要哪一个。 */
    fun requiredPermission(): String = if (Build.VERSION.SDK_INT >= 33) {
        Manifest.permission.NEARBY_WIFI_DEVICES
    } else {
        Manifest.permission.ACCESS_FINE_LOCATION
    }

    /** 一次点击 = 一轮有始有终的扫描；重复点击以最后一次为准。 */
    fun scan() {
        val m = manager
        val ch = channel
        if (connecting || m == null || ch == null || !ready()) {
            return
        }
        stopScan()
        scanGeneration++
        scanUntil = SystemClock.elapsedRealtime() + SCAN_WINDOW_MS
        listener.status("正在扫描 P2P 设备…", false)
        discoverOnce(scanGeneration)
        main.postDelayed(scanTick, SCAN_TICK_MS)
    }

    /** 扫描期间继续发现设备：Android 的 discoverPeers 只启动一次发现，不会持续刷新列表。 */
    private fun discoverOnce(gen: Int) {
        val m = manager
        val ch = channel
        if (closed || gen != scanGeneration || scanUntil <= 0L || m == null || ch == null) {
            return
        }
        m.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (gen == scanGeneration && !closed) {
                    refreshPeers()
                }
            }

            override fun onFailure(reason: Int) {
                val message = "P2P 扫描失败（$reason），请检查 Wi-Fi 和定位开关"
                listener.log(message)
                if (gen == scanGeneration && !connecting && route == null) {
                    stopScan()
                    listener.status(message, false)
                }
            }
        })
    }

    /** 扫描结束/开始连接时收掉轮询，避免迟到的状态回调覆盖连接进度。 */
    private fun stopScan() {
        scanUntil = 0L
        scanGeneration++
        main.removeCallbacks(scanTick)
    }

    private fun refreshPeers() {
        val m = manager
        val ch = channel
        if (closed || m == null || ch == null || !ready()) {
            return
        }
        m.requestPeers(ch) { list ->
            if (closed) {
                return@requestPeers
            }
            val found = ArrayList(list.deviceList)
            scanPeers = found
            // 名字写进日志：便于核对型号正则是否匹配。
            listener.log("P2P 发现 " + found.size + " 台设备："
                + found.joinToString { it.deviceName ?: "?" })
            listener.peers(found)
            if (!connecting && route == null) {
                if (scanUntil > 0L) {
                    // 中间态：还在扫描，不在这里宣告“未搜到”，也不提前说“请选择”。
                    listener.status("正在扫描仪表…（发现 " + found.size + " 台设备）", false)
                } else {
                    listener.status("请选择要连接的仪表", false)
                }
            }
        }
    }

    /** 按型号名前缀过滤，避免把同网段的其它 P2P 设备列出来。 */
    fun candidates(peers: List<WifiP2pDevice>, pattern: String): List<WifiP2pDevice> {
        val re = try {
            Regex(pattern)
        } catch (ignored: Throwable) {
            // 型号常量写错时才抛；写错就一个都不列，不让读线程崩。
            return emptyList()
        }
        return peers.filter { re.matches(it.deviceName.orEmpty()) }
    }

    fun connect(device: WifiP2pDevice, pattern: String, automatic: Boolean) {
        val m = manager
        val ch = channel
        if (m == null || ch == null || connecting || !ready()) {
            return
        }
        val name = device.deviceName ?: return
        val mac = device.deviceAddress ?: return
        if (!Regex(pattern).matches(name)) {
            listener.log("设备名与所选仪表型号不符：${name}")
            return
        }
        if (route != null && route?.mac == mac) {
            return
        }
        stopScan()
        val gen = ++generation
        targetName = name
        targetMac = mac
        wantedPattern = pattern
        invalidate()
        connecting = true
        awaitingGroup = false
        updateStatus(if (automatic) "正在尝试重连上次的仪表…" else "正在查找所选仪表…")
        m.requestGroupInfo(ch) { group ->
            if (!current(gen)) {
                return@requestGroupInfo
            }
            when {
                group == null -> findTarget(gen, SystemClock.elapsedRealtime() + 10000, true)
                matchesGroup(group) -> {
                    awaitingGroup = true
                    verify(gen)
                }
                automatic -> fail("已有其他 P2P 连接，请手动扫描并选择仪表")
                else -> m.removeGroup(ch, action("清理旧组", { findTarget(gen, SystemClock.elapsedRealtime() + 10000, true) }, gen))
            }
        }
        main.postDelayed({
            if (current(gen) && connecting) {
                fail("P2P 连接超时，请检查仪表投屏模式后重试")
                if (ready()) {
                    m.cancelConnect(ch, null)
                }
            }
        }, 30000)
    }

    private fun findTarget(gen: Int, deadline: Long, startDiscovery: Boolean) {
        val m = manager
        val ch = channel
        if (!current(gen) || m == null || ch == null) {
            return
        }
        val mac = targetMac
        val name = targetName
        if (mac == null || name == null) {
            return
        }
        m.requestPeers(ch) { list ->
            if (!current(gen)) {
                return@requestPeers
            }
            for (peer in list.deviceList) {
                if (mac.equals(peer.deviceAddress, ignoreCase = true) && name == peer.deviceName) {
                    startConnect(gen, peer.deviceAddress)
                    return@requestPeers
                }
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                fail("未找到所选仪表，请开启仪表投屏后重试")
                return@requestPeers
            }
            if (startDiscovery) {
                m.discoverPeers(ch, action("扫描仪表", {}, gen))
            }
            main.postDelayed({ findTarget(gen, deadline, false) }, 800)
        }
    }

    private fun startConnect(gen: Int, address: String) {
        val m = manager
        val ch = channel
        if (m == null || ch == null) {
            return
        }
        val config = WifiP2pConfig()
        config.deviceAddress = address
        config.wps.setup = WpsInfo.PBC
        config.groupOwnerIntent = 0
        updateStatus("正在连接 ${targetName ?: "仪表"}，请留意系统提示")
        m.connect(ch, config, action("连接请求", {
            awaitingGroup = true
            verify(gen)
        }, gen))
    }

    private fun matchesGroup(group: WifiP2pGroup): Boolean {
        if (group.isGroupOwner) {
            return false
        }
        val owner = group.owner ?: return false
        val mac = targetMac ?: return false
        val name = targetName ?: return false
        return mac.equals(owner.deviceAddress, ignoreCase = true) &&
            (name == owner.deviceName || name == group.networkName)
    }

    private fun updateStatus(message: String) {
        listener.status(message, connecting)
        listener.log(message)
    }

    private fun fail(message: String) {
        stopScan()
        generation++
        targetName = null
        targetMac = null
        connecting = false
        awaitingGroup = false
        invalidate()
        updateStatus(message)
    }

    private fun current(gen: Int): Boolean = !closed && generation == gen

    private fun verify(gen: Int) {
        val m = manager
        val ch = channel
        if (!awaitingGroup || targetMac == null || m == null || ch == null || !ready()) {
            return
        }
        val check = ++verification
        m.requestConnectionInfo(ch) { info ->
            if (!current(gen) || verification != check) {
                return@requestConnectionInfo
            }
            if (!info.groupFormed) {
                if (route != null) {
                    fail("P2P 链路已断开")
                } else {
                    retryVerification(gen, check)
                }
                return@requestConnectionInfo
            }
            m.requestGroupInfo(ch) { group ->
                if (!current(gen) || verification != check) {
                    return@requestGroupInfo
                }
                if (group == null) {
                    retryVerification(gen, check)
                    return@requestGroupInfo
                }
                if (info.isGroupOwner || !matchesGroup(group)) {
                    fail("P2P 组主身份与所选仪表不符，连接未通过核对")
                    return@requestGroupInfo
                }
                try {
                    val owner = info.groupOwnerAddress
                    if (owner !is Inet4Address) {
                        throw IllegalStateException("未获得仪表 IPv4")
                    }
                    val iface = group.getInterface() ?: throw IllegalStateException("P2P 接口名为空")
                    val ni = NetworkInterface.getByName(iface)
                        ?: throw IllegalStateException("P2P 接口尚未就绪")
                    var local: Inet4Address? = null
                    for (ip in java.util.Collections.list(ni.inetAddresses)) {
                        if (ip is Inet4Address && !ip.isLoopbackAddress) {
                            local = ip
                        }
                    }
                    val la = local ?: run {
                        retryVerification(gen, check)
                        return@requestGroupInfo
                    }
                    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    var network: Network? = null
                    if (cm != null) {
                        for (n in cm.allNetworks) {
                            val lp = cm.getLinkProperties(n)
                            if (lp != null && iface == lp.interfaceName) {
                                network = n
                            }
                        }
                    }
                    val next = Route(targetName ?: "", targetMac ?: "", iface, la, owner, network)
                    connecting = false
                    if (route == next) {
                        return@requestGroupInfo
                    }
                    route = next
                    listener.log("身份已核对：" + next.mac + "，" + iface + " " +
                        la.hostAddress + " → " + owner.hostAddress)
                    listener.route(next)
                } catch (t: Throwable) {
                    if (connecting) {
                        retryVerification(gen, check)
                    } else {
                        fail("P2P 路由不可用：" + t.message)
                    }
                }
            }
        }
    }

    private fun retryVerification(gen: Int, check: Int) {
        if (connecting) {
            main.postDelayed({
                if (current(gen) && verification == check) {
                    verify(gen)
                }
            }, 500)
        }
    }

    private fun action(name: String, success: () -> Unit, gen: Int): WifiP2pManager.ActionListener =
        object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                if (current(gen)) {
                    success()
                }
            }

            override fun onFailure(reason: Int) {
                if (current(gen)) {
                    fail("$name 失败（$reason），请检查 Wi-Fi 和仪表状态")
                }
            }
        }

    private fun invalidate() {
        verification++
        route = null
        listener.route(null)
    }

    /** 当前是否处于一轮扫描中（Activity 用它保留扫描进度文案）。 */
    fun isScanning(): Boolean = scanUntil > 0L

    /** 当前已核对身份的路由；未连接时为 null。 */
    fun lastRoute(): Route? = route

    fun disconnect() {
        fail("已断开 P2P")
        val m = manager
        val ch = channel
        if (m != null && ch != null && ready()) {
            m.cancelConnect(ch, null)
            m.requestGroupInfo(ch) { group ->
                if (targetMac == null && group != null) {
                    m.removeGroup(ch, null)
                }
            }
        }
    }

    fun close() {
        generation++
        closed = true
        main.removeCallbacksAndMessages(null)
        invalidate()
        try {
            context.unregisterReceiver(receiver)
        } catch (ignored: Throwable) {
            // 重复关闭时接收器可能已经注销，忽略即可。
        }
        val ch = channel
        if (ch != null) {
            if (Build.VERSION.SDK_INT >= 27) {
                ch.close()
            }
            channel = null
        }
    }
}
