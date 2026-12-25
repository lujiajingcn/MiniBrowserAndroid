package com.minibrowser.web

/**
 * 注入到每个页面的 JS（对应 Electron 版 webview-preload.js）。
 * 职责：
 *  1) 拦截页面内可导航链接的点击 —— 按 MB_OPEN_NEW_TAB 决定「新标签打开」还是「当前页打开」；
 *  2) 重写 window.open —— 弹窗统一转发为「新标签打开」，杜绝原生浮窗；
 *  3) 探测页面内 <video> 源（直链 + 页面级捕获的 .m3u8），通过 MBBridge.reportVideos 上报；
 *  4) 暴露 window.MB_scanVideos() 供工具栏「下载视频」主动触发。
 * 用 nodeType + tagName 字符串判定，避免跨隔离世界构造函数身份不可靠的问题。
 */
object VideoDetector {
    // 说明：这是 Kotlin 原始字符串（"""..."""），
    // 里面的正则若需要字面量 $ ，必须用 ${'$'} 转义，否则会被当成字符串模板。
    val SCRIPT: String
        get() = """
(function(){
  if (window.__mb_injected) return;
  window.__mb_injected = true;
  // 只在未设置时给默认值：注入前 evaluateJavascript 已经按设置写入过，
  // 这里若无条件写死 true 会把「链接在新标签页打开=关」的设置覆盖掉。
  if (typeof window.MB_OPEN_NEW_TAB !== 'boolean') window.MB_OPEN_NEW_TAB = true;

  function findAnchor(path){
    if(!path) return null;
    for(var i=0;i<path.length;i++){ var el=path[i];
      if(el && el.nodeType===1 && el.tagName==='A' && el.href) return el; }
    return null;
  }
  // 判断是否「跨页面导航」的链接（同页锚点、其它协议不算）
  // 这里用协议字符串比较而非正则，避免 $ 在 Kotlin 原始字符串里的模板转义问题
  function isNavigable(href){
    try{ var u=new URL(href, location.href);
      var p=u.protocol.toLowerCase();
      if(p!=='http:' && p!=='https:' && p!=='about:' && p!=='file:') return false;
      if(u.host===location.host && u.pathname===location.pathname && u.search===location.search && u.hash!==location.hash) return false;
      return true;
    }catch(e){ return false; }
  }
  document.addEventListener('click', function(e){
    if(e.button!==0) return;
    // 橡皮擦激活时让路：否则点链接会先开新标签，之后橡皮擦才删除元素
    try{ if(document.documentElement && document.documentElement.getAttribute('data-mb-eraser')==='1') return; }catch(_){}
    var a=findAnchor(e.composedPath?e.composedPath():[e.target]);
    if(!a) return;
    var href=a.href;
    if(!href || !isNavigable(href)) return;
    // 关键：只有确实要「新标签打开」时才拦截默认行为。
    // 若在判断前就 preventDefault，开关关闭时链接会被拦下来却不做任何跳转 —— 整页链接全部失效。
    if(!(window.MB_OPEN_NEW_TAB && window.MBBridge)) return;
    e.preventDefault(); e.stopPropagation();
    window.MBBridge.openLink(href);
  }, true);

  var _origOpen = window.open;
  window.open = function(url){
    if(url && window.MBBridge){ window.MBBridge.openLink(String(url)); return null; }
    return _origOpen ? _origOpen.apply(window, arguments) : null;
  };

  var videoRegistry = new Set();
  var capturedM3u8 = [];
  var lastReport = '';
  function classify(url){
    if(!url) return 'other';
    if(/m3u8/i.test(url)) return 'hls';
    if(/\.mpd(\?|${'$'})/i.test(url)) return 'dash';
    if(/\.(mp4|m4v)(\?|${'$'})/i.test(url)) return 'mp4';
    if(/\.webm(\?|${'$'})/i.test(url)) return 'webm';
    if(/\.flv(\?|${'$'})/i.test(url)) return 'flv';
    if(/\.mkv(\?|${'$'})/i.test(url)) return 'mkv';
    if(/\.(mp3|m4a|aac|wav|ogg|opus)(\?|${'$'})/i.test(url)) return 'audio';
    return 'other';
  }
  function collectSources(v){
    var srcs=[]; var seen={};
    function add(u){ if(!u) return; try{ u=new URL(u, location.href).href; }catch(e){}
      if(seen[u]) return; seen[u]=1; srcs.push({url:u, kind:classify(u)}); }
    try{ var ss=v.querySelectorAll('source'); for(var i=0;i<ss.length;i++) if(ss[i].src) add(ss[i].src); }catch(e){}
    var cur=v.currentSrc||v.src;
    if(cur && !/^blob:/i.test(cur)) add(cur);
    capturedM3u8.forEach(function(m){ add(m); });
    return srcs;
  }
  function scanM3u8(){
    try{ var es=performance.getEntriesByType('resource');
      for(var i=0;i<es.length;i++){ var n=es[i].name;
        if(/(m3u8|\.mpd(\?|${'$'}))/i.test(n) && capturedM3u8.indexOf(n)<0) capturedM3u8.push(n); }
    }catch(e){}
  }
  function scanVideos(){
    var nodes=document.querySelectorAll('video');
    for(var i=0;i<nodes.length;i++){ if(!videoRegistry.has(nodes[i])) videoRegistry.add(nodes[i]); }
  }
  // force=true 用于工具栏主动触发；周期扫描则做去重，避免每几秒就往原生侧推一次相同结果
  function reportVideos(force){
    scanM3u8(); var list=[];
    videoRegistry.forEach(function(v){ var s=collectSources(v); if(s.length) list.push({sources:s, title:document.title||location.host||'video'}); });
    var json=JSON.stringify(list);
    if(!force && json===lastReport) return;
    lastReport=json;
    if(window.MBBridge) window.MBBridge.reportVideos(json);
  }
  var _obs=new MutationObserver(function(){ scanVideos(); reportVideos(false); });
  try{ _obs.observe(document.documentElement,{childList:true,subtree:true}); }catch(e){}
  scanVideos(); reportVideos(false);
  setInterval(function(){ scanVideos(); reportVideos(false); }, 3000);
  window.MB_scanVideos = function(){ reportVideos(true); };
})();
""".trimIndent()
}
