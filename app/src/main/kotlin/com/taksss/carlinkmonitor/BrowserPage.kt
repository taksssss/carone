package com.taksss.carlinkmonitor

/**
 * 浏览器页：一张自包含的 HTML（CSS/JS 全内联，无任何外部依赖）。
 *
 * ## 为什么单独一个文件
 *
 * 以前它和 `WebBridge`（监听、握手、队列、音频 tap）挤在同一个类里，页面脚本长到
 * 一千四百多行，改一处要在两千多行里翻。174 章之后决定按「服务端」和「页面」
 * 彻底分开重写：这个文件只负责**一个页面该做的事**，服务端只负责搬运字节。
 *
 * ## 一条链路，两条解码路径
 *
 * WebSocket（TLS 8099）同时承载四样东西：视频、音频、触摸、遥控指令。
 *
 * ```
 *   视频  压缩帧直传（Annex-B），页面自己解
 *   音频  PCM S16LE，页面用 AudioWorklet 放
 *   触摸  T <action> <x> <y>，归一化坐标
 *   遥控  CFG / VRESET / ARESET / BYE / GO / BUSY
 * ```
 *
 * 视频解码有两条路，**由浏览器能力决定，而不是由地址决定**：
 *
 * - 有 `VideoDecoder` → WebCodecs。低延迟，坏数据会明确报错（见下）。
 * - 没有 → 缓冲播放（MediaSource + 自封装的 fMP4）。延迟略高，但没有 WebCodecs
 *   的浏览器也得能看。
 *
 * ## 唯一的恢复路径
 *
 * 前几轮的病灶是「遇到问题就地打补丁」：有的地方置 `needKey`、有的地方重建、
 * 有的地方退到另一条路，结果谁也没真正恢复，现场表现是画面永久冻在最后一帧。
 * 现在所有异常只有一个出口 [recover]：关掉解码器 → 重建 → 向服务端要一段
 * **缓存好的完整 GOP**（`RQ`）。服务端本来就有这段缓存，所以恢复是即时的，
 * 不用等对端下一个 IDR（1~4 秒）。
 *
 * 判据也都收在一处（每 500ms 一次）：
 *
 * - 喂进去 10 帧以上、一帧没吐、且已经喂了 2.5 秒 → 解码器没起来。
 * - 已经出过画，但在**仍在喂帧**的情况下 1.8 秒没有新画面 → 解码器哑了。
 * - 等关键帧超过 2.5 秒 → 不是故障，只是补一份 `RQ`（对端 IDR 间隔可以是十几秒）。
 */
object BrowserPage {

    val PAGE: String = """
<!DOCTYPE html>
<html><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no">
<title>车联小屏</title>
<style>
  html,body{margin:0;padding:0;height:100%;background:#000;overflow:hidden}
  #wrap{position:absolute;left:0;top:0;width:100%;height:100%;
        touch-action:none;-ms-touch-action:none;-webkit-user-select:none;user-select:none}
  #vv,#cv{position:absolute;left:0;top:0;width:100%;height:100%;object-fit:contain;
          background:#000;display:none;-webkit-user-drag:none}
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
  /* pointer-events:none —— 这层只是提示，不该拦点击。以前它盖在最上面，
     第一次点击被它吃掉（页面自己把遮罩收起来，但按钮那一下没了），
     PC 上表现就是「比例条/设置/全屏都要点两次」。 */
  #tap{position:absolute;left:0;top:0;width:100%;height:100%;z-index:20;pointer-events:none;
       background:rgba(0,0,0,.22);display:flex;align-items:flex-end;justify-content:center;
       padding-bottom:16%;box-sizing:border-box;
       -webkit-user-select:none;user-select:none;cursor:pointer}
  #tap div{color:#fff;font:15px/1.7 sans-serif;text-align:center;
           background:rgba(0,0,0,.62);padding:10px 18px;border-radius:22px}
  #tap em{display:block;margin-top:4px;color:#bbb;font-size:12px;font-style:normal}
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
  #cfg .v.tap{cursor:pointer;color:#8cc4ff}
</style></head>
<body>
<div id="wrap">
  <video id="vv" playsinline webkit-playsinline muted autoplay></video>
  <canvas id="cv"></canvas>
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
  </div>
  <div id="tap"><div>点一下开启声音和全屏<em>画面会照常播放，声音要一次点击才能放</em></div></div>
</div>
<script>
(function(){
'use strict';

var wrap=document.getElementById('wrap'),
    vv=document.getElementById('vv'),
    cv=document.getElementById('cv'),
    tip=document.getElementById('tip'),
    fsBtn=document.getElementById('fs'),
    gear=document.getElementById('gear'),
    cfgBox=document.getElementById('cfg'),
    cfgFs=document.getElementById('cfgFs'),
    cfgCodec=document.getElementById('cfgCodec'),
    cfgFps=document.getElementById('cfgFps'),
    cfgAsp=document.getElementById('cfgAsp'),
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
var sink=null;                // 当前解码器（kind = 'wc' | 'mse'）
var restarts=0;               // 重建次数（自检用）
var shown=0;                  // 画面出过没有（比例提示、遮罩都看它）
var lastKeyAsk=0;             // RQ 节流
var autoFs=1, fsIdle=0;
// **自动全屏是用户的选择，存在浏览器本地**：以前它只活在内存里，刷新一次就回到「开」——
// 用户明明关掉了，下次打开页面又被全屏，看着像个不生效的开关。
// （比例提醒那两处早就存了：cmNoAspectTip / cmAspTop。）
try{ if(localStorage.getItem('cmAutoFs')==='0') autoFs=0; }catch(e){}

function tipShow(t){
  if(!t){ tip.style.display='none'; return; }
  tip.textContent=t;
  tip.style.display='block';
}

// ---------------------------------------------------------------- 连接
var ws=null, wsTries=0;

function wsUrl(){
  // 现在是单一 TLS 监听（8099），所以正常情况下是 wss。
  // 留 http 分支只是为了让「以后想开一条明文兼容通道」不用改页面。
  return (location.protocol==='http:' ? 'ws://' : 'wss://') + location.host + '/ws';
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
    tipShow('这个浏览器没有 WebSocket，用不了。');
    return;
  }
  var s=null;
  try{ s=new WebSocket(wsUrl()); }catch(e){ s=null; }
  if(!s){
    tipShow('连不上车机，正在重试…');
    later(connect,800);
    return;
  }
  ws=s;
  s.binaryType='arraybuffer';
  s.onopen=function(){
    wsTries=0;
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
    rtcStop();
    stopSink();
    shown=0;
    var wait=Math.min(500+wsTries*400,3000);
    wsTries++;
    tipShow(wsTries>3 ? '连接中断，正在重连…\n（一直不行就重新打开这个页面）' : '正在重连…');
    later(connect,wait);
  };
  s.onerror=function(){};
}

function onMessage(d){
  if(typeof d==='string'){ onText(d); return; }
  var b;
  try{ b=new Uint8Array(d); }catch(e){ return; }
  if(b.length<1) return;
  if(b[0]===0){ onPcm(d,b); return; }
  if(b[0]===1){ onConfig(b); return; }
  if(b[0]===2){ onFrame(b); return; }
}

function onText(s){
  if(s==='GO'){ try{ location.reload(); }catch(e){} return; }
  if(s==='BYE'){ stopSink(); shown=0; send('IDLE'); tipShow('车机已断开投屏'); return; }
  if(s==='QUIT'){ stopSink(); send('IDLE'); return; }
  if(s==='BUSY'){ tipShow('已经有一个页面在放画面了\n请关掉其它标签页再试'); return; }
  if(s==='ARESET'){ dropAudio(); return; }
  if(has(s,'ANS ')){
    if(rtc){
      try{
        rtc.setRemoteDescription({type:'answer', sdp:s.substring(4)})
           .catch(function(e){ warn('rtc-answer'); rtcStop(); startMse(); });
      }catch(e){ warn('rtc-answer'); rtcStop(); startMse(); }
    }
    return;
  }
  if(has(s,'ERR ')){
    // 车机那边说 WebRTC 起不来（没有工厂/ICE 不通）：别干等，直接退缓冲播放
    warn('rtc-err');
    rtcStop();
    if(sink && sink.kind==='rtc') sink=null;
    startMse();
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
  if(sink && sink.kind==='wc' && cv.width) return [cv.width, cv.height];
  if(vv.videoWidth) return [vv.videoWidth, vv.videoHeight];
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
    if(t.id==='fs'||t.id==='gear'||t.id==='cfg'||t.id==='asp') return true;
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
var actx=null, anode=null, legacy=0, asr=0;
var chunk=null, clen=0, nextAt=0, phase=0, step=0, prev=0, havePrev=false;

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
    actx.onstatechange=function(){ if(actx.state==='running') askSound(); };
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
        anode.connect(actx.destination);
        askSound();
      }catch(e){ anode=null; legacyStart(); }
    },function(){
      try{ URL.revokeObjectURL(url); }catch(e){}
      legacyStart();
    });
  }catch(e){ legacyStart(); }
}

function askSound(){
  // **只在 AudioContext 真的在跑的时候才要声音**：自动播放策略下，用户第一次点击
  // 之前它是 suspended，这时让服务端开音频只会把 PCM 灌进一个不出声的环形缓冲，
  // 攒满 1.5 秒再被丢掉 —— 用户听到的是「点开之后先静一下」。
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
// 交给解码器；把解出来的帧画到 canvas（或交给 <video> 缓冲播放）。
var hex2=function(n){ n=n&255; return (n<16?'0':'')+n.toString(16); };

// Annex-B → AVCC（4 字节长度前缀）。混进一个没改写长度的 NAL，整个样本就废了，
// 解码器不报错、只是不出画 —— 所以这函数有独立的字节测试（.tmp/mse_test.js）。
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

var ascii=function(t){ var o=new Uint8Array(t.length); for(var i=0;i<t.length;i++)o[i]=t.charCodeAt(i); return o; };
function concat(parts){
  var n=0,i,o,at=0;
  for(i=0;i<parts.length;i++)n+=parts[i].length;
  o=new Uint8Array(n);
  for(i=0;i<parts.length;i++){ o.set(parts[i],at); at+=parts[i].length; }
  return o;
}
function uint(bytes,value){
  var o=new Uint8Array(bytes);
  for(var i=bytes-1;i>=0;i--){ o[i]=value%256; value=Math.floor(value/256); }
  return o;
}
var u8=function(v){return uint(1,v);}, u16=function(v){return uint(2,v);},
    u24=function(v){return uint(3,v);}, u32=function(v){return uint(4,v);},
    u64=function(v){return uint(8,v);}, zero=function(n){return new Uint8Array(n);};
function box(type){
  var parts=[],i;
  for(i=1;i<arguments.length;i++)parts.push(arguments[i]);
  var body=concat(parts);
  return concat([u32(body.length+8),ascii(type),body]);
}
function fullBox(type,version,flags){
  var parts=[u8(version),u24(flags)],i;
  for(i=3;i<arguments.length;i++)parts.push(arguments[i]);
  return box.apply(null,[type].concat(parts));
}
function initSegment(cfg){
  var matrix=[0x10000,0,0,0,0x10000,0,0,0,0x40000000], m=[],i;
  for(i=0;i<matrix.length;i++)m.push(u32(matrix[i]));
  var entry=box('avc1',zero(6),u16(1),zero(16),u16(cfg.w),u16(cfg.h),
    u32(0x480000),u32(0x480000),u32(0),u16(1),zero(32),u16(0x18),u16(0xffff),
    box('avcC',cfg.avcc));
  var stbl=box('stbl',fullBox('stsd',0,0,u32(1),entry),
    fullBox('stts',0,0,u32(0)),fullBox('stsc',0,0,u32(0)),
    fullBox('stsz',0,0,u32(0),u32(0)),fullBox('stco',0,0,u32(0)));
  var minf=box('minf',fullBox('vmhd',0,1,zero(8)),
    box('dinf',fullBox('dref',0,0,u32(1),fullBox('url ',0,1))),stbl);
  var mdia=box('mdia',
    fullBox('mdhd',0,0,u32(0),u32(0),u32(90000),u32(0),u16(0x55c4),u16(0)),
    fullBox('hdlr',0,0,u32(0),ascii('vide'),zero(12),ascii('VideoHandler'),u8(0)),minf);
  var trak=box('trak',
    fullBox('tkhd',0,3,u32(0),u32(0),u32(1),u32(0),u32(0),zero(8),
      u16(0),u16(0),u16(0),u16(0),m[0],m[1],m[2],m[3],m[4],m[5],m[6],m[7],m[8],
      u32(cfg.w*65536),u32(cfg.h*65536)),mdia);
  var moov=box('moov',
    fullBox('mvhd',0,0,u32(0),u32(0),u32(1000),u32(0),u32(0x10000),u16(0x100),zero(10),
      m[0],m[1],m[2],m[3],m[4],m[5],m[6],m[7],m[8],zero(24),u32(2)),
    trak,box('mvex',fullBox('trex',0,0,u32(1),u32(1),u32(0),u32(0),u32(0))));
  return concat([box('ftyp',ascii('isom'),u32(0x200),ascii('isom'),ascii('iso6'),ascii('mp41')),moov]);
}
function mediaSegment(seq,data,key,dts,dur){
  function moof(off){
    return box('moof',fullBox('mfhd',0,0,u32(seq)),
      box('traf',fullBox('tfhd',0,0x020000,u32(1)),
        fullBox('tfdt',1,0,u64(dts)),
        fullBox('trun',0,0x000701,u32(1),u32(off),u32(dur),u32(data.length),
          u32(key?0x02000000:0x01010000))));
  }
  return concat([moof(moof(0).length+8),box('mdat',data)]);
}
function frameDurationMs(t,last){
  if(!last) return 33;
  var d=t-last;
  if(!(d>0)) return 5;
  if(d<5) return 5;
  if(d>100) return 100;
  return d;
}

// ---------------------------------------------------------------- 解码器
// 两条路共用同一套接口：push(key, au) / stop()。
// **所有异常都走 recover()**：关掉 → 重建 → 要一段缓存好的 GOP。
var cctx=null, cw=0, chh=0, vvKeyOk=0;

function startSink(){
  if(!vcfg || sink) return;
  // 明文页面（8088）：浏览器不给 WebCodecs，先试 **WebRTC** —— 它的解码与抖动
  // 缓冲全在浏览器自己的媒体管线里，不经过我们手写的 fMP4，也就不会花屏。
  if(!window.VideoDecoder && startRtcSink()) return;
  if(window.VideoDecoder && window.EncodedVideoChunk && vcfg.avcc && startWc()) return;
  startMse();
}

// ---------------------------------------------------------------- WebRTC（明文页面）
// 为什么明文要它：非安全上下文里没有 VideoDecoder，只剩 MediaSource 那条路 ——
// 那条要我们自己对 fMP4、时间轴、关键帧负责，任何一个字节不对就是花屏。
// WebRTC 把「拆包 → 抖动缓冲 → 解码 → 上屏」整段交给浏览器，手机这边负责编码。
var rtc=null, rtcTries=0;

function rtcStop(){
  if(!rtc) return;
  try{ rtc.close(); }catch(e){}
  rtc=null;
  try{ vv.srcObject=null; }catch(e){}
}

function startRtcSink(){
  if(rtc || rtcTries>=2) return false;
  if(location.protocol!=='http:') return false;         // https 上走 WebCodecs，比它更好
  if(!window.RTCPeerConnection || !window.Promise) return false;
  rtcTries++;
  var pc=null;
  try{ pc=new RTCPeerConnection({iceServers:[]}); }catch(e){ return false; }
  rtc=pc;
  try{ pc.addTransceiver('video',{direction:'recvonly'}); }catch(e){}
  pc.ontrack=function(ev){
    if(rtc!==pc) return;
    try{
      var st=(ev.streams && ev.streams[0]);
      if(st && vv.srcObject!==st) vv.srcObject=st;
      vv.style.display='block'; cv.style.display='none';
      vv.play().catch(function(){});
    }catch(e){}
    markShown();
  };
  pc.oniceconnectionstatechange=function(){
    if(rtc!==pc) return;
    var st=pc.iceConnectionState;
    if(st==='failed'||st==='disconnected'||st==='closed'){
      warn('rtc-'+st);
      rtcStop();
      if(sink && sink.kind==='rtc'){ sink=null; }
      startMse();               // 退回缓冲播放，至少还有画面
    }
  };
  pc.createOffer().then(function(off){ return pc.setLocalDescription(off); })
    .then(function(){
      // 局域网候选几十毫秒就齐；等 800ms 兜底，避免某些实现一直不触发 null 候选
      return new Promise(function(res){
        var done=0;
        function fin(){ if(!done){ done=1; res(); } }
        pc.onicecandidate=function(e){ if(!e.candidate) fin(); };
        setTimeout(fin,800);
      });
    })
    .then(function(){
      var sdp=pc.localDescription && pc.localDescription.sdp;
      if(sdp) send('RTC '+sdp);
    })
    .catch(function(e){
      warn('rtc-offer');
      rtcStop();
      startMse();
    });
  sink={kind:'rtc', dec:null, fr:0, fed:0, err:0, needKey:0,
        push:function(){}, stop:function(){ rtcStop(); }, lastFed:0, lastOut:0};
  tipShow('等待画面…（WebRTC）');
  cfgPaint();
  return true;
}

function stopSink(){
  var s=sink;
  sink=null;
  if(s){ try{ s.stop(); }catch(e){} }
  if(cv) cv.style.display='none';
  if(vv) vv.style.display='none';
  vvKeyOk=0;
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
    tipShow('画面解不开，正在重试…\n如果一直这样，请换个浏览器或重新打开本页');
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
  // 而 `shown` 早就是 1 了 —— 以前这里 `if(shown) return`，于是提示再也不消失
  // （用户看到的是「明明已经连上了，还一直提示连接中」）。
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
      cv.style.display='block';
      vv.style.display='none';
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
var cctx=null, cw=0, chh=0;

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
    cv.width=w; cv.height=h; cw=w; chh=h; cctx=null;
  }
  if(glInit()){
    try{
      gl.bindTexture(gl.TEXTURE_2D,glTex);
      gl.texImage2D(gl.TEXTURE_2D,0,gl.RGBA,gl.RGBA,gl.UNSIGNED_BYTE,frame);
      gl.viewport(0,0,cv.width,cv.height);
      gl.drawArrays(gl.TRIANGLE_STRIP,0,4);
      return true;
    }catch(e){
      // 这个驱动连 texImage2D(VideoFrame) 都不认：退到 2D，并且只报一次
      warn('gl-failed:'+(e&&e.message?e.message:'?'));
      glMode='2d';
      gl=null;
    }
  }
  if(!cctx){
    try{ cctx=cv.getContext('2d',{alpha:false}); }catch(e){ cctx=null; }
  }
  if(!cctx) return false;
  try{ cctx.drawImage(frame,0,0); return true; }catch(e){ return false; }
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

// ---- 缓冲播放（没有 WebCodecs 时的退路）----
function startMse(){
  var MS=window.ManagedMediaSource||window.MediaSource;
  if(!MS){
    tipShow('这个浏览器放不了画面（没有 Media Source）。\n请用 Chromium 内核的浏览器。');
    return;
  }
  var mime='video/mp4; codecs="'+vcfg.codec+'"', ok=false;
  try{ ok=MS.isTypeSupported(mime); }catch(e){ ok=false; }
  if(!ok){
    tipShow('这个浏览器解不了 '+vcfg.codec+'（'+vcfg.w+'×'+vcfg.h+'）。\n请换 Chromium 内核的浏览器。');
    return;
  }
  var src;
  try{ src=new MS(); }catch(e){ return; }
  var my={kind:'mse', src:src, buffer:null, blob:null, ready:false, initing:false,
          busy:false, seq:0, dts:0, fdur:0, t0:0, lastAt:0, queue:[],
          fed:0, fr:0, err:0, lastOut:0, lastFed:0, ct:0, dead:0, push:null, stop:null};
  my.push=function(key,au){ msePush(my,key,au); };
  my.stop=function(){
    try{ if(src.readyState==='open') src.endOfStream(); }catch(e){}
    try{ vv.pause(); }catch(e){}
    try{ vv.removeAttribute('src'); vv.load(); }catch(e){}
    if(my.blob){ try{ URL.revokeObjectURL(my.blob); }catch(e){} my.blob=null; }
    my.buffer=null;
    my.ready=false;
    my.queue=[]; 
  };
  src.addEventListener('sourceopen',function(){
    if(sink!==my) return;
    var buf=null;
    try{ buf=src.addSourceBuffer(mime); }catch(e){}
    if(!buf){ recover('mse:buffers'); return; }
    my.buffer=buf;
    buf.mode='segments';
    try{ src.duration=Infinity; }catch(e){}
    buf.addEventListener('updateend',function(){ onAppend(my); },false);
    buf.addEventListener('error',function(){
      if(sink===my){ my.err++; recover('mse:buffer'); }
    },false);
    try{ buf.appendBuffer(initSegment(vcfg)); }
    catch(e){ recover('mse:init'); return; }
    // **init 的 updateend 之后才算 ready**：appendBuffer 在 updating 期间再调会抛
    // InvalidStateError，而这里接不住就变成 recover 死循环。
    my.initing=true;
    vvKeyOk=0;
  },false);
  src.addEventListener('error',function(){
    if(sink===my){ my.err++; recover('mse:source'); }
  },false);
  try{
    my.blob=URL.createObjectURL(src);
    vv.src=my.blob;
    vv.style.display='block';
    cv.style.display='none';
    try{ vv.play(); }catch(e){}
    sink=my;
    tipShow('等待画面…');
    cfgPaint();
  }catch(e){ recover('mse:start'); }
}

function msePush(my,key,au){
  if(!my.ready){ return; }
  if(!vvKeyOk && !key) return;
  if(key) vvKeyOk=1;
  var avcc=toAvcc(au);
  if(!avcc) return;
  var dur=mseDuration(my);
  var frag=mediaSegment(++my.seq,avcc,key,my.dts,dur*90);
  my.dts+=dur*90;
  // 落后实时太多就对齐过去（只往前，保证单调递增）
  var abs=(now()-my.t0)*90;
  if(abs-my.dts>450000) my.dts=abs;
  my.queue.push(frag);
  my.fed++;
  my.lastFed=now();
  if(my.queue.length>90){
    // 攒太多（三秒以上）说明送进来远快于播出去：整段丢掉，从下一个关键帧重来
    my.queue=[];
    vvKeyOk=0;
    recover('mse:backlog');
    return;
  }
  drainMse(my);
}

function mseDuration(my){
  if(!my.t0) my.t0=now();
  var raw=frameDurationMs(now(),my.lastAt);
  my.fdur=my.fdur ? (my.fdur*0.9+raw*0.1) : raw;
  my.lastAt=now();
  var d=Math.round(my.fdur);
  if(d<10) d=10;
  if(d>100) d=100;
  return d;
}

function drainMse(my){
  if(!my.ready || my.busy || !my.buffer) return;
  if(!my.queue.length) return;
  // **一次合并多帧再 append**。直播流里一帧一个 appendBuffer 会被每次
  // updateend 的回调开销拖死（桩里 4 帧/500ms 就能把队列顶到 40 帧），
  // 合并成一段既省调用也省容器头。
  var parts=[], bytes=0, f;
  while(my.queue.length && parts.length<32 && bytes<512*1024){
    f=my.queue.shift();
    parts.push(f);
    bytes+=f.length;
  }
  var buf=(parts.length===1)?parts[0]:concat(parts);
  try{
    my.buffer.appendBuffer(buf);
    my.busy=true;
  }catch(e){
    my.err++;
    recover('mse:append');
  }
}

function onAppend(my){
  my.busy=false;
  if(sink!==my) return;
  if(my.initing){
    my.initing=false;
    my.ready=true;
    // init 刚落地：这时候要一段新鲜 GOP 最划算（缓存里那段可能是上一轮的）
    askKey(true);
  }
  drainMse(my);
}

function updateLiveEdge(my){
  if(!vv.buffered || !vv.buffered.length) return;
  var end=vv.buffered.end(vv.buffered.length-1);
  var behind=end-vv.currentTime;
  if(behind>1.5){
    try{ vv.currentTime=Math.max(0,end-0.35); }catch(e){}
  }
  if(vv.currentTime!==my.ct){
    my.ct=vv.currentTime;
    my.fr++;
    my.lastOut=now();
    markShown();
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

  if(sink && sink.kind==='wc'){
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
  }else if(sink && sink.kind==='mse'){
    var m=sink;
    // **播放进度必须在这里采**：`drainMse` 只在队列排空时才会更新它，
    // 而真实流里帧一直进来、队列几乎不空 —— 那样 fr/lastOut 永远不动，
    // 一次误判就会把正常的缓冲播放反复重启（桩里已经复现过）。
    updateLiveEdge(m);
    // 只有「还在收帧、却一直不出新画面」才算卡死；上游本来没帧不算
    if(m.buffer && m.fr>0 && m.lastOut && m.lastFed
       && t-m.lastOut>3000 && t-m.lastFed<1500){
      if(!m.dead){ m.dead=1; recover('mse:stalled'); }
    }
  }

  if(t-lastStat>2000){ lastStat=t; statLine(); }
}

function statLine(){
  var s=sink;
  var dec=s?s.kind:'none';
  var fr=s&&s.fr?s.fr:0, fed=s&&s.fed?s.fed:0, err=s&&s.err?s.err:0;
  var q=0;
  if(s && s.kind==='wc' && s.dec && s.dec.decodeQueueSize!=null) q=s.dec.decodeQueueSize;
  var dlast=(s && s.lastOut) ? ((now()-s.lastOut)/1000).toFixed(1) : '-';
  var kf=(s && s.needKey) ? 1 : 0;
  var fmt=(s && s.fmt) ? s.fmt : '-';
  var buf='none';
  if(s && s.kind==='mse' && vv.buffered && vv.buffered.length){
    buf=vv.buffered.start(0).toFixed(2)+'-'+vv.buffered.end(vv.buffered.length-1).toFixed(2);
  }
  send('P dec='+dec+' fr='+fr+' fed='+fed+' err='+err+' rst='+restarts
      +' q='+q+' kf='+kf+' fmt='+fmt+' dlast='+dlast+' shown='+shown
      +' buf='+buf+' fps='+fpsVal);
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
  if(fn){ try{ fn.call(el); return; }catch(e){} }
  // 明确不支持（iOS Safari 只允许 <video> 全屏）：说清楚，别让用户以为点了没反应
  if(!fsUnsupported){
    fsUnsupported=1;
    warn('no-fullscreen-api');
    tipShow('这个浏览器不支持网页全屏\n请用浏览器菜单里的「全屏」');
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

// ---------------------------------------------------------------- 遮罩 / 齿轮
function hideTap(){
  if(tapEl && tapEl.style.display!=='none') tapEl.style.display='none';
}

/**
 * 第一次用户手势统一走这里。
 *
 * 为什么在 pointerdown **和** click 都调一次：部分平板/浏览器只认其中一种手势
 * （iOS 上 pointerdown 期间不允许 AudioContext.resume，全屏也只有 video 能进）。
 * 两处都试，成功过的会在内部变成 no-op。
 */
function firstGesture(){
  hideTap();
  unlockAudio();
  if(autoFs && !fsElement()) fsRequest(document.documentElement);
}

// 兜底：如果 pointerdown 那一下没能解锁（平板常见），click 还有一次机会
document.addEventListener('click',function(e){
  if(uiTarget(e.target)) return;
  firstGesture();
},false);

function cfgPaint(){
  if(cfgCodec){
    cfgCodec.textContent = sink
        ? (sink.kind==='wc' ? 'H.264 · WebCodecs'
           : (sink.kind==='rtc' ? 'H.264 · WebRTC' : 'H.264 · 缓冲播放'))
        : '等待参数集';
  }
  if(cfgFs) cfgFs.textContent=autoFs?'开':'关';
  if(cfgAsp) cfgAsp.textContent=noAspectTip?'关':'开';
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

aspScale.addEventListener('click',function(e){ if(e&&e.preventDefault)e.preventDefault(); aspPick(1); },false);
aspScreen.addEventListener('click',function(e){ if(e&&e.preventDefault)e.preventDefault(); aspPick(0); },false);
aspIg.addEventListener('click',function(e){ if(e&&e.preventDefault)e.preventDefault(); aspIgnore(); },false);
aspNo.addEventListener('click',function(e){ if(e&&e.preventDefault)e.preventDefault(); aspNever(); },false);
aspEl.addEventListener('click',function(e){ if(e && e.stopPropagation) e.stopPropagation(); },false);

// 遮罩本身 pointer-events:none，点不到它；第一次手势由 onDown / document.click 接管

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
connect();
setInterval(tick,500);
})();
</script>
</body></html>
""".trimIndent()
}
