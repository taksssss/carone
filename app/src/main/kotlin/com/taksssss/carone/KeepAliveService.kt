package com.taksssss.carone

import android.app.ActivityManager
import android.app.Notification
import android.media.session.MediaSession
import android.os.Handler
import android.os.Looper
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
 * 状态栏保活 + 连接状态提示：前台服务常驻通知，防止进程被 ROM 当后台应用掐掉。
 * 通知只报阶段、不带数字（系统通道刷新与界面计数天然不同步），带「重连 / 退出」按钮。
 * 链路、解码器、UI 全在 [DbgActivity]；按钮与界面同名按钮走同一入口，进程级链路在 Activity 不在时也继续跑。
 * 前台服务类型 mediaPlayback：dataSync 在 Android 15+ 有每日 6 小时上限，mediaPlayback 无时长限制。
 *
 * 媒体会话只在「本机当车机端接局域网里的手机」（MODE_PEER）注册，用来接系统方控键；
 * 浏览器投屏档不注册 —— 那一档的媒体会话由网页的 navigator.mediaSession 负责，
 * 原生再去注册只会和网页抢系统媒体面板。
 */
class KeepAliveService : Service() {

    @Volatile
    private var started = false

    private var mediaSession: MediaSession? = null

    /** 只有局域网手动档（本机当车机端）才注册媒体会话接方控键。 */
    private fun mediaSessionWanted(): Boolean =
        Prefs(this).connMode() == Prefs.MODE_PEER

    override fun onCreate() {
        super.onCreate()
        createChannel()
        instance = this
        syncMediaSession()
        AppLog.i("KEEP", "KeepAliveService created (foreground, type=mediaPlayback)")
    }

    /** 连接方式切换后调用：不再是车机端就立刻释放会话。 */
    private fun syncMediaSession() {
        if (mediaSessionWanted()) {
            if (mediaSession == null) {
                initMediaSession()
            }
            return
        }
        if (mediaSession == null) {
            return
        }
        releaseMediaSession()
        AppLog.i("KEEP", "MediaSession released (not in LAN car-head-unit mode)")
    }

    private fun releaseMediaSession() {
        val s = mediaSession ?: return
        mediaSession = null
        try {
            s.isActive = false
            s.release()
        } catch (e: Throwable) {
            AppLog.w("KEEP", "MediaSession release failed: $e")
        }
    }

    /** 局域网车机端才走这里：系统方控键转给手机播放器。 */
    private fun initMediaSession() {
        try {
            val s = MediaSession(this, "carone-steering")
            s.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            s.setCallback(object : MediaSession.Callback() {
                private fun forward(code: Int) {
                    if (mediaSessionWanted()) {
                        DbgActivity.onMediaKey(code)
                    }
                }
                override fun onPlay() = forward(CarlifeTouch.KEY_MEDIA_PLAY)
                override fun onPause() = forward(CarlifeTouch.KEY_MEDIA_PAUSE)
                override fun onStop() = forward(CarlifeTouch.KEY_MEDIA_STOP)
                override fun onSkipToNext() = forward(CarlifeTouch.KEY_MEDIA_NEXT)
                override fun onSkipToPrevious() = forward(CarlifeTouch.KEY_MEDIA_PREVIOUS)
                override fun onPlayFromMediaId(mediaId: String?, extras: android.os.Bundle?) =
                    forward(CarlifeTouch.KEY_MEDIA_PLAY)
            }, Handler(Looper.getMainLooper()))
            s.isActive = true
            mediaSession = s
            AppLog.i("KEEP", "MediaSession armed for LAN car-head-unit (steering keys)")
        } catch (e: Throwable) {
            AppLog.w("KEEP", "MediaSession init failed (steering keys unavailable): $e")
        }
    }

    override fun onDestroy() {
        instance = null
        started = false
        releaseMediaSession()
        // 再撤一次：没走 stop() 的路径也要保证状态栏干净。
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
     * 划掉最近任务卡片视为退出：断链 + 撤通知。
     * 只在服务还活着时回调，比在 onDestroy 里猜 isFinishing 可靠。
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
        // 挡住 stop() 之后残留的 Intent：否则 ACTION_UPDATE 会把服务重新拉起来。ACTION_EXIT 除外。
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
        // 被杀后不重启：链路是进程级的，进程没了拉空服务没意义
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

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

    /** 通知小图标：工程无 AGP/R 类，按名字查资源 id；查不到兜底用应用图标。 */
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
        // 重连进行中改按钮文字，表明此刻按了没用
        b.addAction(Notification.Action.Builder(
            null, if (busy) "重连中…" else "重连", rc).build())
        b.addAction(Notification.Action.Builder(null, "退出", ex).build())
        return b.build()
    }

    /** 刷新通知文字，任意线程可调；首次必须走 startForeground（否则 ANR/crash）。 */
    private fun sync(text: String, sub: String, busy: Boolean) {
        val n = build(text, sub, busy)
        if (!started) {
            // 类型必须与 manifest 一致，Android 14 起不匹配直接抛；失败不致命。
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

    /** 只认真正活着的界面：弱引用未 GC 时 get() 仍非 null，需再用 [DbgActivity.alive] 过滤。 */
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
            // 后台启动被 ROM 拦了：服务活着，通知也还在，点通知本体即可回到应用
            AppLog.w("KEEP", "Cannot launch Activity from background: $e")
        }
    }

    private fun onExit() {
        AppLog.i("KEEP", "Notification action: exit")
        // 与界面「退出」同入口（[DbgActivity.quit] 会断链、撤通知、finishAndRemoveTask），界面活着就交给它。
        val a = liveHost()
        if (a != null) {
            a.notifyExit()
            return
        }
        // 界面没了就服务自己断链并撤通知：setOngoing 通知不会随服务消失。
        DbgActivity.dropLinkForExit()
        // 清任务卡，避免留下点开白屏的空壳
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

        const val ACTION_UPDATE = "com.taksssss.carone.KEEPALIVE_UPDATE"
        const val ACTION_RECONNECT = "com.taksssss.carone.KEEPALIVE_RECONNECT"
        const val ACTION_EXIT = "com.taksssss.carone.KEEPALIVE_EXIT"

        const val EXTRA_TEXT = "text"
        const val EXTRA_SUB = "sub"
        const val EXTRA_BUSY = "busy"

        @Volatile
        private var instance: KeepAliveService? = null

        /** 界面弱引用放伴生对象：startForegroundService 的 onCreate 晚于 onStart 挂载，实例字段会漏挂。 */
        private var host: WeakReference<DbgActivity>? = null

        /** 是否继续保活；[stop] 置 false 后挡住残留 Intent，避免退出瞬间又被拉起。 */
        @Volatile
        private var wanted = false

        fun isRunning(): Boolean = instance != null

        /** 连接方式切换后立刻重评媒体会话；服务还没起则由 onCreate 读偏好决定。 */
        fun syncMediaSession() {
            instance?.syncMediaSession()
        }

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
         * 更新状态文字，服务没起来时顺带启动。
         * @param text 通知标题（只放阶段，不带数字）
         * @param busy 重连进行中
         */
        fun update(ctx: Context, text: String, sub: String = "", busy: Boolean = false) {
            val s = instance
            if (s != null) {
                // 已请求退出时丢掉更新：不能把 wanted 置回 true，否则通知又长出来
                if (wanted) {
                    s.syncMediaSession()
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

        /** 停止保活：关 wanted 挡残留 Intent、撤前台通知（setOngoing 不会自己走）、stopSelf。 */
        fun stop(ctx: Context) {
            wanted = false
            instance?.let {
                it.started = false
                it.stopForeground(STOP_FOREGROUND_REMOVE)
                it.stopSelf()
            }
            // 再按 id cancel 一次：个别 ROM 会留下不与前台绑定的副本。
            try {
                ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
            } catch (e: Throwable) {
                AppLog.w("KEEP", "cancel notification failed: $e")
            }
            ctx.stopService(Intent(ctx, KeepAliveService::class.java))
            AppLog.i("KEEP", "stop requested: foreground removed + notification cancelled")
        }

        /** Activity 挂载弱引用（[DbgActivity.onStart]）；拿不到引用时按钮走兜底路径。 */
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
