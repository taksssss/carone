package com.taksssss.carone

/**
 * 浏览器页：一张自包含的 HTML（CSS/JS 全内联，无外部依赖）。
 * WebSocket（TLS）承载视频（Annex-B，WebCodecs 解）、音频（S16LE / AudioWorklet）、触摸与遥控。
 * 解码异常统一由 [startSink] 提示、经 [recover] 重建并向服务端 RQ 补完整 GOP。
 */
object BrowserPage {

    val PAGE: String = """
<!DOCTYPE html>
<html><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no">
<title>CarOne</title>
<style>
  html,body{margin:0;padding:0;height:100%;background:#000;overflow:hidden}
  #wrap{position:absolute;left:0;top:0;width:100%;height:100%;
        touch-action:none;-ms-touch-action:none;-webkit-user-select:none;user-select:none}
  /* 画面有三套：WebRTC 用 <video> 或 #rc 画布、WebCodecs 画在 #cv 上、图片模式两层 <img> 轮换。
     图片那两层都要在，才能「下一张解码好再换上去」而不闪一下白底。 */
  #vv,#cv,#cv2,#rc,#rc2,#iv0,#iv1{position:absolute;left:0;top:0;width:100%;height:100%;object-fit:contain;
          background:#000;display:none;-webkit-user-drag:none}
  /* 兼容画布方案：video 留在 DOM 里继续解码，但移出视口。不能用 display:none / hidden ——
     嵌入式车机浏览器会停掉不可见 video 的帧回调，那就没帧可画了。（参考 WheelPlay） */
  #vv.offscreen{position:fixed;left:-10000px;top:0;width:1px;height:1px;pointer-events:none}
  #tip{position:absolute;left:0;right:0;top:46%;text-align:center;color:#8a8a8a;
       font:14px sans-serif;pointer-events:none;white-space:pre-line;padding:0 18px}
  #fs{position:absolute;right:10px;top:10px;z-index:9;
      padding:7px 12px;border-radius:18px;
      background:rgba(0,0,0,.45);color:#fff;font:13px sans-serif;
      opacity:.25;-webkit-transition:opacity .3s;transition:opacity .3s;
      -webkit-user-select:none;user-select:none;cursor:pointer}
  #fs.on{opacity:.9}
  /* 位置**不能写死在顶上或底下**：各家浏览器的全屏提示一会在顶部（Chrome 的
     「按 Esc 退出全屏」）、一会在底部（部分车机 WebView 和 Windows 版），而且它
     画在页面之外 —— z-index 再高也压不过它。所以：
       ① 默认放在 20%（顶部提示占 0~10%、底部提示占 86~100%，这一带是空的）；
       ② 出现时间往后推，等浏览器自己那条提示先消失（见 ASP_DELAY）；
       ③ 整条可以**上下拖动**，位置记在 localStorage —— 换一台浏览器、换一种提示
          位置，用户自己拖开就行。
     右侧留 96px 给「全屏」按钮和齿轮。 */
  #asp{position:absolute;left:8px;right:96px;top:20%;z-index:12;display:none;
       padding:9px 10px;border-radius:14px;background:rgba(0,0,0,.74);
       color:#eee;font:12px/1.6 sans-serif;text-align:center;
       cursor:-webkit-grab;cursor:grab;touch-action:none;
       -webkit-user-select:none;user-select:none}
  #asp .b{display:inline-block;margin:7px 4px 0;padding:6px 14px;border-radius:16px;
          background:rgba(255,255,255,.18);color:#fff;font-size:12px;cursor:pointer}
  /* 点击提醒：默认显示；点画面只关掉这一次，想永久关掉要点气泡里的「不再提醒」。
     文案随「自动全屏」开关变化：开着就同时提醒点全屏。
     整层 pointer-events:none 不拦点击，只有「不再提醒」按钮单独收事件。 */
  #tap{position:absolute;left:0;top:0;width:100%;height:100%;z-index:20;pointer-events:none;
       background:rgba(0,0,0,.22);display:none;align-items:flex-end;justify-content:center;
       padding-bottom:16%;box-sizing:border-box;
       -webkit-user-select:none;user-select:none}
  #tap div{color:#fff;font:15px/1.7 sans-serif;text-align:center;
           background:rgba(0,0,0,.62);padding:10px 18px;border-radius:22px}
  #tap em{display:block;margin-top:4px;color:#bbb;font-size:12px;font-style:normal}
  #tapNo{display:inline-block;margin-top:8px;padding:4px 14px;border-radius:14px;
         border:1px solid rgba(255,255,255,.35);color:#ff9ba3;font-size:12px;
         cursor:pointer;pointer-events:auto}
  #gear{position:absolute;right:10px;top:46px;z-index:10;
        padding:7px 11px;border-radius:18px;background:rgba(0,0,0,.45);color:#fff;
        font:13px sans-serif;opacity:.35;-webkit-user-select:none;user-select:none;
        cursor:pointer;-webkit-transition:opacity .3s;transition:opacity .3s}
  #gear.on{opacity:.95}
  #cfg{position:absolute;right:10px;top:84px;z-index:10;display:none;min-width:200px;
       padding:8px 10px;border-radius:14px;background:rgba(0,0,0,.8);color:#eee;
       font:12px/1.9 sans-serif;-webkit-user-select:none;user-select:none}
  #cfg .r{display:flex;justify-content:space-between;align-items:center;
          -webkit-box-pack:justify;padding:1px 0}
  #cfg .k{color:#bbb;margin-right:14px}
  #cfg .v{color:#fff}
  #cfg .v.tap{cursor:pointer;color:#ff9ba3}
</style></head>
<body>
<div id="wrap">
  <video id="vv" playsinline webkit-playsinline muted autoplay></video>
  <!--
    系统媒体会话锚点。Android Chrome 出系统卡片的硬前提：真实 <audio>/<video> 元素
    在播放、时长 >=5 秒、unmuted 拿到音频焦点；navigator.mediaSession 只能定制卡片，
    不能凭空创建（官方："There is no notification for audio from the Web Audio API
    unless it is played back via an audio element"）。网易云/B站网页就靠真实媒体元素。
    这里挂一段运行时生成的 10 秒静音 WAV 循环播放（采样全 0x80，无声音），专门负责
    拿音频焦点、让系统出卡片；真实 PCM 仍走 AudioWorklet -> destination 出声。
    muted 起播绕过 autoplay 策略，页面加载后立即解除静音拿到焦点。
  -->
  <audio id="msa" loop playsinline webkit-playsinline muted></audio>
  <canvas id="cv"></canvas>
  <canvas id="cv2"></canvas>
  <canvas id="rc"></canvas>
  <canvas id="rc2"></canvas>
  <img id="iv0" alt=""><img id="iv1" alt="">
  <div id="tip">正在连接…</div>
  <div id="fs">全屏</div>
  <div id="asp"><span id="aspText"></span><br>
    <span class="b" id="aspScale">缩放分辨率</span><span class="b" id="aspScreen">屏幕分辨率</span><span class="b" id="aspIg">忽略</span><span class="b" id="aspNo">不再提醒</span>
  </div>
  <div id="gear">⚙</div>
  <div id="cfg">
    <div class="r"><span class="k">自动全屏</span><span class="v tap" id="cfgFs">开</span></div>
    <div class="r"><span class="k">解码方式</span><span class="v" id="cfgCodec">—</span></div>
    <div class="r"><span class="k">实测帧率</span><span class="v" id="cfgFps">—</span></div>
    <div class="r"><span class="k">比例提醒</span><span class="v tap" id="cfgAsp">开</span></div>
    <div class="r"><span class="k">点击提醒</span><span class="v tap" id="cfgTap">开</span></div>
  </div>
  <div id="tap"><div><span id="tapText">点一下开启声音和全屏</span><em id="tapSub">画面会照常播放，声音要一次点击才能放</em><br><span id="tapNo">不再提醒</span></div></div>
</div>
<script>
(function(){
'use strict';

var wrap=document.getElementById('wrap'),
    vv=document.getElementById('vv'),
    msa=document.getElementById('msa'),
    ivs=[document.getElementById('iv0'),document.getElementById('iv1')],
    cv=document.getElementById('cv'),
    cv2=document.getElementById('cv2'),
    rc=document.getElementById('rc'),
    rc2=document.getElementById('rc2'),
    tip=document.getElementById('tip'),
    fsBtn=document.getElementById('fs'),
    gear=document.getElementById('gear'),
    cfgBox=document.getElementById('cfg'),
    cfgFs=document.getElementById('cfgFs'),
    cfgCodec=document.getElementById('cfgCodec'),
    cfgFps=document.getElementById('cfgFps'),
    cfgAsp=document.getElementById('cfgAsp'),
    cfgTap=document.getElementById('cfgTap'),
    tapText=document.getElementById('tapText'),
    tapSub=document.getElementById('tapSub'),
    tapNo=document.getElementById('tapNo'),
    aspEl=document.getElementById('asp'),
    aspText=document.getElementById('aspText'),
    aspScale=document.getElementById('aspScale'),
    aspScreen=document.getElementById('aspScreen'),
    aspIg=document.getElementById('aspIg'),
    aspNo=document.getElementById('aspNo'),
    tapEl=document.getElementById('tap');

function now(){ return Date.now(); }
function later(fn,ms){ return setTimeout(fn,ms); }
function has(s,p){ return s.lastIndexOf(p,0)===0; }

// ---------------------------------------------------------------- 状态
var picW=1920, picH=880;      // 对端编了多大（CFG / 参数集里来）
var rate=44100, ch=2;         // 音频格式（CFG 里来）
var vcfg=null;                // {w,h,codec,avcc,sps,pps}：视频参数集
var sink=null;                // 当前解码器（kind = 'wc'）
var sinkDead=0;               // WebCodecs 建不起来：别再每帧试一次
var restarts=0;               // 重建次数（自检用）
var shown=0;                  // 画面出过没有（比例提示看它）
var lastKeyAsk=0;             // RQ 节流
var autoFs=1, fsIdle=0;
// 自动全屏开关存浏览器本地（cmAutoFs），与比例提醒的 cmNoAspectTip / cmAspTop 一致。
try{ if(localStorage.getItem('cmAutoFs')==='0') autoFs=0; }catch(e){}
// 点击提醒：默认开；点一下画面后写 cmNoSoundTip=1 永久不再提醒，齿轮里可再打开。
var noSoundTip=0;
try{ if(localStorage.getItem('cmNoSoundTip')==='1') noSoundTip=1; }catch(e){}

function tipShow(t){
  if(!t){ tip.style.display='none'; return; }
  tip.textContent=t;
  tip.style.display='block';
}

// ---------------------------------------------------------------- 连接
var ws=null, wsTries=0;
// 哑连接自愈（203 章欠账）：锁屏进 Doze 时 App 的收流线程可能冻在 read() 上，
// TCP 没断、onclose 不来，页面就一直停在最后一帧。任何一条消息（PCM / 参数集 /
// 视频 / 图片 / 文本）都算心跳；超过沉默阈值就主动 close，让 onclose 的重连生效。
//
// 阈值从 12s 提到 20s：特斯拉真机上「页面刚 joined → 解码器出首帧」本身就要 3~4 秒，
// 再叠一次 CarLife 重连空窗（十几秒），12 秒会把这段正常的静默误判成哑连接而反复
// 断线（日志里 12.4 秒一次 ws-silent 循环、每次都把画面打回 dec=none）。20 秒仍能
// 覆盖 Doze 那种分钟级冻结，不会丢掉自愈能力，但给初始化和重连留足了空窗。
var lastMsgAt=0;
var WS_SILENT_MS=20000;

function wsUrl(){
  // 跟着页面自己的协议走：https → wss；Tesla 兼容那条是明文 http → ws。
  // 车机浏览器进不了 https（没有「继续前往」可点），明文那条必须能连。
  return (location.protocol === 'http:' ? 'ws://' : 'wss://') + location.host + '/ws';
}

function send(t){
  if(ws && ws.readyState===1){
    try{ ws.send(t); return true; }catch(e){}
  }
  return false;
}

function askKey(force){
  if(!force && now()-lastKeyAsk<800) return;
  lastKeyAsk=now();
  send('RQ');
}

function connect(){
  if(ws) return;
  if(!window.WebSocket){
    tipShow('此浏览器不支持 WebSocket，无法使用。');
    return;
  }
  var s=null;
  try{ s=new WebSocket(wsUrl()); }catch(e){ s=null; }
  if(!s){
    tipShow('无法连接车机，正在重试…');
    later(connect,800);
    return;
  }
  ws=s;
  s.binaryType='arraybuffer';
  s.onopen=function(){
    wsTries=0;
    lastMsgAt=now();
    // 新连接 = 新一轮完整的降级机会。额度必须在这里清零：
    // 否则一次 WebRTC 失败(rtcTries=2)叠加图片试两次(imgTries=2)之后，之后每次
    // 重连都直接落到 noCodec —— 日志里就是「Page joined 后 128ms 报 no-webcodecs、
    // dec=none 黑屏」。（RTW 分支也清，但那只覆盖「服务端拆轨又恢复」那一种。）
    rtcTries=0;
    imgTries=0;
    sinkDead=0;
    send('H3 ${Ver.STAMP}');
    sendViewport();
    tipShow('等待画面…');
    unlockAudio();
  };
  s.onmessage=function(ev){ onMessage(ev.data); };
  s.onclose=function(){
    if(ws!==s) return;
    ws=null;
    dropAudio();
    stopSink();
    shown=0;
    var wait=Math.min(500+wsTries*400,3000);
    wsTries++;
    tipShow(wsTries>3 ? '连接中断，正在重新连接…\n（若始终失败，请重新打开本页）' : '正在重新连接…');
    later(connect,wait);
  };
  s.onerror=function(){};
}

function onMessage(d){
  lastMsgAt=now();
  if(typeof d==='string'){ onText(d); return; }
  var b;
  try{ b=new Uint8Array(d); }catch(e){ return; }
  if(b.length<1) return;
  if(b[0]===0){ onPcm(d,b); return; }
  if(b[0]===1){ onConfig(b); return; }
  if(b[0]===2){ onFrame(b); return; }
  if(b[0]===3){ onImage(b); return; }
}

function onText(s){
  if(s==='GO'){ try{ location.reload(); }catch(e){} return; }
  if(has(s,'RND ')){
    // 服务端发 `RND <mode> <webgl>`：mode=0/1/2，webgl=1 用 WebGL 后端、0 用 2D。
    // 两个参数都在 H3 握手时下发，http/https 页面都收得到。
    var parts=s.substring(4).split(/\s+/);
    var m=parseInt(parts[0],10);
    renderMode=(m===1||m===2)?m:0;
    var wg=parseInt(parts[1],10);
    canvasWebgl=(wg===1);
    // 后端换了要重建 painter：同一 canvas 不能混 WebGL/2D context，
    // 所以两套 canvas 各备一张，这里只是切标志并清掉旧的 2D 上下文引用。
    applyCanvasBackend();
    return;
  }
  if(has(s,'STUN ')){
    // 服务端在手机上跑的 STUN 端口。Tesla 跨网段时车机浏览器靠它拿 srflx 候选，
    // native 才能把媒体 UDP 打进车机。地址用 location.hostname（Tesla=6.6.6.6）。
    stunPort=parseInt(s.substring(5),10)||0;
    return;
  }
  if(has(s,'MI ')){
    // 手机 0x10035：歌名/歌手/专辑/封面/时长，交给系统媒体面板展示。
    var p=s.substring(3).split(' ');
    if(p.length>=6) applyMediaInfo(b64Text(p[0]),b64Text(p[1]),b64Text(p[2]),p[3],p[4],p[5]);
    return;
  }
  if(has(s,'MP ')){
    // 手机 0x10036：每秒一次的播放进度（毫秒）+ 可选播放状态位（车机顺带带上的）。
    // 车联侧（手机 App）暂停/恢复时 0x10026 可能迟到，MP 帧是更稳定的每秒状态源。
    var p=s.substring(3).split(' ');
    applyMediaProgress(parseInt(p[0],10)||0);
    if(p.length>1){
      var st=(p[1]==='1');
      // 每秒无条件校准 playbackState：即便 mediaSessionPlaying 已是目标值，也重写一次，
      // 防止 Chromium 用媒体元素真实状态覆盖声明后造成的卡片漂移（表现为状态晚同步数秒）。
      // setPlayback 对相同状态会跳过，所以这里只在状态相同时补写 playbackState。
      if(st!==mediaSessionPlaying) mediaPlaying(st);
      else { try{ if('mediaSession' in navigator) navigator.mediaSession.playbackState=st?'playing':'paused'; }catch(e){} }
    }
    return;
  }
  if(has(s,'MS ')){
    // 手机 0x10026 音乐模块状态：1=RUNNING，0=IDLE；同步媒体面板播放/暂停图标。
    mediaPlaying(s.substring(3)==='1');
    return;
  }
  // 车机侧多页面仲裁：新页面握手后旧页面收到 YMS 让出系统媒体会话（停静音锚点、
  // 注销方控 handler），旧页面关掉后仍活着的那页收到 RMS 重新接管。只动媒体会话，
  // 视频/音频照收，画面不受影响。
  if(s==='YMS'){ yieldMediaSession(); return; }
  if(s==='RMS'){ reclaimMediaSession(); return; }
  if(s==='BYE'){ stopSink(); shown=0; send('IDLE'); tipShow('车机已断开投屏'); return; }
  if(s==='QUIT'){ stopSink(); send('IDLE'); return; }
  if(s==='BUSY'){ tipShow('已有一个页面正在播放画面\n请关闭其他标签页后重试'); return; }
  if(s==='ARESET'){ dropAudio(); return; }
  if(has(s,'RTO ')){ onRtcOffer(s.substring(4)); return; }
  if(s==='RTN'){
    // 车机说参数集还没到：过一会儿再要
    later(function(){ if(sink && sink.kind==='rtc' && rtc===null) send('RTS'); },800);
    return;
  }
  if(s==='RTX'){
    // **车机先拆的**：它已经不要这条轨道了，回 RTF 只会让它再拆一次。
    // 同时把重试次数用光 —— 车机说没了就是没了，别再要一遍。
    if(sink && sink.kind==='rtc'){
      rtcTries=2;
      rtcFail('rtc-server-stop', false);
    }
    return;
  }
  if(s==='RTW'){
    // 链路重连后又活过来了（新参数集到达）：服务端给被 RTX 踢到 JPEG 的页面
    // 一次翻盘机会。只对当前停在图片模式、且是被服务端拆轨降下来的页面生效；
    // 已经在 WebRTC / WebCodecs 正常放的不动，免得正常页面被反复重建。
    if(sink && sink.kind==='img' && rtcTries>=2){
      warn('rtc-relink-retry');
      // 关键：把 WebRTC 的额度还回来，否则 startSink 又跳过它回到 JPEG。
      // imgTries 一起清，免得多次重连后连降级路径都用光。
      rtcTries=0;
      imgTries=0;
      stopSink();
      startSink();
    }
    return;
  }
  if(has(s,'ERR ')){
    // 服务端明确说这条路走不通（图片模式的建立失败）
    warn('server-err');
    sinkDead=1;
    tipShow('手机端未能开始发送画面。\n请确认手机上已开启浏览器模式，然后刷新本页。');
    return;
  }
  if(s==='VRESET'){ recover('server-reset'); return; }
  if(has(s,'CFG ')){
    var p=s.split(' ');
    var w=parseInt(p[1],10)||0, h=parseInt(p[2],10)||0;
    var r=parseInt(p[3],10)||0, c=parseInt(p[4],10)||0;
    if(w>0 && h>0){ picW=w; picH=h; }
    if(r>0) rate=r;
    if(c>0) ch=c;
    return;
  }
}

// ---------------------------------------------------------------- 触摸
function frameSize(){
  // WebCodecs 帧尺寸：cw/chh 是当前帧尺寸，不依赖画在 cv(WebGL) 还是 cv2(2D) 上。
  if(sink && sink.kind==='wc' && cw>0 && chh>0) return [cw, chh];
  if(sink && sink.kind==='wc' && cv.width) return [cv.width, cv.height];
  if(sink && sink.kind==='img' && imgFront>=0 && ivs[imgFront]){
    // 图片模式下「画面多大」就是这张 <img> 的真实像素 —— 触控按它换算比例
    var el=ivs[imgFront];
    if(el.naturalWidth) return [el.naturalWidth, el.naturalHeight];
  }
  return [picW, picH];
}
// ---------------------------------------------------------------- 触摸
// 单指走 `T <action> <x> <y>`；**第二根手指按下后走 `T2 <action> <x1> <y1> <x2> <y2>`**，
// 对端按 Android 的动作码处理（261 = POINTER_DOWN|1<<8，262 = POINTER_UP|1<<8）。
//
// **这里绝不缩放画面**：用户要的是「像本机投屏那样缩放地图」—— 两根手指必须原样
// 转给手机，让应用自己处理。在浏览器里 transform 放大只会把画面拉糊，地图并不会动。
var pts={}, order=[], down=false, lastT=0, lx=0, ly=0;

function pid(e){ return (e && e.pointerId!==undefined) ? e.pointerId : 0; }
function addPt(e){
  var id=pid(e);
  if(pts[id]) return;
  pts[id]={ x:(e.clientX||0), y:(e.clientY||0) };
  order.push(id);
}
function delPt(e){
  var id=pid(e);
  if(pts[id]) delete pts[id];
  var i=order.indexOf(id);
  if(i>=0) order.splice(i,1);
}
function normXY(x,y){
  var r=wrap.getBoundingClientRect(), cw=r.width, chh=r.height;
  var fs=frameSize(), iw=fs[0], ih=fs[1];
  if(!iw || !ih || !cw || !chh) return null;
  // 画面按 object-fit:contain 铺，黑边不算画面
  var sc=Math.min(cw/iw, chh/ih), dw=iw*sc, dh=ih*sc;
  var ox=(cw-dw)/2, oy=(chh-dh)/2;
  var nx=(x-r.left-ox)/dw, ny=(y-r.top-oy)/dh;
  if(nx<0)nx=0; if(nx>1)nx=1; if(ny<0)ny=0; if(ny>1)ny=1;
  return [nx,ny];
}
function ptNorm(i){
  var q=pts[order[i]];
  return q ? normXY(q.x,q.y) : null;
}
function p1(e){ return normXY(e.clientX||0, e.clientY||0); }

function sendT(a,x,y){ send('T '+a+' '+x.toFixed(4)+' '+y.toFixed(4)); }
function sendT2(a,b,c){
  send('T2 '+a+' '+b[0].toFixed(4)+' '+b[1].toFixed(4)
      +' '+c[0].toFixed(4)+' '+c[1].toFixed(4));
}

// 点在按钮/面板上就交给它们自己的 click —— 在 pointerdown 里 preventDefault
// 会把随后的 click 一起吞掉（PC 上「点一下没反应、点两下才行」就是这个）
function uiTarget(t){
  while(t && t.id!==undefined){
    if(t.id==='fs'||t.id==='gear'||t.id==='cfg'||t.id==='asp'||t.id==='tapNo') return true;
    t=t.parentNode;
  }
  return false;
}

function onDown(e){
  if(!e) return;
  if(uiTarget(e.target)) return;
  if(e.preventDefault) e.preventDefault();
  firstGesture();
  addPt(e);
  if(order.length===1){
    var p=p1(e); if(!p) return;
    down=true; lastT=0; lx=p[0]; ly=p[1];
    if(e.pointerId!==undefined && wrap.setPointerCapture){
      try{ wrap.setPointerCapture(e.pointerId); }catch(ig){}
    }
    sendT(0,lx,ly);
    return;
  }
  if(order.length===2){
    var a=ptNorm(0), b=ptNorm(1);
    if(!a || !b) return;
    // 第二根按下：这一笔从单指切到复合通道
    sendT2(261,a,b);
    down=false;
    return;
  }
}

function onMove(e){
  if(!e) return;
  var id=pid(e);
  if(pts[id]){ pts[id].x=(e.clientX||0); pts[id].y=(e.clientY||0); }
  var t=now();
  if(order.length>=2){
    if(e.preventDefault) e.preventDefault();
    if(t-lastT<16) return; lastT=t;
    var a=ptNorm(0), b=ptNorm(1);
    if(a && b) sendT2(2,a,b);
    return;
  }
  if(!down) return;
  if(e.preventDefault) e.preventDefault();
  if(t-lastT<16) return; lastT=t;
  var p=p1(e); if(!p) return;
  lx=p[0]; ly=p[1]; sendT(2,lx,ly);
}

function onUp(e){
  if(!e) return;
  var two=order.length>=2;
  var a=two?ptNorm(0):null, b=two?ptNorm(1):null;
  delPt(e);
  if(two && a && b){
    // 抬起的是其中一根：先报 POINTER_UP，剩下那根再按一次单指继续
    sendT2(262,a,b);
    if(order.length===1){
      var p=ptNorm(0);
      if(p){ lx=p[0]; ly=p[1]; down=true; sendT(0,lx,ly); return; }
    }
    down=false;
    return;
  }
  if(!down) return;
  down=false;
  if(e.preventDefault) e.preventDefault();
  sendT(1,lx,ly);
}

// ---------------------------------------------------------------- 鼠标滚轮
// 手机应用只认触摸，没有"滚轮"这个概念，所以滚轮要**翻译成一次上下滑动**。
//
// 但一步跳到目标位置会被应用当成"一次很猛的拖动"（地图直接飞出去、列表没有惯性）。
// 这里做成**平滑滚动**：滚轮只改"目标位置"，每 16ms 用缓动朝目标走一小步，
// 松手后停住再抬手指。速度比直觉慢一点，屏幕内容才跟得上眼睛。
var wheelP=null, wheelY=0, wheelTarget=0, wheelStepTimer=0, wheelIdleTimer=0;

function wheelEnd(){
  if(wheelStepTimer){ clearTimeout(wheelStepTimer); wheelStepTimer=0; }
  if(wheelIdleTimer){ clearTimeout(wheelIdleTimer); wheelIdleTimer=0; }
  if(wheelP){ sendT(1,wheelP[0],wheelY); wheelP=null; }
}

// 收尾必须**自己安排**：以前靠「停手 180ms」那条计时器，如果那一刻还在缓动中，
// 它直接 return 就再也没人负责抬起手指 —— 对端会一直按着，后续点击全废。
function wheelScheduleEnd(ms){
  if(wheelIdleTimer){ clearTimeout(wheelIdleTimer); wheelIdleTimer=0; }
  wheelIdleTimer=later(function(){
    wheelIdleTimer=0;
    if(!wheelP) return;
    if(Math.abs(wheelTarget-wheelY)>0.002){ wheelScheduleEnd(60); return; }
    wheelEnd();
  },ms);
}

function wheelTick(){
  wheelStepTimer=0;
  if(!wheelP) return;
  var d=wheelTarget-wheelY;
  if(Math.abs(d)<0.0015){
    if(wheelY!==wheelTarget){ wheelY=wheelTarget; sendT(2,wheelP[0],wheelY); }
    wheelScheduleEnd(120);       // 到位了：再等 120ms 收尾
    return;
  }
  // 缓动：每 16ms 走剩余距离的 30% —— 起步快、收尾软，和真实惯性接近
  wheelY+=d*0.30;
  sendT(2,wheelP[0],wheelY);
  wheelStepTimer=later(wheelTick,16);
}

function onWheel(e){
  if(!e) return;
  if(uiTarget(e.target)) return;          // 面板里的滚动交给面板
  if(e.preventDefault) e.preventDefault();
  if(down || order.length){                // 正按着手指时忽略滚轮，免得两笔手势打架
    return;
  }
  var p=normXY(e.clientX||0, e.clientY||0);
  if(!p) return;
  if(!wheelP){
    wheelP=p;
    wheelY=p[1];
    wheelTarget=p[1];
    sendT(0,p[0],wheelY);
  }
  // 向下滚（deltaY>0）= 想看后面的内容 = 手指往上移（y 变小）。
  // 0.0006 是"一格 100 单位 ≈ 6% 画面高度"，比上一版慢一半。
  wheelTarget=Math.max(0,Math.min(1,wheelTarget-(e.deltaY||0)*0.0006));
  if(!wheelStepTimer) wheelStepTimer=later(wheelTick,16);
  wheelScheduleEnd(180);
}

function bindTouch(){
  if(window.PointerEvent){
    wrap.addEventListener('pointerdown',onDown,false);
    wrap.addEventListener('pointermove',onMove,false);
    wrap.addEventListener('pointerup',onUp,false);
    wrap.addEventListener('pointercancel',onUp,false);
  }else{
    wrap.addEventListener('touchstart',function(e){ onDown(e.touches[0]); },false);
    wrap.addEventListener('touchmove',function(e){ onMove(e.touches[0]); },false);
    wrap.addEventListener('touchend',onUp,false);
    wrap.addEventListener('mousedown',onDown,false);
    wrap.addEventListener('mousemove',onMove,false);
    wrap.addEventListener('mouseup',onUp,false);
  }
  // 滚轮必须显式 passive:false，否则 preventDefault 会被浏览器忽略
  try{ wrap.addEventListener('wheel',onWheel,{passive:false}); }
  catch(e){ wrap.addEventListener('wheel',onWheel,false); }
}

// ---------------------------------------------------------------- 音频
// PCM 走 WS 的二进制帧（[0][pad] + S16LE），播放交给 AudioWorklet：
// 环形缓冲 + 目标水位 80ms（欠载过就加到最多 300ms）+ ±1% 变速消除晶振漂移，
// 超过 1.5 秒直接跳到目标水位（切后台回来不补放旧声音）。
var actx=null, anode=null, legacy=0, asr=0, silentUrl=null;
var chunk=null, clen=0, nextAt=0, phase=0, step=0, prev=0, havePrev=false;

// 浏览器端媒体控制中心：用 navigator.mediaSession 接管系统媒体面板与方控键。
// 歌名/歌手/专辑/封面由车机从 CarLife 0x10035 转来（MI），进度来自 0x10036（MP）；
// 方控动作发 `MK <keycode>` 给车机：play31/pause32 走 0x18028 模块控制+硬键兼容，
// next16/prev15 走 0x68008 硬键；playpause 发内部切换码 33，车机按 0x10026 判方向。
// CarLife 没有 HU→MD 的进度拖动命令，进度只读；不注册 seek 动作。
var mediaSessionReady=false, mediaSessionPlaying=false;
// 多标签页时系统媒体卡片只能有一个宿主：让出方停锚点+注销 handler，由新页面接管。
// anchorRetry 记录「锚点还没真正 playing」时已经补过几次 act，成功即清零。
var mediaSessionYielded=false, anchorRetry=0, anchorRetryTimer=null;
var mediaDurationSec=0;
// 封面合并：手机对同一首歌会先发低清图、紧接着补发高清图。
// 每次直接 new MediaMetadata 会让系统卡片定格在先到的低清图上，所以这里攒 350ms，
// 期间同一首歌只保留最大的那张图，再一次性提交。
var mediaArtKey='', mediaPending=null, mediaApplyTimer=null;

// 系统级媒体会话（Android 通知栏/锁屏/方控）能不能出现，取决于浏览器是否认为
// 「有真实 <audio>/<video> 媒体元素在播放且拿到音频焦点」。Chrome 官方明确：
// 纯 Web Audio 的音频不会触发媒体通知，必须经 audio 元素播放；且媒体时长 >=5 秒
// 才会申请完整音频焦点。网易云/B站网页靠的就是真实媒体元素。
// msa 挂一段运行时生成的 10 秒静音 WAV 循环播放，专门拿音频焦点、让系统出卡片；
// 真实 PCM 仍走 AudioWorklet -> destination 出声，两条路互不干扰。
// 静音 WAV 在运行时拼 byte 再 btoa，避免把巨大的 base64 常量塞进 dex。
function makeSilentWav(){
  var rate=8000, sec=10, n=rate*sec, len=44+n;
  var buf=new Uint8Array(len), dv=new DataView(buf.buffer);
  function tag(o,s){ for(var i=0;i<s.length;i++) buf[o+i]=s.charCodeAt(i); }
  tag(0,'RIFF'); dv.setUint32(4,36+n,true); tag(8,'WAVE');
  tag(12,'fmt '); dv.setUint32(16,16,true);
  dv.setUint16(20,1,true);       // PCM
  dv.setUint16(22,1,true);       // mono
  dv.setUint32(24,rate,true); dv.setUint32(28,rate,true);
  dv.setUint16(32,1,true); dv.setUint16(34,8,true);   // 8-bit
  tag(36,'data'); dv.setUint32(40,n,true);
  for(var i=44;i<len;i++) buf[i]=128;   // 8-bit 静音中心值，无声音
  var bin='';
  for(var i=0;i<len;i++) bin+=String.fromCharCode(buf[i]);
  return 'data:audio/wav;base64,'+btoa(bin);
}
// 上一曲/下一曲是「能力声明型」handler：Chromium 只在媒体元素真正进入 playing、
// 会话 active 之后注册才认；页面加载早期注册会被车机忽略、按钮置灰（play/pause
// 是浏览器自动处理所以一直可用）。setActionHandler 幂等，重复注册无害，
// 所以锚点 play() resolve 后再声明一次，确保车机把 skip 按钮点亮。
function registerSkipActions(){
  try{
    if(!('mediaSession' in navigator)) return;
    navigator.mediaSession.setActionHandler('nexttrack',function(){ send('MK 16'); });
    navigator.mediaSession.setActionHandler('previoustrack',function(){ send('MK 15'); });
  }catch(e){}
}
function playingSilent(){
  if(!msa) return;
  try{
    if(!silentUrl){ silentUrl=makeSilentWav(); msa.src=silentUrl; }
    var armed=function(){ registerSkipActions(); };
    if(!msa.paused){ armed(); return; }   // 已在播，幂等，但仍补一次 skip 声明
    var p=msa.play();
    if(p&&p['then']) p['then'](armed,function(){});
    else armed();
  }catch(e){}
}
// 锚点跟随真实播放状态：Chromium 在声明 playbackState=paused 时会用媒体元素的
// 真实状态推断，元素 playing 就推断成 playing、系统卡片永远显示「暂停」按钮，
// 点恢复发出来的还是 pause(32)。必须真 pause 元素，卡片才切「播放」按钮、发 play(31)。
function syncAnchor(on){
  if(!msa) return;
  try{
    if(on){
      if(!silentUrl){ silentUrl=makeSilentWav(); msa.src=silentUrl; }
      var p=msa.play();
      if(p&&p['catch']) p['catch'](function(){});
    }else{
      msa.pause();
    }
  }catch(e){}
}
// 解除静音：内容是数字静音（无声音），但 unmuted 元素才会申请音频焦点，
// Android 系统才把会话显示为「正在播放的媒体」并接受方控。页面加载即调，
// 手势里再补一次供个别仍拦截自动播放的浏览器兜底。
function anchorLive(){ return !!(msa && !msa.paused && !msa.muted); }
function stopAnchorRetry(){
  if(anchorRetryTimer){ clearTimeout(anchorRetryTimer); anchorRetryTimer=null; }
  anchorRetry=0;
}
/**
 * 车机内核上 chrome 的 autoplay 策略常把无手势的 play() 拒掉，且拒绝的 promise 被吞。
 * 激活后检查锚点是否真的在播：没有就按 0.6s→1.2s→2.4s→4s 退避重试，
 * 直到成功（或拿到真实手势）；已 playing 则整条链路 no-op。
 */
function activateSilent(){
  if(!msa) return;
  try{ msa.muted=false; }catch(e){}
  playingSilent();
  registerSkipActions();
  if(anchorLive()){
    stopAnchorRetry();
  }else{
    scheduleAnchorRetry();
  }
}
function scheduleAnchorRetry(){
  if(anchorRetryTimer || anchorLive() || mediaSessionYielded) return;
  if(anchorRetry>=4) return;                 // 退避到 4s 仍失败就等真实手势/下次握手
  var delay=[600,1200,2400,4000][anchorRetry++];
  anchorRetryTimer=setTimeout(function(){
    anchorRetryTimer=null;
    if(mediaSessionYielded) return;
    if(anchorLive()){ stopAnchorRetry(); return; }
    try{ msa.muted=false; }catch(e){}
    if(msa.play && msa.paused){
      try{ var p=msa.play(); if(p&&p['catch']) p['catch'](function(){}); }catch(e){}
    }
    registerSkipActions();
    if(anchorLive()) stopAnchorRetry(); else scheduleAnchorRetry();
  },delay);
}
/**
 * 让出系统媒体会话：多标签页并存时，系统卡片只认一个宿主。旧页面若还留着锚点在
 * 播、handler 还注册着，会和刚连上的页面抢音频焦点，结果谁都建不起卡片、方控失效。
 * 只让出媒体会话，视频/音频照常收，不影响投屏画面。
 */
function yieldMediaSession(){
  mediaSessionYielded=true;
  stopAnchorRetry();
  try{ if(msa){ msa.pause(); msa.muted=true; } }catch(e){}
  try{
    if('mediaSession' in navigator){
      var acts=['play','pause','stop','nexttrack','previoustrack','playpause',
                'seekto','seekbackward','seekforward'];
      for(var i=0;i<acts.length;i++){
        try{ navigator.mediaSession.setActionHandler(acts[i],null); }catch(e){}
      }
      try{ navigator.mediaSession.metadata=null; }catch(e){}
    }
  }catch(e){}
  mediaSessionReady=false;
}
/** 重新接管：让出方在新页面断开后恢复媒体会话。 */
function reclaimMediaSession(){
  if(!mediaSessionYielded) return;
  mediaSessionYielded=false;
  setupMediaSession();
  activateSilent();
}

function setupMediaSession(){
  if(mediaSessionReady || mediaSessionYielded) return;
  try{
    if(!('mediaSession' in navigator)) return;
    // 先把 metadata / action / playbackState 全部设好；媒体元素一进入 playing，
    // 浏览器立刻把这份会话提升为系统级，此时信息必须已就绪。
    try{ navigator.mediaSession.metadata=new MediaMetadata({
      title:'CarOne 投屏', artist:'手机媒体 · 方控可控制', album:'CarOne'
    }); }catch(e){}
    var act=function(name,code){
      try{ navigator.mediaSession.setActionHandler(name,function(){
        // 本地立即同步锚点 + playbackState，系统卡片按钮马上切换，不用等手机回推 MS。
        if(code===31) setPlayback(true);
        else if(code===32) setPlayback(false);
        send('MK '+code);
      }); }catch(e){}
    };
    act('play',31); act('pause',32); act('stop',32);
    registerSkipActions();   // 早期先注册一次兜底；会话 active 后还会再声明（见 playingSilent/activateSilent）
    try{ navigator.mediaSession.setActionHandler('playpause',function(){
      setPlayback(!mediaSessionPlaying);
      send('MK 33');
    }); }catch(e){}
    // CarLife 规范里 0x10036 只是 MD→HU 的进度通知，没有 HU→MD 的拖动命令；
    // 上游那张常量表里的 0x30005 实机发出去也没反应。显式注销 seek 动作，
    // 系统媒体面板就不显示可拖动的进度条，只保留只读进度展示。
    try{ navigator.mediaSession.setActionHandler('seekto',null); }catch(e){}
    try{ navigator.mediaSession.setActionHandler('seekbackward',null); }catch(e){}
    try{ navigator.mediaSession.setActionHandler('seekforward',null); }catch(e){}
    try{ navigator.mediaSession.playbackState=mediaSessionPlaying?'playing':'paused'; }catch(e){}
    playingSilent();                  // 起 10 秒静音锚点（随后 activateSilent 解除静音）
    mediaSessionReady=true;
  }catch(e){}
}
// 唯一的播放态同步入口：改 playbackState + 只在状态真正翻转时动锚点。
// Chromium 的「实际 playbackState」优先取媒体元素真实状态，声明会被它覆盖，
// 所以必须让锚点跟随；但反复 pause/play 同一个元素会让 Chromium 音频焦点状态机
// 抖动，表现为「要等很久才能再次暂停/恢复」。加 changed 判定：状态没变就不动元素。
function setPlayback(on){
  on=!!on;
  // 关键：状态没变就整个跳过。重复写 playbackState 会喂 Chromium 通知节流器
  // （500ms 窗口内新更新级联再排），把按钮响应拖到数秒。手机暂停时 0x10026
  // 连发多条、加上 MP 帧每秒校准，只有第一次真正翻转该生效。
  if(on===mediaSessionPlaying) return;
  mediaSessionPlaying=on;
  try{ if(!('mediaSession' in navigator)) return;
    navigator.mediaSession.playbackState=on?'playing':'paused';
  }catch(e){}
  syncAnchor(on); pushPosition();   // 切换时用缓存的最新进度提交一次
}
function mediaPlaying(on){
  setupMediaSession();
  setPlayback(on);
}
function b64Bytes(s){
  if(!s||s==='-'||s==='null') return null;
  try{
    var bin=atob(s), out=new Uint8Array(bin.length);
    for(var i=0;i<bin.length;i++) out[i]=bin.charCodeAt(i);
    return out;
  }catch(e){ return null; }
}
function b64Text(s){
  var a=b64Bytes(s);
  if(!a) return '';
  try{ return new TextDecoder('utf-8').decode(a); }
  catch(e){ var t=''; for(var i=0;i<a.length;i++) t+=String.fromCharCode(a[i]); return t; }
}
// 手机对同一首歌常连发两张封面：先低清缩略图、再高清大图。
// 若每次都直接写 metadata，系统媒体卡片会定格在先到的低清图上。这里攒 350ms，
// 同一首歌（歌名+歌手+专辑为 key）只保留字节数最大的那张，再一次性提交给 mediaSession。
function applyMediaInfo(song,artist,album,artB64,duration,mode){
  mediaDurationSec=Math.max(0,parseInt(duration,10)||0);
  var key=(song||'')+'|'+(artist||'')+'|'+(album||'');
  var artLen=(artB64&&artB64!=='-')?artB64.length:0;
  var fresh=(key!==mediaArtKey);
  if(!fresh && mediaPending && artLen < (mediaPending.artLen||0)) return;  // 低清不盖高清
  mediaArtKey=key;
  mediaPending={song:song,artist:artist,album:album,artB64:artB64,artLen:artLen};
  if(mediaApplyTimer){ clearTimeout(mediaApplyTimer); mediaApplyTimer=null; }
  mediaApplyTimer=setTimeout(function(){
    mediaApplyTimer=null;
    var m=mediaPending; if(!m) return;
    try{
      if(!('mediaSession' in navigator)) return;
      setupMediaSession();
      // 封面用 data: URI 而不是 blob: URL —— 系统媒体通知/锁屏是独立进程，
      // 加载不了页面内的 blob: URL；data: URI 内嵌字节，系统进程能解析。
      var art=b64Bytes(m.artB64), artType='image/jpeg', artSrc='';
      if(art&&art.length>4){
        if(art[0]===0x89&&art[1]===0x50) artType='image/png';
        artSrc='data:'+artType+';base64,'+m.artB64;
      }
      var base={title:m.song||'CarOne 投屏', artist:m.artist||'手机媒体', album:m.album||'CarOne'};
      var commit=function(sizes){
        navigator.mediaSession.metadata=new MediaMetadata(Object.assign({},base,{
          artwork:artSrc?[{src:artSrc,sizes:sizes,type:artType}]:[]
        }));
        // 换歌重设 metadata 后 Chromium 可能重算 action 位，补一次 skip 声明防止按钮变灰。
        registerSkipActions();
      };
      if(!artSrc){ commit(''); return; }
      // 先探测真实像素再声明 sizes，避免系统按错误尺寸缩放。
      // 探测到真实宽高后原图以真实尺寸提交（不加任何缩放），让系统取到最高分辨率。
      var probe=new Image(), token=mediaArtKey;
      probe.onload=function(){
        if(token!==mediaArtKey) return;             // 期间换了歌，丢弃旧图
        var w=probe.naturalWidth||512, h=probe.naturalHeight||512;
        commit(w+'x'+h);
      };
      probe.onerror=function(){ if(token===mediaArtKey) commit('512x512'); };
      probe.src=artSrc;
    }catch(e){}
  },fresh?60:350);   // 换歌快速提交；同一首歌等高清补齐
}
// 显示真实歌曲进度。CarLife 没有 HU→MD 的拖动命令（0x30005 实机无反应），
// seek 动作在 setupMediaSession 里已注销（handler=null），系统卡片即使画了进度条
// 也拖不动 —— 这是「显示进度但不可拖」。
// 关键：Chromium 的 MediaNotificationManager 有 500ms 通知节流器，窗口内每次更新
// 都会级联再排 500ms。若每秒都 setPositionState，方控/卡片按钮会被拖到几秒才响应
// （实测 3~4 秒才能再次暂停/恢复）。所以进度降频到每 5 秒提交一次，避开级联；
// 按钮切换时（setPlayback）强制提交缓存的最新进度，保证状态准确。
var mediaPosMs=0, mediaPosAt=0;
function pushPosition(){
  try{
    if(!('mediaSession' in navigator)) return;
    if(mediaDurationSec<=0) return;
    navigator.mediaSession.setPositionState({
      duration:mediaDurationSec, playbackRate:1, position:Math.max(0,mediaPosMs)/1000
    });
    mediaPosAt=Date.now();
  }catch(e){}
}
function applyMediaProgress(ms){
  mediaPosMs=Math.max(0,ms);
  if(Date.now()-mediaPosAt>=5000) pushPosition();   // 每秒帧，5 秒才推一次，避开通知节流
}

var PLAYER=[
  "const MIN_T=0.08,MAX_T=0.30,STEP_T=0.04,LIMIT=1.50;",
  "registerProcessor('carlink-audio',class extends AudioWorkletProcessor{",
  "  constructor(){super();this.s=null;this.port.onmessage=e=>this.recv(e.data);}",
  "  recv(m){",
  "    if(m.reset){this.s=null;return;}",
  "    let s=this.s;",
  "    if(!s||s.rate!==m.rate||s.ch!==m.ch){",
  "      const cap=Math.ceil(m.rate*LIMIT*2);",
  "      s={rate:m.rate,ch:m.ch,cap:cap,ring:new Float32Array(cap*m.ch),",
  "         w:0,r:0,playing:false,target:MIN_T,starvedAt:-1};",
  "      this.s=s;",
  "    }",
  "    const pcm=new Int16Array(m.pcm, m.off||0),frames=(pcm.length/s.ch)|0;",
  "    for(let i=0;i<frames;i++){",
  "      const at=((s.w+i)%s.cap)*s.ch;",
  "      for(let c=0;c<s.ch;c++)s.ring[at+c]=pcm[i*s.ch+c]/32768;",
  "    }",
  "    s.w+=frames;",
  "    if(s.w-s.r>s.rate*LIMIT)s.r=s.w-s.rate*s.target;",
  "  }",
  "  process(_,outputs){",
  "    const out=outputs[0],n=out[0].length,s=this.s;",
  "    if(!s)return true;",
  "    let fill=s.w-s.r;",
  "    if(!s.playing){",
  "      if(fill<s.rate*s.target)return true;",
  "      if(s.starvedAt>=0&&currentTime-s.starvedAt<0.5)s.target=Math.min(MAX_T,s.target+STEP_T);",
  "      s.playing=true;",
  "    }",
  "    const err=fill/s.rate-s.target;",
  "    const speed=1+Math.max(-0.01,Math.min(0.01,err*0.05));",
  "    const stepS=s.rate/sampleRate*speed,C=s.ch;",
  "    for(let i=0;i<n;i++){",
  "      const index=Math.floor(s.r);",
  "      if(index+1>=s.w){s.playing=false;s.starvedAt=currentTime;break;}",
  "      const f=s.r-index,p=(index%s.cap)*C,q=((index+1)%s.cap)*C;",
  "      for(let c=0;c<out.length;c++){",
  "        const k=Math.min(c,C-1),a=s.ring[p+k];",
  "        out[c][i]+=a+(s.ring[q+k]-a)*f;",
  "      }",
  "      s.r+=stepS;",
  "    }",
  "    return true;",
  "  }",
  "});"
].join('\n');

function resumeAudio(){
  if(!actx) return;
  try{
    if(actx.state==='suspended' && actx.resume){
      var pr=actx.resume();
      // resume 是异步的，resolve 之后状态才变 running —— 这时才有资格要声音
      if(pr && pr.then) pr.then(function(){ askSound(); },function(){});
    }
  }catch(e){}
  askSound();
}
function unlockAudio(){
  if(actx){
    resumeAudio();
    return;
  }
  var AC=window.AudioContext||window.webkitAudioContext;
  if(!AC) return;
  try{ actx=new AC(); }catch(e){ return; }
  asr=actx.sampleRate||48000;
  try{
    actx.onstatechange=function(){
      if(actx.state==='running') askSound();
    };
  }catch(e){}
  resumeAudio();
  if(!actx.audioWorklet){ legacyStart(); return; }
  var url=null;
  try{
    url=URL.createObjectURL(new Blob([PLAYER],{type:'text/javascript'}));
    actx.audioWorklet.addModule(url).then(function(){
      try{ URL.revokeObjectURL(url); }catch(e){}
      try{
        anode=new AudioWorkletNode(actx,'carlink-audio',{numberOfInputs:0,outputChannelCount:[2]});
        // 真实 PCM 直连 destination 出声。
        // 系统媒体卡片另走 msa 的 10 秒静音 WAV 锚点：Android Chrome 只认「真实
        // media element 在播且时长 >=5 秒、unmuted 拿到焦点」，Web Audio / MediaStream
        // 都不申请音频焦点，所以两者必须分开：声音走 Web Audio，卡片走静音锚点。
        anode.connect(actx.destination);
        askSound();
      }catch(e){ anode=null; legacyStart(); }
    },function(){
      try{ URL.revokeObjectURL(url); }catch(e){}
      legacyStart();
    });
  }catch(e){ legacyStart(); }
}

// 点击提醒：不再判断有没有声音，默认每次打开页面都提示。点画面只 hideTap（下次还弹），
// 只有点气泡里的「不再提醒」才写 cmNoSoundTip=1 永久关闭，齿轮里可以随时再打开。
// 文案跟「自动全屏」走。
function tapLabel(){
  if(tapText) tapText.textContent = autoFs ? '点一下开启声音和全屏' : '点一下开启声音';
  if(tapSub) tapSub.textContent = '画面会照常播放，声音要一次点击才能放';
}
function hideTap(){
  if(tapEl && tapEl.style.display!=='none') tapEl.style.display='none';
}
function showTap(){
  if(!tapEl || noSoundTip) return;
  tapLabel();
  tapEl.style.display='flex';
}
/** 只有「不再提醒」按钮 / 齿轮开关会调它；点画面本身不改这个标志。 */
function setNoSoundTip(v){
  noSoundTip = v ? 1 : 0;
  try{
    if(noSoundTip) localStorage.setItem('cmNoSoundTip','1');
    else localStorage.removeItem('cmNoSoundTip');
  }catch(ig){}
  cfgPaint();
  if(noSoundTip) hideTap(); else showTap();
}
function askSound(){
  // **只在 AudioContext 真的在跑的时候才要声音**：若浏览器仍拦截自动播放，它是
  // suspended，这时让服务端开音频只会把 PCM 灌进一个不出声的环形缓冲，
  // 攒满 1.5 秒再被丢掉 —— 用户听到的是「解锁之后先静一下」。
  if(!actx) return;
  try{ if(actx.state!=='running') return; }catch(e){}
  send('S');
}

function dropAudio(){
  if(anode){ try{ anode.port.postMessage({reset:true}); }catch(e){} }
  if(legacy){ clen=0; nextAt=0; phase=0; step=0; havePrev=false; }
}

function legacyStart(){
  if(legacy) return;
  legacy=1;
  chunk=new Float32Array(4096);
  clen=0;
  askSound();
}
function schedule(buf){
  var t=nextAt;
  if(t < actx.currentTime+0.02) t=actx.currentTime+0.2;
  var src=actx.createBufferSource();
  src.buffer=buf;
  src.connect(actx.destination);
  try{ src.start(t); }catch(e){ return; }
  nextAt=t+buf.duration;
}
function flushChunk(){
  if(!actx || clen<=0) return;
  var n=clen; clen=0;
  var buf=actx.createBuffer(1,n,asr);
  buf.getChannelData(0).set(chunk.subarray(0,n));
  schedule(buf);
}
function push(x){
  if(!actx) return;
  chunk[clen++]=x;
  if(clen>=chunk.length) flushChunk();
}
function feed(x){
  if(!asr || asr===rate){ push(x); return; }
  if(step===0) step=asr/rate;
  if(!havePrev){ prev=x; havePrev=true; return; }
  while(phase<1){ push(prev+(x-prev)*phase); phase+=step; }
  phase-=1; prev=x;
}
function onPcm(buf,b){
  if(b.length<=2) return;
  if(anode){
    try{ anode.port.postMessage({rate:rate,ch:ch,pcm:buf,off:2},[buf]); return; }catch(e){}
  }
  if(!legacy || !actx) return;
  var i16=new Int16Array(buf,2), n=(i16.length/ch)|0, k, c, v;
  for(k=0;k<n;k++){
    v=0;
    for(c=0;c<ch;c++) v+=i16[k*ch+c];
    feed(v/ch/32768);
  }
}

// ---------------------------------------------------------------- 视频
// 服务端把 H.264 **原样**转发，页面只做两件事：把 Annex-B 转 AVCC（长度前缀），
// 交给解码器；把解出来的帧用 WebGL 画到 canvas。
var hex2=function(n){ n=n&255; return (n<16?'0':'')+n.toString(16); };

// Annex-B → AVCC（4 字节长度前缀）。混进一个没改写长度的 NAL，整个样本就废了，
// 解码器不报错、只是不出画 —— 所以这函数有独立的字节测试（.tmp/avcc_test.js）。
function toAvcc(b){
  var at=[], p=0, n=b.length;
  while(p+3<n){
    if(b[p]===0 && b[p+1]===0){
      if(b[p+2]===1){ at.push([p,3]); p+=3; continue; }
      if(b[p+3]===1){ at.push([p,4]); p+=4; continue; }
    }
    p++;
  }
  if(!at.length) return null;
  var total=0, k, s0, e0;
  for(k=0;k<at.length;k++){
    s0=at[k][0]+at[k][1];
    e0=(k+1<at.length)?at[k+1][0]:n;
    if(e0>s0) total+=4+(e0-s0);
  }
  if(!total) return null;
  var out=new Uint8Array(total), w=0, len;
  for(k=0;k<at.length;k++){
    s0=at[k][0]+at[k][1];
    e0=(k+1<at.length)?at[k+1][0]:n;
    if(e0<=s0) continue;
    len=e0-s0;
    out[w++]=(len>>>24)&255; out[w++]=(len>>>16)&255; out[w++]=(len>>>8)&255; out[w++]=len&255;
    out.set(b.subarray(s0,e0),w); w+=len;
  }
  return out;
}

function avcC(sps,pps){
  var out=new Uint8Array(11+sps.length+pps.length), a=0;
  out[a++]=1;
  out[a++]=sps[1];
  out[a++]=sps[2];
  out[a++]=sps[3];
  out[a++]=0xff;                  // lengthSizeMinusOne = 3（4 字节长度前缀）
  out[a++]=0xe1;                  // numOfSPS = 1
  out[a++]=(sps.length>>8)&255; out[a++]=sps.length&255;
  out.set(sps,a); a+=sps.length;
  out[a++]=1;                     // numOfPPS = 1
  out[a++]=(pps.length>>8)&255; out[a++]=pps.length&255;
  out.set(pps,a);
  return out;
}

// ---------------------------------------------------------------- 解码器
// 只有一条路：WebCodecs。接口 push(key, au) / stop()。
// **所有异常都走 recover()**：关掉 → 重建 → 要一段缓存好的 GOP。
var cctx=null, cw=0, chh=0;

function startSink(){
  if(!vcfg || sink || sinkDead) return;
  // **有 WebCodecs 就用它**（只可能是 https —— Chromium 只在安全上下文里给
  // `VideoDecoder`）。手机把压缩帧原样转发、页面自己解，延迟最低，也不经过
  // WebRTC 的 ICE/DTLS 和抖动缓冲。
  if(window.VideoDecoder && window.EncodedVideoChunk && startWc()) return;
  // 明文页面（http）：没有 WebCodecs，先走 **WebRTC** ——
  // 手机那边把对端的 H.264 原样打成 RTP 发过来，不重编码，帧率就是源的帧率。
  if(startRtcSink()) return;
  // 最后兜底：**JPEG 图片**（手机解码 + 压图，任何浏览器都能显示）。
  // http 页面一定有这条路 —— 它不依赖 WebCodecs，也不依赖 WebRTC 的 UDP 通路，
  // 是设计上给「什么能力都没有的车机浏览器」准备的最后形态。
  // 所以图片额度用尽也要强制再开一轮：不能因为试过两次就判死、然后报一句
  // 误导人的「缺少 WebCodecs」。同一连接内 tick 的 10 秒无帧会判 sinkDead 兜住，
  // 新连接 onopen 会重置额度，不会无限重建。
  if(!window.VideoDecoder){
    if(imgTries>=2) imgTries=0;
    if(startImageSink()) return;
  }
  // 三条都不行：说清楚是哪一种不行（http 走到这里的概率极低）
  noCodec(window.VideoDecoder ? 'configure-failed' : 'no-webcodecs');
}

/**
 * 这个浏览器放不了：日志留原因，画面上说清楚怎么办。
 *
 * `sinkDead` 是必需的 —— `onFrame` 每来一帧都会调一次 `startSink()`，
 * 不挡住就是每秒几十次 `new VideoDecoder` 全部失败，把主线程拖住。
 * 参数集变化时 [stopSink] 会把它清掉再试一次。
 */
function noCodec(why){
  sinkDead=1;
  // **http 页面永远没有 WebCodecs**（Chromium 只在 https 安全上下文给 VideoDecoder），
  // http 下换什么浏览器都一样，不能提示「缺少 WebCodecs / 换浏览器」而掩盖真正原因
  // （服务端没把 JPEG 图片送过来）。日志锚点也分开，grep 时一眼看出是哪种页面。
  var plain=(location.protocol!=='https:');
  warn(plain ? 'no-path-http' : why);
  tipShow(plain
    ? '正在使用兼容图片模式，暂未收到画面。\n请确认手机上的浏览器模式仍在运行，然后刷新本页。'
    : '此浏览器无法播放画面（缺少 WebCodecs 视频解码）。\n'
      + '请使用较新版本的 Chrome / Edge / 车机自带浏览器打开本页。');
  cfgPaint();
}

// ---------------------------------------------------------------- WebRTC
// ---------------------------------------------------------------- 渲染方案
// 车机可能在行车时遮挡甚至暂停 `<video>` 标签（NIO 遮挡、理想 L6 暂停），
// WebRTC 的原生 video 显示就没画面了。服务端在 H3 握手后发 `RND <0|1|2>`，
// 页面按它选 WebRTC 的画面出口：
//   0 原生视频：video 直接显示（默认，帧率最好，现有行为）
//   1 兼容画布：video 移到屏幕外**继续解码**，每帧画到可见的 #rc 画布
//   2 直接画布：MediaStreamTrackProcessor 读 VideoFrame 画画布，不用 video 标签
// 另外两条链路（https 的 WebCodecs 画 #cv、JPEG 用 <img>）都不依赖 video 标签，
// 本来就不受遮挡影响，渲染方案对它们不起作用。
// 参考 WheelPlay（GPLv3）的 video-canvas / track-canvas 方案实现。
var renderMode=0;
var rtcRender=null;          // 当前渲染控制器，切走时 stop()
var rcUse2d=false;           // WebRTC 画布：WebGL 不行就退 2D
var rcW=0, rcH=0;
var rcGl=null, rcProg=null, rcTex=null, rcQuad=null, rc2d=null;

function rcHide(){
  if(rc) rc.style.display='none';
  if(rc2) rc2.style.display='none';
}
/** 当前 WebRTC 画布（WebGL 或 2D），二选一，绝不在一个 canvas 上混用两种 context。 */
function rcCanvas(){
  // 默认走稳的 2D；开了 画布 WebGL 渲染 才用 #rc 的 GL 上下文。
  return (!canvasWebgl || rcUse2d) ? rc2 : rc;
}

function rcGlInit(){
  if(rcGl) return true;
  var g=null;
  try{ g=rc.getContext('webgl',{alpha:false,antialias:false,depth:false,preserveDrawingBuffer:false}); }catch(e){}
  if(!g) return false;
  try{
    var vs='attribute vec2 p;varying vec2 uv;void main(){uv=vec2((p.x+1.0)*0.5,1.0-(p.y+1.0)*0.5);gl_Position=vec4(p,0.0,1.0);}';
    var fs='precision mediump float;varying vec2 uv;uniform sampler2D tex;void main(){gl_FragColor=texture2D(tex,uv);}';
    function sh(t,src){ var o=g.createShader(t); g.shaderSource(o,src); g.compileShader(o);
      if(!g.getShaderParameter(o,g.COMPILE_STATUS)) throw new Error('shader'); return o; }
    var prog=g.createProgram();
    g.attachShader(prog,sh(g.VERTEX_SHADER,vs));
    g.attachShader(prog,sh(g.FRAGMENT_SHADER,fs));
    g.linkProgram(prog);
    if(!g.getProgramParameter(prog,g.LINK_STATUS)) throw new Error('link');
    g.useProgram(prog);
    rcQuad=g.createBuffer();
    g.bindBuffer(g.ARRAY_BUFFER,rcQuad);
    g.bufferData(g.ARRAY_BUFFER,new Float32Array([-1,-1,1,-1,-1,1,1,1]),g.STATIC_DRAW);
    var loc=g.getAttribLocation(prog,'p');
    g.enableVertexAttribArray(loc);
    g.vertexAttribPointer(loc,2,g.FLOAT,false,0,0);
    rcTex=g.createTexture();
    g.bindTexture(g.TEXTURE_2D,rcTex);
    g.texParameteri(g.TEXTURE_2D,g.TEXTURE_MIN_FILTER,g.LINEAR);
    g.texParameteri(g.TEXTURE_2D,g.TEXTURE_MAG_FILTER,g.LINEAR);
    g.texParameteri(g.TEXTURE_2D,g.TEXTURE_WRAP_S,g.CLAMP_TO_EDGE);
    g.texParameteri(g.TEXTURE_2D,g.TEXTURE_WRAP_T,g.CLAMP_TO_EDGE);
    rcGl=g; rcProg=prog;
    return true;
  }catch(e){ rcGl=null; return false; }
}

/** 把一帧（video 元素或 VideoFrame）画到可见画布。返回有没有真的画上去。 */
function rcDraw(src,w,h){
  if(!src || !w || !h) return false;
  var target=rcCanvas();
  if(!target) return false;
  if(target.width!==w || target.height!==h){ target.width=w; target.height=h; rcW=w; rcH=h; }
  if(canvasWebgl && !rcUse2d && rcGlInit()){
    try{
      var g=rcGl;
      g.bindTexture(g.TEXTURE_2D,rcTex);
      g.texImage2D(g.TEXTURE_2D,0,g.RGBA,g.RGBA,g.UNSIGNED_BYTE,src);
      g.viewport(0,0,w,h);
      g.drawArrays(g.TRIANGLE_STRIP,0,4);
      rc2.style.display='none';     // 从 2D 切回 WebGL 时别让 #rc2 留在上面
      target.style.display='block';
      return true;
    }catch(e){
      // 这个 canvas 的 WebGL context 已经建了，不能再切 2D —— 换到 #rc2 上画
      rcUse2d=true;
      warn('rtc-gl-failed');
    }
  }
  if(!rc2d){ try{ rc2d=rc2.getContext('2d',{alpha:false}); }catch(e){ rc2d=null; } }
  if(!rc2d) return false;
  try{
    rc2d.drawImage(src,0,0,w,h);
    rc.style.display='none';      // 从 WebGL 退回 2D 时别让 #rc 留在上面挡着
    rc2.style.display='block';
    return true;
  }catch(e){ return false; }
}

/** 第一帧出来才算链路真的通了：车机靠 RTR 判断，早报会是黑屏。 */
function rtcFirstFrame(){
  if(!rtcReady){ rtcReady=1; send('RTR'); }
}

/**
 * 兼容画布：video 留在 DOM 里解码（移出视口），rVFC 每来一帧就画到画布。
 * rVFC 拿的是「实际显示的帧」，用它驱动既能去重又能拿到真实出画帧率。
 */
function startVideoCanvasRender(pc,stream){
  stopRtcRender();
  if(!vv){ rtcFail('no-video', true); return; }
  // 从「直接画布」退回时 video 还没接过流：这里补上，否则屏幕外那个 video 是空的
  if(stream && vv.srcObject!==stream){ vv.srcObject=stream; }
  vv.classList.add('offscreen');
  vv.style.display='block';     // 保留布局盒，display:none 会让嵌入式浏览器停掉帧回调
  var vp=vv.play();
  if(vp && vp.catch) vp.catch(function(){});
  rcHide();
  var callback=null, raf=null, last=0;
  var alive=function(){ return rtc===pc; };
  function draw(metadata){
    if(!alive() || vv.readyState<2 || !vv.videoWidth || !vv.videoHeight) return;
    if(rcDraw(vv,vv.videoWidth,vv.videoHeight)){
      rtcFr++;
      rtcFirstFrame();
      last=now();
    }
  }
  if(vv.requestVideoFrameCallback){
    var step=function(_,meta){ if(!alive()) return; draw(meta);
      if(alive()) callback=vv.requestVideoFrameCallback(step); };
    callback=vv.requestVideoFrameCallback(step);
  }
  // 兜底轮询：有些车机浏览器的 rVFC 不触发（画面被遮挡时），靠 rAF 补画
  var tickDraw=function(){
    if(!alive()) return;
    if(now()-last>=250) draw(null);
    raf=requestAnimationFrame(tickDraw);
  };
  raf=requestAnimationFrame(tickDraw);
  rtcRender={ stop:function(){
    if(callback!==null && vv.cancelVideoFrameCallback){ try{ vv.cancelVideoFrameCallback(callback); }catch(e){} }
    if(raf!==null){ try{ cancelAnimationFrame(raf); }catch(e){} }
    vv.classList.remove('offscreen');
    rcHide();
  } };
}

/**
 * 直接画布：完全不依赖 video 标签。MediaStreamTrackProcessor 读已解码帧画画布。
 * 车机若暂停 video 标签，这条路照样能出画。浏览器不支持处理器时退回兼容画布。
 */
function startTrackRender(pc,track,stream){
  if(!window.MediaStreamTrackProcessor || !window.ReadableStream){
    warn('no-track-processor');
    startVideoCanvasRender(pc,stream);   // 浏览器太老：退回兼容方案，别让画面黑着
    return;
  }
  stopRtcRender();
  rcHide();
  var reader=null, alive=function(){ return rtc===pc; };
  var processor=null;
  try{
    processor=new MediaStreamTrackProcessor({track:track,maxBufferSize:1});
    reader=processor.readable.getReader();
  }catch(e){
    startVideoCanvasRender(pc,stream);
    return;
  }
  var running=true;
  var pump=function(){
    if(!running || !alive()){ try{ reader.releaseLock(); }catch(e){} return; }
    reader.read().then(function(res){
      if(!running || !alive()){ try{ reader.releaseLock(); }catch(e){} return; }
      if(res.done){ rtcFail('track-ended', true); return; }
      var frame=res.value;
      try{
        if(frame && frame.displayWidth>0 && frame.displayHeight>0){
          if(rcDraw(frame,frame.displayWidth,frame.displayHeight)){
            rtcFr++;
            rtcFirstFrame();
          }
        }
      }finally{ try{ frame.close(); }catch(e){} }
      pump();
    }).catch(function(e){
      if(running && alive()) rtcFail('track-read', true);
    });
  };
  pump();
  rtcRender={ stop:function(){
    running=false;
    try{ reader.cancel(); }catch(e){}
    rcHide();
  } };
}

function stopRtcRender(){
  var r=rtcRender;
  rtcRender=null;
  if(r){ try{ r.stop(); }catch(e){} }
}

// 手机那边用 libdatachannel 把对端的 H.264 **原样**打成 RTP（不重编码），
// 浏览器这边只是收一条 recvonly 的轨 —— 解码、抖动缓冲、丢包重传全在浏览器里。
//
// 信令是**服务端发 offer、页面回 answer**：
//
//   页面 `RTS` → 服务端 `RTO <offer>` → 页面 `RTA <answer>` → 页面首帧后 `RTR`
//
// 服务端说这条路不通时发 `RTX`（它已经拆了轨道），页面收到就降级到图片/WebCodecs。
var rtc=null, rtcTries=0, rtcReady=0, rtcFr=0;
var rtcWatch=null;   // offer 后首帧看门狗的定时器句柄
var stunPort=0;      // 手机侧 STUN server 端口（H3 握手下发）；0=未配置

function rtcClose(){
  var pc=rtc;
  rtc=null; rtcReady=0; rtcFr=0;
  // 拆轨道时必须撤掉看门狗：否则它会在下一次连接里误把新的 rtc 判死。
  if(rtcWatch){ clearTimeout(rtcWatch); rtcWatch=null; }
  stopRtcRender();
  if(pc){
    try{ pc.ontrack=null; pc.onconnectionstatechange=null; pc.close(); }catch(e){}
  }
  if(vv){ try{ vv.srcObject=null; }catch(e){} vv.classList.remove('offscreen'); }
}

/**
 * 这一轮 WebRTC 起不来：告诉车机（让它拆轨道），然后降级。
 *
 * `notify` 为 false 表示**是车机先说的**（`RTX`）—— 那边已经拆了，不用再回话。
 */
function rtcFail(why, notify){
  warn(why);
  // **一次失败就到底**：每一轮 RTC 都是一整套 offer/answer/ICE，连着试两次
  // 只会把画面黑的时间拉长一倍。要重试就刷新页面。
  rtcTries=2;
  rtcClose();
  if(sink && sink.kind==='rtc'){
    sink=null;
  }
  if(notify) send('RTF');
  if(cv) cv.style.display='none'; if(cv2) cv2.style.display='none';
  if(vv) vv.style.display='none';
  cfgPaint();
  // 立刻换下一条路：https → WebCodecs，http → JPEG 图片。
  // **同步调用**而不是 setTimeout：这里已经不在 startSink 的调用栈里（要么来自
  // onText，要么来自定时器），同步换路对测试和真机都更可预测。
  if(!sink) startSink();
}

function startRtcSink(){
  if(rtc || rtcTries>=2) return false;
  if(!window.RTCPeerConnection) return false;
  rtcTries++;
  // 先问车机要一条：offer 由它那边生成（它才知道编码参数）
  send('RTS');
  sink={kind:'rtc', dec:null, fr:0, fed:0, err:0, needKey:0,
        push:function(){}, stop:function(){ rtcClose(); }, lastFed:0, lastOut:0};
  tipShow('等待画面…（WebRTC）');
  cfgPaint();
  // 车机没回 offer（参数集还没到、或者 native 起不来）：10 秒后降级
  later(function(){
    if(rtc===null && sink && sink.kind==='rtc') rtcFail('rtc-no-offer', true);
  },10000);
  return true;
}

/** 收到服务端的 offer：建 peer、回 answer。 */
function onRtcOffer(sdp){
  if(!sink || sink.kind!=='rtc') return;
  rtcClose();
  var pc;
  // STUN：Tesla 车机与手机跨网段，没有 srflx 候选 ICE 一定连不上。手机侧在
  // 6.6.6.6 上跑了 STUN（双方唯一可达的地址），用它拿到车机的 NAT 映射地址。
  // 同网段场景 host candidate 直连，STUN 多出的候选不会被选中，无副作用。
  var iceServers=[];
  if(stunPort>0){
    var h=location.hostname||'';
    if(h && h!=='localhost' && h!=='[::1]') iceServers.push({urls:'stun:'+h+':'+stunPort});
  }
  try{ pc=new RTCPeerConnection({iceServers:iceServers}); }catch(e){ rtcFail('rtc-create', true); return; }
  rtc=pc;
  // 首帧看门狗：native 的 ICE 失败要 15 秒才回调，用户看到的是「黑 15 秒才回 JPEG」。
  // 真车上 ICE 起不来时拖满 15 秒没有意义 —— 8 秒内一帧没画出来就主动降级。
  // rtcReady 在 rtcFirstFrame()（真画出第一帧）时置 1；成功则这条定时自然空转。
  if(rtcWatch){ clearTimeout(rtcWatch); rtcWatch=null; }
  rtcWatch=later(function(){
    rtcWatch=null;
    if(rtc===pc && !rtcReady) rtcFail('rtc-first-frame-timeout', true);
  },8000);
  pc.ontrack=function(ev){
    if(rtc!==pc) return;
    try{
      var st=(ev.streams && ev.streams[0]);
      var stream=st || new MediaStream([ev.track]);
      if(cv) cv.style.display='none'; if(cv2) cv2.style.display='none';
      for(var i=0;i<ivs.length;i++) if(ivs[i]) ivs[i].style.display='none';
      markShown();

      // ---- 直接画布：不用 video 标签，处理器读帧画 canvas ----
      if(renderMode===2){
        startTrackRender(pc,ev.track,stream);
        // 这条路的 RTR / 帧数都在 startTrackRender 里按「真画出一帧」计
        return;
      }

      // ---- 原生 video / 兼容画布：都要把流接到 video 上解码 ----
      vv.srcObject=stream;
      // 兼容画布方案：video 移到屏幕外继续解码，画面改由 #rc 画布显示
      if(renderMode===1){ rcHide(); }
      else{ rcHide(); vv.classList.remove('offscreen'); }
      vv.style.display='block';
      var p=vv.play();
      if(p && p.catch) p.catch(function(){});

      if(renderMode===1){
        // 兼容画布的 RTR / 帧数由 startVideoCanvasRender 负责
        startVideoCanvasRender(pc,stream);
        return;
      }

      // ---- 原生 video（默认）：rVFC 数帧，每「真的显示一帧」回调一次 ----
      if(vv.requestVideoFrameCallback){
        var step=function(){
          if(rtc!==pc) return;
          rtcFr++;
          rtcFirstFrame();
          if(vv) vv.requestVideoFrameCallback(step);
        };
        vv.requestVideoFrameCallback(step);
      }else{
        later(function(){ if(rtc===pc) rtcFirstFrame(); },400);
      }
    }catch(e){ rtcFail('rtc-attach', true); }
  };
  pc.onconnectionstatechange=function(){
    if(rtc!==pc) return;
    var st=pc.connectionState;
    if(st==='failed'){ rtcFail('rtc-failed', true); }
  };
  pc.setRemoteDescription({type:'offer', sdp:sdp})
    .then(function(){ return pc.createAnswer(); })
    .then(function(ans){
      // **DTLS 角色：让浏览器当 server**。
      // mbedTLS 3.6 拼不了新版 Chrome 那个**分片**的 ClientHello —— 角色定成
      // `active`（浏览器当 client）时握手会在几十毫秒内失败，日志里只有
      // 「track lost (failed)」。`passive` 是标准 answer 角色，两边都能接受。
      var fixed = String(ans.sdp).replace(/a=setup:active/g,'a=setup:passive');
      return pc.setLocalDescription({type:ans.type, sdp:fixed});
    })
    .then(function(){
      // **等候选收齐再回 answer**：车机那一侧不走 trickle，answer 里没有候选
      // 就等于「告诉它一个连不上的地址」，ICE 直接 failed。
      var sent=0;
      function reply(){
        if(sent || rtc!==pc) return;
        var sdp=sdpOf(pc.localDescription);
        // 候选还没收齐就别回：空候选 answer 会让 native 的 ICE 当场 failed。
        if(sdp.indexOf('a=candidate:')<0 && pc.iceGatheringState!=='complete'){
          return;
        }
        sent=1;
        pc.onicegatheringstatechange=null;
        send('RTA '+fixLocalSdp(sdp));
      }
      if(pc.iceGatheringState==='complete'){ reply(); return; }
      pc.onicegatheringstatechange=function(){
        if(pc.iceGatheringState==='complete') reply();
      };
      // 兜底：个别实现收不齐（比如只有 STUN 超时），3 秒后把手上的候选发出去
      later(reply,3000);
    })
    .catch(function(){ rtcFail('rtc-answer', true); });
}

function sdpOf(d){ return d && d.sdp ? d.sdp : ''; }

// 候选规范化：只处理 native 明确解析不了的 mDNS（<uuid>.local），其余一律保留原样。
//
// 曾经把所有 host 候选的地址都强制改成 location.hostname —— 这是错的，而且正是
// Tesla 真机上 WebRTC 15 秒 ICE 超时的根因：
//   Tesla 场景下浏览器在车机、native 在手机，两者通过热点同网段相连。浏览器 UDP
//   socket 实际绑在车机的真实网卡地址（如 192.168.5.x / 10.x），这才是 native 该连的
//   地址。而 location.hostname 是 6.6.6.6 —— 那是 VPN 让「手机本机」拥有的地址，
//   TCP 经它本地投递到 0.0.0.0:5678 没问题，但 UDP 发往 6.6.6.6:port 只会到手机自己，
//   永远到不了车机浏览器。把浏览器候选全改成它，等于把本来可达的地址全改坏。
// 所以：普通 host 候选（浏览器真实网卡地址）原样保留；只有 mDNS 无法被 native 解析，
// 才替换成 location.hostname（并追加一条，而不是丢弃原始 candidate）。
function fixLocalSdp(sdp){
  var host=location.hostname;
  if(!host || host==='localhost' || host==='[::1]') host='127.0.0.1';
  return String(sdp||'').split('\n').map(function(line){
    if(line.indexOf('a=candidate:')!==0) return line;
    var cr=line.charAt(line.length-1)==='\r';
    var body=cr?line.slice(0,-1):line;
    var p=body.split(/\s+/);
    // [a=candidate:foundation, component, transport, priority, address, port, typ, host, ...]
    // 只改 mDNS 地址：native(libjuice) 解析不了 .local，给它一个可解析的本机地址兜底。
    if(p.length>=8 && p[6]==='typ' && p[7]==='host' && /\.local$/i.test(p[4])){
      p[4]=host;
      body=p.join(' ');
    }
    return body+(cr?'\r':'');
  }).join('\n');
}

// ---------------------------------------------------------------- 图片模式（明文页面）
// 非安全上下文里没有 VideoDecoder，也不使用 MSE 与 WebRTC；
// 明文页面收的是一张张独立的 JPEG：手机解出来、压好，这里用浏览器自己的
// 图片解码器显示。没有帧间依赖，丢一张就是丢一张，任何车机浏览器都能跑。
//
// 流控靠 ACK：服务端最多两张没被确认的图在路上，我们每显示（或解码失败）一张
// 就回一条 `A <seq>`。这样车机慢的时候是「跳帧」，而不是「越看越晚」。
var imgFrames=0, imgSeq=0, imgTries=0, imgAt=0;

/** 两张 <img> 轮换：现在显示的 + 正在解码的。 */
var imgFront=-1;

function ackImage(seq){
  if(seq>0) send('A '+seq);
}

/**
 * 收到一张 JPEG：`[3][seq:4][w:2][h:2][jpeg…]`
 *
 * 解码交给 <img>：它内部使用浏览器自带的图片解码器，在旧车机上比
 * createImageBitmap 稳定。
 */
function onImage(b){
  if(b.length<10) return;
  var seq=((b[1]&255)<<24)|((b[2]&255)<<16)|((b[3]&255)<<8)|(b[4]&255);
  var w=((b[5]&255)<<8)|(b[6]&255);
  var h=((b[7]&255)<<8)|(b[8]&255);
  imgSeq=seq;
  // 收到即确认，不等解码：图片传输是停等协议，把解码时间算进往返会压低帧率；
  // 尽早确认能让服务端及时发出下一张。
  // 解码继续走下面的 onload/onerror——那里只负责显示，不再 ACK。
  ackImage(seq);
  imgFrames++;
  if(w>0 && h>0){ picW=w; picH=h; }
  // 选一层不是当前显示的那张。两张都在用时挑更旧的那层（它大概率已经解码完了）。
  var idx=(imgFront===0)?1:0;
  var el=ivs[idx];
  if(!el) return;
  var url;
  try{ url=URL.createObjectURL(new Blob([b.slice(9)],{type:'image/jpeg'})); }
  catch(e){ return; }
  var done=0;
  function finish(ok){
    if(done) return;
    done=1;
    // 确认已在收到图片时发出，这里只负责显示；若该层已被更新的一张接管，
    // 丢弃这次解码结果，避免画面倒退。
    if(seq!==imgSeq || !ok){ return; }
    var prev=imgFront;
    imgFront=idx;
    for(var i=0;i<ivs.length;i++){
      if(ivs[i]) ivs[i].style.display=(i===idx)?'block':'none';
    }
    if(prev>=0 && prev!==idx && ivs[prev]){
      try{ URL.revokeObjectURL(ivs[prev].src); }catch(e){}
    }
    if(cv) cv.style.display='none'; if(cv2) cv2.style.display='none';
    markShown();
  }
  el.onload=function(){ finish(true); };
  el.onerror=function(){ finish(false); };
  el.src=url;
}

function startImageSink(){
  if(sink || imgTries>=2) return false;
  if(location.protocol!=='http:') return false;   // https 上 WebCodecs 更好
  imgTries++;
  imgAt=now();
  // 告诉车机「我要图」：此后它不再给这一路发 H.264
  send('IMG');
  sink={kind:'img', dec:null, fr:0, fed:0, err:0, needKey:0,
        push:function(){}, stop:function(){ }, lastFed:0, lastOut:0};
  tipShow('等待画面…（图片模式）');
  cfgPaint();
  return true;
}

/** 图片模式下不做 delta 解码，收到 H.264 一律忽略（服务端本来也不会发）。 */
function stopSink(){
  var s=sink;
  sink=null;
  // 参数集变了 / 换连接时重新判定解码器状态
  sinkDead=0;
  if(s){ try{ s.stop(); }catch(e){} }
  rtcClose();
  if(cv) cv.style.display='none'; if(cv2) cv2.style.display='none';
  if(vv) vv.style.display='none';
  for(var i=0;i<ivs.length;i++){
    if(ivs[i]){
      ivs[i].style.display='none';
      try{ if(ivs[i].src){ URL.revokeObjectURL(ivs[i].src); ivs[i].src=''; } }catch(e){}
    }
  }
  imgFront=-1;
  cfgPaint();
}

function recover(reason){
  if(!vcfg) return;
  warn(reason);
  stopSink();
  restarts++;
  // 指数退避：真碰上一个解不了的浏览器，不应该每 180ms 就把硬件解码器砸一次
  var wait=Math.min(180*Math.pow(2,Math.min(restarts-1,4)),3000);
  if(restarts>=6){
    tipShow('画面解码失败，正在重试…\n若持续如此，请更换浏览器或重新打开本页');
  }else{
    tipShow('画面正在恢复…');
  }
  later(function(){
    if(!vcfg || sink) return;
    startSink();
    askKey(true);
  },wait);
}

function warn(why){
  // 页面控制台在现场看不到，原因必须回传到车机日志
  try{ console.log('video: '+why); }catch(e){}
  send('W '+String(why).replace(/\s+/g,'_').substring(0,70));
}

function markShown(){
  // **无条件收掉提示**。切分辨率/换参数集时会重建解码器并再显示一次「等待画面…」，
  // 而 `shown` 早就是 1 了，若先 return 会让提示一直不消失。
  if(tip.style.display!=='none') tip.style.display='none';
  if(shown) return;
  shown=1;
  later(checkAspect,300);
}

// ---- WebCodecs ----
function startWc(){
  // **首选 Annex-B 原样喂**。服务端现在给浏览器的字节和给本机解码器的**完全相同**
  // （每张 IDR 都自带 SPS/PPS）——本机解出来是干净的，那就先按同一个方式喂，中间
  // 不经过 toAvcc 这一步转换（少一道可能出错的手续）。
  // 不认 Annex-B 的实现再试 description + AVCC（173 章那条路）。
  var list=[
    {codec:vcfg.codec, avc:{format:'annexb'}, optimizeForLatency:true},
    {codec:vcfg.codec, description:vcfg.avcc, optimizeForLatency:true}
  ];
  for(var i=0;i<list.length;i++){
    var st=list[i], dec=null;
    var my={kind:'wc', fmt:st.description?'avcc':'annexb', dec:null,
            needKey:1, fed:0, fr:0, err:0, over:0, dead:0,
            firstFed:0, lastFed:0, lastOut:0, push:null, stop:null};
    try{
      dec=new VideoDecoder(wcCallbacks(my));
      my.dec=dec;
      my.push=function(key,au){ wcPush(my,key,au); };
      my.stop=function(){
        if(my.dec){ try{ my.dec.close(); }catch(e){} }
        my.dec=null;
      };
      // **先挂上再 configure**：configure 里如果同步触发 error 回调，recover() 需要
      // 看见一个真的 sink 才能把它关掉；否则会留下一个「已死但仍挂在全局」的解码器。
      sink=my;
      dec.configure(st);
      // 首帧到了再显示画布（paintFrame 按当前后端显示 cv 或 cv2）—— 提前显示会露黑。
      tipShow('等待画面…');
      cfgPaint();
      return true;
    }catch(e){
      if(sink===my) stopSink();
      if(dec){ try{ dec.close(); }catch(ig){} }
      if(i===list.length-1) warn('configure:'+(e&&e.message?e.message:'?'));
    }
  }
  return false;
}

// ---------------------------------------------------------------- 渲染
// **为什么用 WebGL 画，而不是 2D canvas**：`drawImage(VideoFrame)` 到 2D canvas
// 在 Android 的 Chromium 上要走一次 GPU 拷贝，硬件解码帧又是「私有格式」——
// 个别驱动上这次拷贝会失败或读到半张，表现出来的就是**花屏/绿块，而且解码器
// 一声不响**（err=0、帧数照涨）。WebGL 的 `texImage2D(..., VideoFrame)` 是各家
// 播放器实际在用的路径，拷贝时机由 GL 队列管，不会出现「画到一半被回收」。
// 2D canvas 只作为拿不到 WebGL 时的兜底。
var gl=null, glProg=null, glTex=null, glQuad=null, glMode='';
var canvasWebgl=false;        // 由 RND 第二参数下发，对齐 WheelPlay 的 canvasWebgl

/** 后端切换：清掉旧 painter / 尺寸缓存，下一帧按新后端重建。同一 canvas 不混两种 context。 */
function applyCanvasBackend(){
  glMode=''; gl=null; glProg=null; glTex=null; glQuad=null;
  cctx=null; cw=0; chh=0;
  cv.style.display='none'; cv2.style.display='none';
  rcHide();
}

function glInit(){
  if(glMode==='gl') return true;
  if(glMode==='2d') return false;
  var g=null;
  try{
    g=cv.getContext('webgl',{alpha:false,antialias:false,depth:false,
                             premultipliedAlpha:false,preserveDrawingBuffer:false})
      || cv.getContext('experimental-webgl');
  }catch(e){ g=null; }
  if(!g){ glMode='2d'; return false; }
  try{
    var vs='attribute vec2 p;varying vec2 uv;void main(){uv=vec2((p.x+1.0)*0.5,1.0-(p.y+1.0)*0.5);gl_Position=vec4(p,0.0,1.0);}';
    var fs='precision mediump float;varying vec2 uv;uniform sampler2D tex;void main(){gl_FragColor=texture2D(tex,uv);}';
    function sh(t,src){
      var o=g.createShader(t);
      g.shaderSource(o,src); g.compileShader(o);
      if(!g.getShaderParameter(o,g.COMPILE_STATUS)) throw new Error(g.getShaderInfoLog(o));
      return o;
    }
    var prog=g.createProgram();
    g.attachShader(prog,sh(g.VERTEX_SHADER,vs));
    g.attachShader(prog,sh(g.FRAGMENT_SHADER,fs));
    g.linkProgram(prog);
    if(!g.getProgramParameter(prog,g.LINK_STATUS)) throw new Error('link');
    g.useProgram(prog);
    glQuad=g.createBuffer();
    g.bindBuffer(g.ARRAY_BUFFER,glQuad);
    g.bufferData(g.ARRAY_BUFFER,new Float32Array([-1,-1,1,-1,-1,1,1,1]),g.STATIC_DRAW);
    var loc=g.getAttribLocation(prog,'p');
    g.enableVertexAttribArray(loc);
    g.vertexAttribPointer(loc,2,g.FLOAT,false,0,0);
    glTex=g.createTexture();
    g.bindTexture(g.TEXTURE_2D,glTex);
    g.texParameteri(g.TEXTURE_2D,g.TEXTURE_MIN_FILTER,g.LINEAR);
    g.texParameteri(g.TEXTURE_2D,g.TEXTURE_MAG_FILTER,g.LINEAR);
    g.texParameteri(g.TEXTURE_2D,g.TEXTURE_WRAP_S,g.CLAMP_TO_EDGE);
    g.texParameteri(g.TEXTURE_2D,g.TEXTURE_WRAP_T,g.CLAMP_TO_EDGE);
    gl=g; glProg=prog;
    glMode='gl';
    return true;
  }catch(e){
    gl=null; glProg=null; glMode='2d';
    return false;
  }
}

function paintFrame(frame){
  var w=frame.displayWidth||0, h=frame.displayHeight||0;
  if(w>0 && h>0 && (cw!==w || chh!==h)){
    cv.width=w; cv.height=h; cv2.width=w; cv2.height=h; cw=w; chh=h; cctx=null;
  }
  // 默认（含 WheelPlay 默认）走 2D；用户开了 画布 WebGL 渲染 才走 GL。
  // 这样在 https（WebCodecs）下切后端也能立刻看到变化 —— 不用重连。
  if(canvasWebgl && glInit()){
    try{
      gl.bindTexture(gl.TEXTURE_2D,glTex);
      gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,gl.RGBA,gl.UNSIGNED_BYTE,frame);
      gl.viewport(0,0,cv.width,cv.height);
      gl.drawArrays(gl.TRIANGLE_STRIP,0,4);
      cv2.style.display='none';
      cv.style.display='block';
      return true;
    }catch(e){
      warn('gl-failed:'+(e&&e.message?e.message:'?'));
      glMode='2d'; gl=null;
    }
  }
  // 2D 画在独立的 #cv2 —— 绝不碰建过 WebGL context 的 #cv（同 canvas 不能混 context）。
  if(!cctx){
    try{ cctx=cv2.getContext('2d',{alpha:false}); }catch(e){ cctx=null; }
  }
  if(!cctx) return false;
  try{
    cctx.drawImage(frame,0,0,w,h);
    cv.style.display='none'; cv2.style.display='block';
    return true;
  }catch(e){ return false; }
}

function wcCallbacks(my){
  return {
    output:function(frame){
      if(sink!==my){ try{ frame.close(); }catch(e){} return; }
      var okPaint=paintFrame(frame);
      try{ frame.close(); }catch(e){}
      if(!okPaint){
        // 画不上去就别装作画了：重建一次，并把原因带回去
        if(!my.dead){ my.dead=1; recover('paint-failed'); }
        return;
      }
      my.fr++;
      my.lastOut=now();
      markShown();
    },
    error:function(e){
      my.err++;
      // **报错就必须重建**：Chromium 的 VideoDecoder 进了 error 就是不可 decode 状态，
      // 之后每次 decode() 都抛。只置 needKey 会让它每个 IDR 失败一次，画面永久冻住。
      if(!my.dead){
        my.dead=1;
        recover('decoder:'+(e&&e.message?e.message:'?'));
      }
    }
  };
}

var tsUs=0;
function nextTs(){
  var t=Math.round(now()*1000);
  if(t<=tsUs) t=tsUs+1000;
  tsUs=t;
  return t;
}

function wcPush(my,key,au){
  var dec=my.dec;
  if(!dec) return;
  if(my.needKey){
    if(!key) return;          // 参考链没接上：P 图一律不喂
    my.needKey=0;
  }
  var data=au;
  if(my.fmt==='avcc'){
    data=toAvcc(au);
    if(!data){
      my.needKey=1;
      my.err++;
      askKey();
      return;
    }
  }
  // 解码器跟不上（排队超过 ~1.5 秒）时**只丢新帧并要一段 GOP**，不重建解码器。
  // 重建会把硬件实例砸掉、把正在解的那一串全作废，日志里那两次 `W stalled:`
  // 就是这么做出来的 —— 明明在解，却被自己重启，观众看到的就是画面一顿＋跳回旧帧。
  if((dec.decodeQueueSize||0)>90){
    my.needKey=1;
    askKey();
    return;
  }
  try{
    dec.decode(new EncodedVideoChunk({type:key?'key':'delta',timestamp:nextTs(),data:data}));
    my.fed++;
    my.lastFed=now();
    if(!my.firstFed) my.firstFed=my.lastFed;
  }catch(e){
    my.needKey=1;
    my.err++;
    if(++my.over>=3){
      my.over=0;
      if(!my.dead){ my.dead=1; recover('decode-threw:'+(e&&e.message?e.message:'?')); }
    }
  }
}

// ---------------------------------------------------------------- 参数集 / 帧
function sameBytes(a,b){
  if(!a || !b || a.length!==b.length) return false;
  for(var i=0;i<a.length;i++) if(a[i]!==b[i]) return false;
  return true;
}

function onConfig(b){
  if(b.length<9) return;
  var w=(b[1]<<8)|b[2], h=(b[3]<<8)|b[4];
  var sn=(b[5]<<8)|b[6];
  if(sn<=0 || 7+sn+2>b.length) return;
  var sps=b.subarray(7,7+sn);
  var at=7+sn;
  var pn=(b[at]<<8)|b[at+1];
  if(pn<=0 || at+2+pn>b.length) return;
  var pps=b.subarray(at+2,at+2+pn);
  picW=w; picH=h;
  var same=vcfg && vcfg.w===w && vcfg.h===h
      && sameBytes(vcfg.sps,sps) && sameBytes(vcfg.pps,pps);
  if(!same){
    vcfg={w:w,h:h,sps:sps,pps:pps,
          codec:'avc1.'+hex2(sps[1])+hex2(sps[2])+hex2(sps[3]),
          avcc:avcC(sps,pps)};
    // 参数集变了：旧解码器一律作废（尺寸/档次可能都变了）
    stopSink();
  }
  if(!sink) startSink();
  cfgPaint();
}

function onFrame(b){
  if(b.length<3) return;
  var key=(b[1]&1)===1;
  if(!vcfg) return;             // 参数集还没到，等它（服务端会补）
  if(!sink) startSink();
  if(!sink) return;
  sink.push(key,b.subarray(2));
}

// ---------------------------------------------------------------- 看门狗
var lastFpsFr=-1, fpsAt=0, fpsVal=0, lastStat=0;

function tick(){
  var t=now();
  // 哑连接自愈：WS 还开着，但超过阈值一条消息都没来（典型是锁屏进 Doze 把
  // App 收流线程冻住，TCP 没断所以 onclose 不来）。主动 close 触发重连。
  // 正常推流时每帧都是心跳，静态画面也不会连续 12 秒一条都没有。
  if(ws && ws.readyState===1 && lastMsgAt>0 && t-lastMsgAt>WS_SILENT_MS){
    warn('ws-silent:'+Math.round(t-lastMsgAt));
    try{ ws.close(); }catch(e){}
    return;
  }
  // 帧率
  if(sink && typeof sink.fr==='number'){
    if(lastFpsFr<0){ lastFpsFr=sink.fr; fpsAt=t; }
    else if(t-fpsAt>=1000){
      var delta=sink.fr-lastFpsFr;
      fpsVal = delta>0 ? Math.round(delta*1000/(t-fpsAt)) : 0;
      lastFpsFr=sink.fr;
      fpsAt=t;
      if(cfgFps) cfgFps.textContent=fpsVal>0?(fpsVal+' fps'):'—';
    }
  }else{ lastFpsFr=-1; }

  // 图片模式：10 秒一张图都没来 —— 说明服务端那条链路没起来，说清楚。
  // **不重建、不重连**：图片是一次性的，来了就是来了；重试只会让车机再压一遍。
  if(sink && sink.kind==='img' && !sinkDead && imgFrames===0 && imgAt && t-imgAt>10000){
    sinkDead=1;
    tipShow('已等待 10 秒仍未收到画面。\n请确认手机上的浏览器模式仍在运行，然后刷新本页。');
  }

  // WebRTC 的帧数由 rVFC 数出来：喂给 sink，下面那段帧率计算才看得见它
  if(sink && sink.kind==='rtc'){
    sink.fr=rtcFr;
  }

  if(sink){
    var d=sink;
    if(d.dec){
      if(d.fed>10 && d.fr===0 && d.firstFed && t-d.firstFed>2500){
        // 喂了十几帧一帧不吐：解码器没起来（参数集/格式不对）
        if(!d.dead){ d.dead=1; recover('no-output:'+d.fed); }
      }else if(d.fr>0 && d.lastOut && t-d.lastOut>3000 && d.lastFed && t-d.lastFed<1500){
        // 已经出过画、还在喂、却 1.8 秒没有新帧：解码器哑了
        if(!d.dead){ d.dead=1; recover('stalled:'+d.fr); }
      }else if(d.needKey && t-lastKeyAsk>2500){
        // 等关键帧不是故障（对端 IDR 可能十几秒一个），补一份请求就好
        askKey(true);
      }
    }
  }

  if(t-lastStat>2000){ lastStat=t; statLine(); }
}

function statLine(){
  var s=sink;
  var dec=s?s.kind:'none';
  var fr=(s && s.kind==='img') ? imgFrames : (s&&s.fr?s.fr:0);
  var fed=s&&s.fed?s.fed:0, err=s&&s.err?s.err:0;
  var q=0;
  if(s && s.dec && s.dec.decodeQueueSize!=null) q=s.dec.decodeQueueSize;
  var dlast=(s && s.lastOut) ? ((now()-s.lastOut)/1000).toFixed(1) : '-';
  var kf=(s && s.needKey) ? 1 : 0;
  var fmt=(s && s.fmt) ? s.fmt : '-';
  send('P dec='+dec+' fr='+fr+' fed='+fed+' err='+err+' rst='+restarts
      +' q='+q+' kf='+kf+' fmt='+fmt+' dlast='+dlast+' shown='+shown+' fps='+fpsVal);
}

// ---------------------------------------------------------------- 全屏
function fsElement(){
  return document.fullscreenElement || document.webkitFullscreenElement
      || document.webkitCurrentFullScreenElement || document.msFullscreenElement;
}
var fsUnsupported=0;
function fsRequest(el){
  var fn=el.requestFullscreen||el.webkitRequestFullscreen
      ||el.webkitRequestFullScreen||el.msRequestFullscreen;
  // Chromium 硬性规定：全屏必须由用户手势触发。因此这里只在 firstGesture（触摸/点击）
  // 里调用，绝不在页面加载时调 —— 无手势调用必抛 DOMException，控制台会记一条红字。
  // API 存在但被策略拒绝时静默吞掉，别误报「不支持」；只有 API 不存在才提示。
  if(fn){
    try{
      var pr=fn.call(el);
      if(pr && pr['catch']) pr['catch'](function(){});
      return;
    }catch(e){ return; }
  }
  if(!fsUnsupported){
    fsUnsupported=1;
    warn('no-fullscreen-api');
    tipShow('此浏览器不支持网页全屏\n请使用浏览器菜单中的「全屏」');
    later(function(){ if(shown) tip.style.display='none'; },3000);
  }
}
function fsExit(){
  var fn=document.exitFullscreen||document.webkitExitFullscreen
      || document.msExitFullscreen;
  if(fn){ try{ fn.call(document); }catch(e){} }
}
function fsToggle(e){
  if(e && e.preventDefault) e.preventDefault();
  if(e && e.stopPropagation) e.stopPropagation();
  if(fsElement()) fsExit(); else fsRequest(document.documentElement);
  fsWake();
}
function fsLabel(){
  fsBtn.textContent=fsElement()?'退出':'全屏';
}
function fsAuto(){
  if(!autoFs || fsElement()) return;
  fsRequest(document.documentElement);
}
function fsWake(){
  fsBtn.className='on';
  gear.className='on';
  if(fsIdle) clearTimeout(fsIdle);
  fsIdle=later(function(){
    fsBtn.className='';
    gear.className='';
  },3000);
}
function fsStop(e){ if(e && e.stopPropagation) e.stopPropagation(); fsWake(); }

// ---------------------------------------------------------------- 比例提示
var noAspectTip=0, aspViewKey='';
try{ if(localStorage.getItem('cmNoAspectTip')==='1') noAspectTip=1; }catch(e){}

// 全屏刚切换的那几秒，浏览器会自己顶一条提示（顶部或底部、画在页面之外）。
// 我们晚一步再显示，就自然错开了 —— 否则提示条要么被压住看不见，要么看着像重叠。
var ASP_DELAY=2600;
var aspTimer=0, aspTopPct=0, aspDrag=null;
try{
  var aspSaved=parseFloat(localStorage.getItem('cmAspTop'));
  if(aspSaved>2 && aspSaved<80) aspTopPct=aspSaved;
}catch(e){}

function aspPlace(){
  if(aspTopPct>0){
    aspEl.style.top=aspTopPct+'%';
    aspEl.style.bottom='auto';
  }
}

/**
 * 延后显示比例提醒。
 *
 * **为什么不是立刻弹**：全屏刚切换时，浏览器自己会在顶部（Chrome：「按 Esc 退出全屏」）
 * 或底部（部分车机 WebView、Windows 版）显示一条提示。那条提示在页面之外，z-index
 * 再高也盖不过它 —— 只能等它先消失。2.6 秒是实测各家提示的停留时长上限。
 *
 * 每次判定都重排计时器：切分辨率、转屏会连续触发，只留最后一次。
 */
function aspShowLater(){
  if(aspTimer){ clearTimeout(aspTimer); aspTimer=0; }
  aspTimer=later(function(){
    aspTimer=0;
    if(!shown || !fsElement()) return;
    aspPlace();
    aspEl.style.display='block';
  },ASP_DELAY);
}

// 拖动：整条都能拖，但按在按钮（.b）上不拖 —— 那几下是「缩放/屏幕/忽略/不再提醒」。
// 位置按**百分比**存，换窗口大小、换浏览器都还落在同一个相对位置。
function aspDown(e){
  if(!e || (e.button!==undefined && e.button!==0)) return;
  var t=e.target;
  if(t && t.className==='b') return;
  if(e.stopPropagation) e.stopPropagation();
  var r=aspEl.getBoundingClientRect();
  aspDrag={y:(e.clientY||0), top:r.top, h:r.height};
  if(e.pointerId!==undefined && aspEl.setPointerCapture){
    try{ aspEl.setPointerCapture(e.pointerId); }catch(err){}
  }
  aspEl.style.cursor='-webkit-grabbing';
  aspEl.style.cursor='grabbing';
}
function aspMove(e){
  if(!aspDrag) return;
  if(e.preventDefault) e.preventDefault();
  var H=window.innerHeight||1;
  var top=aspDrag.top+((e.clientY||0)-aspDrag.y);
  top=Math.max(2, Math.min(top, H-aspDrag.h-4));
  aspEl.style.top=top+'px';
  aspEl.style.bottom='auto';
}
function aspUp(){
  if(!aspDrag) return;
  aspDrag=null;
  aspEl.style.cursor='-webkit-grab';
  aspEl.style.cursor='grab';
  var H=window.innerHeight||1;
  aspTopPct=Math.round(aspEl.getBoundingClientRect().top*1000/H)/10;
  try{ localStorage.setItem('cmAspTop',String(aspTopPct)); }catch(e){}
  aspViewKey='';     // 位置变了，下一次判定要允许重新排（但不会重复弹，见 aspShowLater）
}
aspEl.addEventListener('pointerdown',aspDown,false);
aspEl.addEventListener('pointermove',aspMove,false);
aspEl.addEventListener('pointerup',aspUp,false);
aspEl.addEventListener('pointercancel',aspUp,false);

function sendViewport(){
  var dpr=window.devicePixelRatio||1;
  var w=Math.round((window.innerWidth||0)*dpr), h=Math.round((window.innerHeight||0)*dpr);
  if(w>0 && h>0) send('VW '+w+' '+h+' '+(fsElement()?1:0));
}
function hideAspect(){
  if(aspTimer){ clearTimeout(aspTimer); aspTimer=0; }
  if(aspEl) aspEl.style.display='none';
}
function checkAspect(){
  if(noAspectTip || !shown || !fsElement()){ hideAspect(); return; }
  var f=frameSize(), pw=f[0], ph=f[1];
  var dpr=window.devicePixelRatio||1;
  var bw=(window.innerWidth||0)*dpr, bh=(window.innerHeight||0)*dpr;
  if(!pw || !ph || !bw || !bh){ hideAspect(); return; }
  var pr=pw/ph, br=bw/bh;
  var diff=Math.abs(pr-br)/Math.max(pr,br);
  if(diff<0.05){ hideAspect(); return; }
  var key=Math.round(bw)+'x'+Math.round(bh)+'/'+pw+'x'+ph;
  if(key===aspViewKey){ return; }
  aspViewKey=key;
  aspText.innerHTML='<span style="opacity:.55">⋮⋮</span> 画面 '+pw+'×'+ph+'（'+pr.toFixed(2)+':1）与浏览器 '
      +Math.round(bw)+'×'+Math.round(bh)+'（'+br.toFixed(2)+':1）比例不同'
      +((pr>1)!==(br>1) ? '，方向也相反 —— 可以在车机「屏幕方向」里改' : '')
      +'。改分辨率要和车机重新握手，下一次连接生效。';
  aspShowLater();
}
function sendSizeMode(scaled){ send('SZ '+(scaled?'0':'1')); }
function aspPick(scaled){
  sendSizeMode(scaled);
  hideAspect();
  // 车机那边收到 SZ 会**直接补发 0x18007**（不重连），几秒内新尺寸的 SPS 就到了 ——
  // 所以这里说的是「正在切换」，不再提「要断开重连才生效」那套。
  tipShow('正在切到'+(scaled?'缩放分辨率':'屏幕分辨率')+'…');
  later(function(){ if(shown) tip.style.display='none'; },2500);
}
function aspIgnore(){ hideAspect(); }
function aspNever(){
  noAspectTip=1;
  try{ localStorage.setItem('cmNoAspectTip','1'); }catch(e){}
  hideAspect();
}
function onViewportChanged(){
  sendViewport();
  aspViewKey='';
  if(shown) later(checkAspect,200);
}

// ---------------------------------------------------------------- 齿轮
/**
 * 用户手势兜底：声音和媒体会话现在页面加载就自动起（见 boot），不再等点击。
 * 这里保留 unlockAudio/activateSilent，供自动播放被浏览器策略拦下时补一次；
 * 成功过的步骤内部是 no-op。pointerdown 和 click 都调，兼容只认一种手势的浏览器。
 */
function firstGesture(){
  // 点画面只关掉这一次，下次打开仍提醒；想永久关掉点气泡里的「不再提醒」。
  hideTap();
  unlockAudio();
  if(mediaSessionYielded) reclaimMediaSession(); else activateSilent();
  // 全屏只能在这里（真实用户手势里）请求：autoFs 开时点任意位置即进全屏。
  if(autoFs) fsAuto();
}

// 兜底：如果 pointerdown 那一下没能解锁（平板常见），click 还有一次机会
document.addEventListener('click',function(e){
  if(uiTarget(e.target)) return;
  firstGesture();
},false);

function cfgPaint(){
  if(cfgCodec){
    cfgCodec.textContent = !sink ? (sinkDead ? '这个浏览器不支持' : '等待参数集')
        : (sink.kind === 'img' ? 'JPEG · 图片模式'
           : (sink.kind === 'rtc' ? 'H.264 · WebRTC' : 'H.264 · WebCodecs'));
  }
  if(cfgFs) cfgFs.textContent=autoFs?'开':'关';
  if(cfgAsp) cfgAsp.textContent=noAspectTip?'关':'开';
  if(cfgTap) cfgTap.textContent=noSoundTip?'关':'开';
  tapLabel();
}

bindTouch();
fsBtn.addEventListener('click',fsToggle,false);
fsBtn.addEventListener('pointerdown',fsStop,false);
fsBtn.addEventListener('mousemove',fsWake,false);

gear.addEventListener('click',function(e){
  if(e && e.preventDefault) e.preventDefault();
  if(e && e.stopPropagation) e.stopPropagation();
  cfgBox.style.display = (cfgBox.style.display==='block') ? 'none' : 'block';
  cfgPaint();
  fsWake();
},false);
cfgBox.addEventListener('click',function(e){ if(e && e.stopPropagation) e.stopPropagation(); },false);
cfgFs.addEventListener('click',function(e){
  if(e && e.preventDefault) e.preventDefault();
  autoFs = autoFs?0:1;
  try{ localStorage.setItem('cmAutoFs', autoFs?'1':'0'); }catch(ig){}
  cfgPaint();
},false);
// 「不再提醒」是一次性的决定，但用户可能反悔：齿轮里可以随时再打开
cfgAsp.addEventListener('click',function(e){
  if(e && e.preventDefault) e.preventDefault();
  noAspectTip = noAspectTip ? 0 : 1;
  try{
    if(noAspectTip) localStorage.setItem('cmNoAspectTip','1');
    else localStorage.removeItem('cmNoAspectTip');
  }catch(ig){}
  cfgPaint();
  if(!noAspectTip){
    aspViewKey='';
    if(shown) later(checkAspect,200);
  }
},false);
// 点击提醒：关掉就不再弹；再打开时立刻按当前自动全屏状态弹出来
cfgTap.addEventListener('click',function(e){
  if(e && e.preventDefault) e.preventDefault();
  setNoSoundTip(!noSoundTip);
},false);
// 气泡里的「不再提醒」：永久关闭；齿轮里可以再打开
tapNo.addEventListener('click',function(e){
  if(e && e.preventDefault) e.preventDefault();
  if(e && e.stopPropagation) e.stopPropagation();
  setNoSoundTip(1);
},false);

aspScale.addEventListener('click',function(e){ if(e&&e.preventDefault)e.preventDefault(); aspPick(1); },false);
aspScreen.addEventListener('click',function(e){ if(e&&e.preventDefault)e.preventDefault(); aspPick(0); },false);
aspIg.addEventListener('click',function(e){ if(e&&e.preventDefault)e.preventDefault(); aspIgnore(); },false);
aspNo.addEventListener('click',function(e){ if(e&&e.preventDefault)e.preventDefault(); aspNever(); },false);
aspEl.addEventListener('click',function(e){ if(e && e.stopPropagation) e.stopPropagation(); },false);


document.addEventListener('fullscreenchange',function(){
  fsLabel(); sendViewport(); if(shown) later(checkAspect,300);
},false);
document.addEventListener('webkitfullscreenchange',function(){
  fsLabel(); sendViewport(); if(shown) later(checkAspect,300);
},false);
window.addEventListener('resize',onViewportChanged,false);
window.addEventListener('orientationchange',onViewportChanged,false);
window.addEventListener('pagehide',function(){
  wheelEnd();
  if(down){ sendT(1,lx,ly); down=false; }
  stopSink();
  if(anode){ try{ anode.port.postMessage({reset:true}); }catch(e){} }
},false);

cfgPaint();
fsLabel();
showTap();   // 默认提醒点一下；只有关掉提醒后不再出现（点画面只关本次）
  // 页面一加载就把媒体会话和声音起好，不再等「点一下」：
  //   媒体会话：占位 metadata + action handlers，真实信息随后由 MI/MP/MS 命令更新。
  //   声音：新版本接入媒体控制后浏览器已允许自动出声，直接 unlockAudio + 解除静音锚点；
  //         首次手势里仍会补一次，兼容个别仍拦截自动播放的浏览器。
  //   全屏：浏览器规定必须由用户手势触发，加载时不能调 requestFullscreen（会抛
  //         DOMException 红字）。autoFs 开时由首次触摸/点击的 firstGesture 请求。
setupMediaSession();
unlockAudio();
activateSilent();
connect();
setInterval(tick,500);
})();
</script>
</body></html>
""".trimIndent()
}
