package com.taksss.carlinkmonitor

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import java.lang.ref.WeakReference

/**
 * 状态栏保活 + 连接状态提示。
 *
 * 它解决两件事：
 *
 *  1. **保活**。CarLife 会话是进程级的（链路挂在 `DbgActivity.sharedLink` 上），
 *     用户按 Home 回桌面、Activity 被系统收走，链路都不断。但只要进程被
 *     ColorOS 当「后台应用」掐一次，七条 TCP 就全没了 —— 前台服务是应用层
 *     唯一能正大光明赖着不走的办法。前台服务 + 常驻通知，系统就永远把这个
 *     进程当成「用户看得见的东西」养着。
 *  2. **状态提示 + 快捷操作**。通知标题只报**阶段**（「等待 Car+ 连接」/
 *     「正在连接…」/「投屏中」/「自动重连中」/「已断开」），**不带任何数字**
 *     —— 通知刷新走系统通道（低优先级渠道还会被合并/延后），跟界面计数天然
 *     不同步，两个数字对不上只会让人以为连接出了问题。
 *     下拉状态栏一眼能看到；通知上带两个按钮：**重连**、**退出** ——
 *     不用切回应用就能操作。
 *
 * ### 与 Activity 的分工
 * 链路、解码器、UI 全在 [DbgActivity] 上，这个 Service **不碰它们**：
 *  - 状态由 Activity 推过来（`onState` / `onRoundEnd` / `reconnect` 各调一次
 *    [update]），Service 只负责把文字画到通知上；
 *  - 「重连 / 退出」两个按钮**和界面里的同名按钮走同一个入口**
 *    （[DbgActivity.notifyReconnect] → `reconnect()`、[DbgActivity.notifyExit] →
 *    `quit()`），只是多绕一次主线程 post。界面还活着就直达；真被收走了才兜底 ——
 *    重连 = 带 extra 拉起 Activity，退出 = 直接断掉进程级链路（[DbgActivity.dropLinkForExit]）
 *    并清任务卡。**通知的消失完全由 quit() 里的 [stop] 负责**：撤前台 + stopSelf，
 *    常驻通知不会自己走。
 *
 * 这样「Service 活着但 Activity 没了」这个中间态不需要两套状态机：通知照常
 * 显示、照常可点，链路本身在进程级对象里继续跑。
 *
 * ### 前台服务类型为什么是 mediaPlayback
 * targetSdk 36（Android 14+）要求 `startForeground` 带类型。备选里
 * `dataSync` 在 Android 15+ 有每日 6 小时的累计上限，超时服务会被挂起；
 * `mediaPlayback` 没有时长限制，而且这个应用本来就在后台持续解码播放视频，
 * 语义也对得上。
 */
class KeepAliveService : Service() {

    @Volatile
    private var started = false

    override fun onCreate() {
        super.onCreate()
        createChannel()
        instance = this
        AppLog.i("KEEP", "KeepAliveService created (foreground, type=mediaPlayback)")
    }

    override fun onDestroy() {
        instance = null
        started = false
        // 服务真销毁时再撤一次：`stop()` 里已经撤过，但「实例被系统回收」
        // 这类没走 stop() 的路径也要保证状态栏干净。
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
            getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
        } catch (e: Throwable) {
            AppLog.w("KEEP", "cleanup on destroy failed: $e")
        }
        AppLog.i("KEEP", "KeepAliveService destroyed")
        super.onDestroy()
    }

    /**
     * 用户从最近任务里划掉了应用卡片。
     *
     * 在他心里这就是「退出应用」—— 链路和常驻通知都该一起走。这个回调只在
     * 「服务还活着」时才会来（进程直接被 ROM 杀的话轮不到我们，那时系统会把
     * 通知一起清掉），所以它是「划卡片 = 退出」最干净的信号，比在 onDestroy
     * 里猜 `isFinishing` 靠谱得多（个别 ROM 在返回桌面时也会顺手 finish
     * Activity，用 isFinishing 判会把「回桌面不断链」又搞坏）。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        AppLog.i("KEEP", "Task removed by user: dropping link + notification")
        DbgActivity.dropLinkForExit()
        wanted = false
        started = false
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
            getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
        } catch (e: Throwable) {
            AppLog.w("KEEP", "cleanup on task removed failed: $e")
        }
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 已经停过了（退出 / 主动断开）却还有残留 Intent 在队列里：直接退掉。
        // 没有这道闸，stop() 之后紧跟着到达的 ACTION_UPDATE 会把服务重新拉起来，
        // 状态栏就又冒出一条划不掉的孤条 —— 这正是「退出后通知还在」的根因之一。
        // ACTION_EXIT 例外：它本身就是收尾动作，重复执行无害。
        if (!wanted && intent?.action != ACTION_EXIT) {
            AppLog.i("KEEP", "Ignore stale start: " + intent?.action)
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_RECONNECT -> onReconnect()
            ACTION_EXIT -> onExit()
            else -> {
                // 首次（或带状态的更新）：extras 里没有文字就用默认值
                val text = intent?.getStringExtra(EXTRA_TEXT) ?: "正在连接"
                val sub = intent?.getStringExtra(EXTRA_SUB) ?: ""
                val busy = intent?.getBooleanExtra(EXTRA_BUSY, false) ?: false
                sync(text, sub, busy)
            }
        }
        // 被杀后不要重启：链路是进程级的，进程都没了还拉个空服务没意义
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------ 通知

    private fun createChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID,
            "连接状态",
            // LOW：常驻状态不该响、不该弹，下拉状态栏能看到就够了
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "投屏连接状态，带重连与退出按钮"
            setShowBadge(false)
            enableVibration(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(ch)
    }

    /**
     * 通知小图标的资源 id。
     *
     * 为什么不用 `R.drawable.ic_notify`：这个工程没有 AGP，编译期不存在 R 类
     * （资源 id 是 aapt2 link 时才分配的），kotlinc 直接找不到 R。
     * `getIdentifier` 按名字查资源表拿真 id；万一哪天 drawable 被改名/删掉，
     * 兜底用 manifest 里的应用图标（[android.content.pm.ApplicationInfo.icon]），
     * 通知照样能显示。
     */
    private val smallIconId: Int by lazy {
        val id = resources.getIdentifier("ic_notify", "drawable", packageName)
        if (id != 0) id else applicationInfo.icon
    }

    private fun build(text: String, sub: String, busy: Boolean): Notification {
        // 点通知本体 → 回应用（CLEAR_TOP|SINGLE_TOP：活着就复用，不叠一个新实例）
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, DbgActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val rc = PendingIntent.getService(
            this, 1,
            Intent(this, KeepAliveService::class.java).setAction(ACTION_RECONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val ex = PendingIntent.getService(
            this, 2,
            Intent(this, KeepAliveService::class.java).setAction(ACTION_EXIT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(smallIconId)
            .setContentTitle(text)
            .setContentText(sub)
            .setContentIntent(open)
            .setOngoing(true)                 // 划不掉：它是「正在投屏」的状态，不是一条消息
            .setOnlyAlertOnce(true)           // 更新状态不重复响
            .setShowWhen(false)               // 不显示时间戳：这条通知的时间没有意义
            .setCategory(Notification.CATEGORY_SERVICE)
            // Android 12+：前台服务通知默认最多延迟 10 秒，投屏状态要立刻可见
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        // 重连进行中按钮换成「重连中…」——点了也只会被 Activity 的幂等挡下，
        // 但字面上就该让人看出此刻按了没用
        b.addAction(Notification.Action.Builder(
            null, if (busy) "重连中…" else "重连", rc).build())
        b.addAction(Notification.Action.Builder(null, "退出", ex).build())
        return b.build()
    }

    /**
     * 刷新通知文字。任意线程可调（[DbgActivity] 在主线程的 ui.post 里调）。
     *
     * 第一次调用必须把前台服务拉起来（Android 要求 startForegroundService 之后
     * 立刻 startForeground，否则 ANR/crash），所以 [started] 之前走 startForeground
     * 而不是 notify。
     */
    private fun sync(text: String, sub: String, busy: Boolean) {
        val n = build(text, sub, busy)
        if (!started) {
            // 三参版本（API 29+）：类型必须和 manifest 里声明的对上，
            // Android 14 起不匹配直接抛（targetSdk 36 逃不掉）。
            // 真抛了也别把进程带走：保活是增益，不是主流程的一部分。
            try {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
                started = true
            } catch (e: Throwable) {
                AppLog.e("KEEP", "startForeground failed", e)
            }
        } else {
            try {
                getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
            } catch (e: Throwable) {
                AppLog.w("KEEP", "notify failed (cosmetic only): $e")
            }
        }
    }

    // ------------------------------------------------------------ 按钮分发

    /**
     * 拿到「能直接派发的界面」—— 只认真正活着的那一个。
     *
     * 为什么不是 `host?.get()` 就完事：Activity 已经 `onDestroy`、但弱引用还没被
     * GC 收掉的这个窗口里，`get()` 依然返回非 null。往那个实例派发，界面侧的
     * `quit()` / `reconnect()` 全都落空（视图没了、Handler 也没意义），用户看到
     * 的就是「点了没反应」。所以再用 [DbgActivity.alive] 过一道。
     */
    private fun liveHost(): DbgActivity? {
        val a = host?.get() ?: return null
        return if (a.alive) a else null
    }

    private fun onReconnect() {
        AppLog.i("KEEP", "Notification action: reconnect")
        // 和界面里的「重连」按钮同一个入口（[DbgActivity.reconnect] 自己有幂等）
        val a = liveHost()
        if (a != null) {
            a.notifyReconnect()
            return
        }
        // Activity 已经不在了：带 extra 拉起来，让它在 onCreate / onNewIntent 里自己重连
        val i = Intent(this, DbgActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(DbgActivity.EXTRA_AUTO, DbgActivity.AUTO_RECONNECT)
        try {
            startActivity(i)
        } catch (e: Throwable) {
            // 后台启动被 ROM 拦了：服务活着，通知也还在，用户点一下通知本体即可
            AppLog.w("KEEP", "Cannot launch Activity from background: $e")
        }
    }

    private fun onExit() {
        AppLog.i("KEEP", "Notification action: exit")
        // 和界面里的「退出」按钮同一个入口：[DbgActivity.quit] 会断链、撤通知、
        // finishAndRemoveTask。界面活着（哪怕在后台）就交给它，别在这里另搞一套。
        val a = liveHost()
        if (a != null) {
            a.notifyExit()
            return
        }
        // 界面真没了，没人执行 quit()：服务自己断掉进程级链路再退。
        // 必须显式撤通知 —— setOngoing(true) 的通知不会随服务消失，
        // 不撤就是一条划不掉的孤条留在状态栏。
        DbgActivity.dropLinkForExit()
        // 顺手清任务卡：没有界面也要让「退出」等于「从最近任务里消失」，
        // 不然会留一个点开就白屏的空壳（与退出时用 finishAndRemoveTask 同一条理由）。
        try {
            getSystemService(ActivityManager::class.java)?.appTasks?.forEach {
                it.finishAndRemoveTask()
            }
        } catch (e: Throwable) {
            AppLog.w("KEEP", "finish app tasks failed: $e")
        }
        wanted = false
        started = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val TAG = "KEEP"

        const val CHANNEL_ID = "link-keepalive"
        const val NOTIF_ID = 1001

        const val ACTION_UPDATE = "com.taksss.carlinkmonitor.KEEPALIVE_UPDATE"
        const val ACTION_RECONNECT = "com.taksss.carlinkmonitor.KEEPALIVE_RECONNECT"
        const val ACTION_EXIT = "com.taksss.carlinkmonitor.KEEPALIVE_EXIT"

        const val EXTRA_TEXT = "text"
        const val EXTRA_SUB = "sub"
        const val EXTRA_BUSY = "busy"

        @Volatile
        private var instance: KeepAliveService? = null

        /**
         * 界面实例的弱引用 —— **放在伴生对象里，不放实例字段**。
         *
         * 这不是风格选择，是踩过一次的坑：`startForegroundService` 只是把 Intent
         * 排进主线程队列，Service 的 `onCreate` 要等当前这条 Activity 消息处理完才
         * 执行。于是 `DbgActivity.onStart` 里调 attachHost 时 `instance` 还是 null，
         * 挂载被 `instance?.` 静默吃掉 —— 通知按钮从此永远走「界面不在」的兜底：
         * 点退出只断链不退出界面（看着就是「点了没反应」），点重连变成从后台拉起
         * Activity（可能还被 ROM 拦）。静态槽位和实例生命周期无关，先挂上就好。
         */
        private var host: WeakReference<DbgActivity>? = null

        /**
         * 「用户还要这个服务吗」。
         *
         * [start] / [update] 置 true，[stop] 置 false；[onStartCommand] 开头据此
         * 丢掉 stop 之后才到的残留 Intent，免得退出瞬间又被拉起来留一条孤条。
         */
        @Volatile
        private var wanted = false

        fun isRunning(): Boolean = instance != null

        /** 启动保活（连接流程开始时调一次）。 */
        fun start(ctx: Context) {
            wanted = true
            try {
                val i = Intent(ctx, KeepAliveService::class.java)
                    .setAction(ACTION_UPDATE)
                    .putExtra(EXTRA_TEXT, "正在连接")
                ctx.startForegroundService(i)
            } catch (e: Throwable) {
                // 后台启动前台服务被 ROM 拦（理论上看不到：调用点都在前台动作里）
                AppLog.w("KEEP", "startForegroundService refused: $e")
            }
        }

        /**
         * 更新状态文字。服务没起来时顺带启动（[start] 的同一条路）。
         *
         * @param text 通知标题：**只放阶段，不带数字**（「等待 Car+ 连接」/「正在连接…」/
         *             「投屏中」/「重连中…」/「已断开」）
         * @param sub  通知副标题（固定「点通知回到应用」）
         * @param busy 重连进行中：重连按钮变灰文字
         */
        fun update(ctx: Context, text: String, sub: String = "", busy: Boolean = false) {
            val s = instance
            if (s != null) {
                // 实例还在、但用户已经不想要它了（退出/断开的收尾窗口）：
                // 悄悄丢掉这次更新，**不要**在这里把 wanted 置回 true ——
                // 那等于把刚撤掉的通知重新长出来。
                if (wanted) {
                    s.sync(text, sub, busy)
                }
                return
            }
            wanted = true
            try {
                val i = Intent(ctx, KeepAliveService::class.java)
                    .setAction(ACTION_UPDATE)
                    .putExtra(EXTRA_TEXT, text)
                    .putExtra(EXTRA_SUB, sub)
                    .putExtra(EXTRA_BUSY, busy)
                ctx.startForegroundService(i)
            } catch (e: Throwable) {
                // 服务不在又赶上前台启动限制：通知出不来不致命，主流程照跑
                AppLog.w("KEEP", "startForegroundService refused on update: $e")
            }
        }

        /**
         * 停止保活（用户退出 / 主动断开时）—— 通知跟着一起消失。
         *
         * 三件事都要做：先把 [wanted] 关掉（挡住排队的残留 Intent）、再撤前台通知
         * （`setOngoing(true)` 的通知不会自己走）、最后 stopSelf/stopService。
         */
        fun stop(ctx: Context) {
            wanted = false
            instance?.let {
                it.started = false
                it.stopForeground(STOP_FOREGROUND_REMOVE)
                it.stopSelf()
            }
            // 双保险：再按 id 直接 cancel 一次。状态更新走的是
            // NotificationManager.notify（不是每次都 startForeground），个别 ROM 上
            // 会留下一个「不与前台服务绑定」的副本，只撤前台是撤不掉的 ——
            // 不撤前台就会留下「应用退出了通知还在」的残条。
            try {
                ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
            } catch (e: Throwable) {
                AppLog.w("KEEP", "cancel notification failed: $e")
            }
            ctx.stopService(Intent(ctx, KeepAliveService::class.java))
            AppLog.i("KEEP", "stop requested: foreground removed + notification cancelled")
        }

        /**
         * Activity 把自己挂上来（[DbgActivity.onStart]）。
         *
         * 弱引用：Activity 被系统收走时不该把 Service 变成泄漏源，
         * 而 [onReconnect] / [onExit] 拿不到引用时本来就该走兜底路径。
         */
        fun attachHost(a: DbgActivity) {
            host = WeakReference(a)
        }

        fun detachHost(a: DbgActivity) {
            if (host?.get() === a) {
                host = null
            }
        }
    }
}
