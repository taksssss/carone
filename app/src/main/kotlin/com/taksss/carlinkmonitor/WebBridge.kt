package com.taksss.carlinkmonitor

import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 浏览器模式的服务端：把投屏画面按 MJPEG 推给车机上的浏览器，并把浏览器里的
 * 触摸回传成车联协议里的触摸消息。
 *
 * **为什么是 MJPEG 而不是 WebRTC**：车机自带的浏览器版本通常很旧（有的连 MSE 都没有），
 * `multipart/x-mixed-replace` 是唯一「任何浏览器都直接支持、不需要一行 JS 解码」的
 * 连续画面方案。代价是帧率和带宽：1080p、质量 60、10fps 大约 2~5Mbps，
 * 看界面/点按钮够用，看视频不够 —— 这是零依赖下的上限，不是实现得不好。
 *
 * **为什么自己写 HTTP 而不是用框架**：这个工程零 Gradle、零 androidx，
 * 引一个 Web 框架等于重建整条构建链。这里只需要三个路由，手写 80 行更可控。
 *
 * 线程：`carlinkmonitor-web-accept` 负责 accept，每个客户端一个 `carlinkmonitor-web-cliN`。
 * 客户端读写都可能卡住（浏览器慢、车机 WiFi 差），所以每个连接独立线程 + 丢弃旧帧，
 * 绝不让一个慢客户端拖住整个推送。
 */
class WebBridge(
    private val port: Int,
    private val listener: Listener
) {

    interface Listener {
        /**
         * 浏览器发来的触摸。
         *
         * @param action 0=按下 1=抬起 2=移动
         * @param x      0..1 的归一化横坐标（左上角为 0）
         * @param y      0..1 的归一化纵坐标
         */
        fun onBrowserTouch(action: Int, x: Float, y: Float)

        /** 给页面的状态串（分辨率、是否在投），浏览器用来判断要不要提示「还没连上」。 */
        fun stateJson(): String

        /** 是否已经收到过第一帧 —— 页面据此把「等待画面」的遮罩撤掉。 */
        fun hasFrame(): Boolean
    }

    private var server: ServerSocket? = null
    private val running = AtomicBoolean(false)

    /** 最新一帧 JPEG，以及它的序号（客户端靠序号判断「有没有新帧」）。 */
    private val lock = Object()
    private var frame: ByteArray? = null
    private var frameSeq = 0

    private val clients = mutableListOf<Socket>()

    /** 当前连着几个浏览器。首页/投屏页可以据此说「已连上 N 个浏览器」。 */
    fun clientCount(): Int = synchronized(clients) { clients.size }

    fun isRunning(): Boolean = running.get()

    fun start() {
        if (running.getAndSet(true)) {
            return
        }
        val t = Thread({ acceptLoop() }, "carlinkmonitor-web-accept")
        t.isDaemon = true
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT)
        t.start()
    }

    fun stop() {
        if (!running.getAndSet(false)) {
            return
        }
        closeQuietly(server)
        server = null
        synchronized(clients) {
            for (c in clients) {
                closeQuietly(c)
            }
            clients.clear()
        }
        synchronized(lock) {
            frame = null
            frameSeq++
            lock.notifyAll()
        }
    }

    /**
     * 投送一帧。
     *
     * 只保留最新一帧：浏览器读得慢的时候，宁可让它跳过中间那些，
     * 也不能让队列一直涨 —— 队列一涨，画面延迟就秒级了。
     */
    fun publish(jpeg: ByteArray) {
        synchronized(lock) {
            frame = jpeg
            frameSeq++
            lock.notifyAll()
        }
    }

    // ------------------------------------------------------------------ accept

    private fun acceptLoop() {
        var ss: ServerSocket? = null
        try {
            ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", port))
            server = ss
            AppLog.i("WEB", "Browser mode listening on $port (this device's LAN address)")
        } catch (t: Throwable) {
            AppLog.w("WEB", "Cannot listen on $port: " + t.javaClass.simpleName
                    + " - browser mode stays off")
            running.set(false)
            closeQuietly(ss)
            return
        }
        var n = 0
        while (running.get()) {
            var c: Socket? = null
            try {
                c = ss.accept()
            } catch (t: Throwable) {
                // 关闭 ServerSocket 会让 accept 抛异常，这是正常的退出路径
                if (running.get()) {
                    AppLog.w("WEB", "accept failed: " + t.javaClass.simpleName)
                }
                break
            }
            val sock = c ?: continue
            n++
            synchronized(clients) { clients.add(sock) }
            val t = Thread({ serve(sock) }, "carlinkmonitor-web-cli" + n)
            t.isDaemon = true
            t.start()
        }
        closeQuietly(ss)
    }

    // --------------------------------------------------------------- 每个连接

    private fun serve(sock: Socket) {
        try {
            sock.tcpNoDelay = true
            val input = sock.getInputStream()
            val out = BufferedOutputStream(sock.getOutputStream(), 16 * 1024)
            val head = readHead(input) ?: return
            val path = head.first
            val query = head.second
            when {
                path == "/stream" -> streamLoop(sock, out)
                path.startsWith("/touch") -> {
                    handleTouch(query)
                    writeSimple(out, "text/plain; charset=utf-8", "ok")
                }
                path == "/state" -> writeSimple(out, "application/json", listener.stateJson())
                path == "/" || path == "/index.html" ->
                    writeSimple(out, "text/html; charset=utf-8", PAGE)
                else -> writeSimple(out, "text/plain; charset=utf-8", "not found")
            }
        } catch (t: Throwable) {
            // 浏览器中途关页面、切 WiFi 都会走到这里，属于正常情况
            val ignored = t
        } finally {
            synchronized(clients) { clients.remove(sock) }
            closeQuietly(sock)
        }
    }

    /** 读请求头，返回 (路径, query 串)。只读到空行为止，不解析 body —— 触摸走 query。 */
    private fun readHead(input: InputStream): Pair<String, String>? {
        val sb = StringBuilder(256)
        var b: Int
        var guard = 0
        // 一次读一个字节足够：请求头只有几百字节，而且这里不需要极致的吞吐
        while (true) {
            b = input.read()
            if (b < 0) {
                return null
            }
            sb.append(b.toChar())
            guard++
            if (guard > 8192) {
                return null
            }
            if (sb.length >= 4 && sb.endsWith("\r\n\r\n")) {
                break
            }
        }
        val first = sb.lineSequence().firstOrNull() ?: return null
        val parts = first.split(' ')
        if (parts.size < 2) {
            return null
        }
        val target = parts[1]
        val q = target.indexOf('?')
        return if (q < 0) {
            Pair(target, "")
        } else {
            Pair(target.substring(0, q), target.substring(q + 1))
        }
    }

    private fun handleTouch(query: String) {
        val a = param(query, "a")?.toIntOrNull() ?: 1
        val x = param(query, "x")?.toFloatOrNull() ?: return
        val y = param(query, "y")?.toFloatOrNull() ?: return
        listener.onBrowserTouch(
            a,
            x.coerceIn(0f, 1f),
            y.coerceIn(0f, 1f)
        )
    }

    private fun param(query: String, name: String): String? {
        for (kv in query.split('&')) {
            val i = kv.indexOf('=')
            if (i > 0 && kv.substring(0, i) == name) {
                return kv.substring(i + 1)
            }
        }
        return null
    }

    private fun writeSimple(out: OutputStream, type: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\nContent-Type: " + type +
                "\r\nContent-Length: " + bytes.size +
                "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    /** MJPEG：一个连接上持续写「边界 + JPEG」，直到浏览器关掉或服务停止。 */
    private fun streamLoop(sock: Socket, out: OutputStream) {
        val head = ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=" + BOUNDARY + "\r\n" +
                "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
        out.write(head)
        out.flush()
        var last = -1
        while (running.get() && !sock.isClosed) {
            val data: ByteArray?
            val seq: Int
            synchronized(lock) {
                while (running.get() && frameSeq == last) {
                    lock.wait(500)
                }
                if (!running.get()) {
                    return
                }
                data = frame
                seq = frameSeq
            }
            last = seq
            if (data == null) {
                continue
            }
            try {
                out.write(("\r\n--" + BOUNDARY + "\r\nContent-Type: image/jpeg\r\nContent-Length: "
                        + data.size + "\r\n\r\n").toByteArray(Charsets.US_ASCII))
                out.write(data)
                out.write("\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            } catch (t: Throwable) {
                // 浏览器关了页面 / 车机断了 WiFi：退出这个连接就行
                return
            }
        }
    }

    private fun closeQuietly(c: java.io.Closeable?) {
        if (c == null) {
            return
        }
        try {
            c.close()
        } catch (ignored: Throwable) {
            // 关闭失败没有补救手段，也不影响后续（socket 会被系统回收）
        }
    }

    companion object {
        /** 8099：避开 CarLife 自己那七个端口（7240/8240/9240…）。 */
        const val DEFAULT_PORT = 8099

        private const val BOUNDARY = "carlinkmonitorframe"

        /**
         * 页面本体。
         *
         * 刻意用最老的写法：ES3 语法 + `new Image()` 发触摸。车机浏览器可能是
         * 五六年前的 WebView，`fetch`、`pointerdown`、模板字符串这些未必有。
         */
        private val PAGE = """
<!DOCTYPE html>
<html><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no">
<title>车联小屏</title>
<style>
  html,body{margin:0;padding:0;height:100%;background:#000;overflow:hidden}
  #wrap{position:absolute;left:0;top:0;width:100%;height:100%}
  #v{width:100%;height:100%;object-fit:contain;display:block;-webkit-user-select:none;user-select:none}
  #tip{position:absolute;left:0;right:0;top:45%;text-align:center;color:#888;
       font:14px sans-serif;pointer-events:none}
</style></head>
<body>
<div id="wrap"><img id="v" src="/stream" alt=""><div id="tip">等待画面…</div></div>
<script>
(function(){
  var w=document.getElementById('wrap'), v=document.getElementById('v'), tip=document.getElementById('tip');
  var down=false, lastT=0, lx=0, ly=0;
  function send(a,x,y){ new Image().src='/touch?a='+a+'&x='+x.toFixed(4)+'&y='+y.toFixed(4)+'&t='+Date.now(); }
  // 拿不到坐标就返回 null：touchend 没有 clientX，老浏览器 pointer 事件也未必有
  function pos(e){
    if(!e || e.clientX===undefined || e.clientY===undefined) return null;
    var r=v.getBoundingClientRect(), cw=r.width, ch=r.height;
    var iw=v.naturalWidth||16, ih=v.naturalHeight||9;
    // object-fit:contain 的黑边不算画面
    var s=Math.min(cw/iw, ch/ih), dw=iw*s, dh=ih*s;
    var ox=(cw-dw)/2, oy=(ch-dh)/2;
    var cx=(e.clientX-r.left-ox)/dw, cy=(e.clientY-r.top-oy)/dh;
    if(cx<0)cx=0; if(cx>1)cx=1; if(cy<0)cy=0; if(cy>1)cy=1;
    return [cx,cy];
  }
  function onDown(e){ e.preventDefault(); down=true; var p=pos(e); if(!p) return; lx=p[0]; ly=p[1]; send(0,lx,ly); }
  function onMove(e){
    if(!down) return; e.preventDefault();
    var now=Date.now(); if(now-lastT<50) return; lastT=now;
    var p=pos(e); if(!p) return; lx=p[0]; ly=p[1]; send(2,lx,ly);
  }
  // 抬起**一律用最后一次已知坐标**：touchend/pointercancel 常常没有坐标，
  // 以前那样算出来是 NaN，服务端 toInt() 变成 0，手指就跳到左上角再松开
  function onUp(e){ if(!down) return; down=false; if(e&&e.preventDefault) e.preventDefault(); send(1,lx,ly); }
  if(window.PointerEvent){
    w.addEventListener('pointerdown',onDown,false);
    w.addEventListener('pointermove',onMove,false);
    w.addEventListener('pointerup',onUp,false);
    w.addEventListener('pointercancel',onUp,false);
  } else {
    w.addEventListener('touchstart',function(e){onDown(e.touches[0]);},false);
    w.addEventListener('touchmove',function(e){onMove(e.touches[0]);},false);
    w.addEventListener('touchend',onUp,false);
    w.addEventListener('mousedown',onDown,false);
    w.addEventListener('mousemove',onMove,false);
    w.addEventListener('mouseup',onUp,false);
  }
  v.onload=function(){ tip.style.display='none'; };
})();
</script>
</body></html>
"""
    }
}
