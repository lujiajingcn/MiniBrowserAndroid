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
  // ---------- 智能标题：从视频元素周围的文字提炼下载文件名 ----------
  // 背景：文件名原先取页面标题，而很多站点的页面标题就是网站名（甚至干脆没有），
  // 于是同一站点下的所有视频都存成同一个名字。这里改为采集视频元素周边的文字，
  // 由 pickTitle 统一清洗与择优（与桌面版 webview-preload.js 同一套思路）。
  var TITLE_SCORE = { elementAttr:100, heading:90, headingAfter:42, metaOg:78, desc:58, headingByline:45, containerAttr:50, classTitle:56, docTitle:30, host:5 };
  var TITLE_BLOCK_WORDS = ['首页','登录','注册','登入','退出','搜索','更多','视频','下载','上传','播放','暂停','全屏','弹幕','评论','点赞','投币','收藏','分享','举报','home','login','sign in','sign up','register','logout','search','more','video','download','upload','play','pause','fullscreen','comments',
  // 播放器控件 / UI 标签：真实站点实测，微博视频页的播放器容器 title 就是「视频播放器」，
  // 当成标题会存出「视频播放器.mp4」，毫无信息量。
  '视频播放器','播放器','正在加载','加载完成','静音','当前时间','时长',
  '媒体流类型','全屏播放','player','video player','loading','mute','muted',
  'play','pause','fullscreen','media stream type','duration'];
  var TITLE_TEXT_MAX = 160;
  var TITLE_MAX_LEN = 120;

  function normTitle(raw){
    if(raw===null||raw===undefined) return '';
    var s=String(raw);
    s=s.replace(/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f\u200b-\u200f\u2028\u2029\ufeff]/g,'');
    s=s.replace(/\u3000/g,' ').replace(/\s+/g,' ').trim();
    if(!s) return '';
    var nd=s.replace(/\s*\d{1,2}:\d{2}(?::\d{2})?$/,'').trim();
    if(nd.length>=2) s=nd;
    return s;
  }
  function siteKeys(name){
    var keys=[]; var n=normTitle(name).toLowerCase();
    if(!n) return keys;
    keys.push(n);
    var nw=n.replace(/^www\d?\./,'');
    if(nw && nw!==n) keys.push(nw);
    var bare=nw.replace(/\.[a-z]{2,}(?:\.[a-z]{2,})?$/,'');
    if(bare && bare!==nw && bare.length>=3) keys.push(bare);
    return keys;
  }
  function siteKeyFromHost(host){
    if(!host) return '';
    var h=String(host).toLowerCase().trim().split('/')[0].split(':')[0].split('?')[0].split('#')[0].replace(/^www\d?\./,'');
    var parts=h.split('.').filter(Boolean);
    if(!parts.length) return '';
    if(parts.length<=2) return parts[0];
    var last2=parts.slice(-2).join('.');
    if(/^(co|com|net|org|gov|edu|ac|ltd|group)\.[a-z]{2,}$/.test(last2)) return parts.slice(-3).join('.');
    return last2;
  }
  function isSiteOnly(text,names){
    var t=normTitle(text).toLowerCase();
    if(!t) return true;
    for(var i=0;i<names.length;i++){
      var ks=siteKeys(names[i]);
      for(var j=0;j<ks.length;j++) if(t===ks[j]) return true;
    }
    return false;
  }
  function stripSiteSuffix(text,names){
    var s=normTitle(text); if(!s) return '';
    // '_'（无空格）也要认：B 站的 og:title 是「标题_哔哩哔哩_bilibili」这种写法。
  // 只剥离**已知**站点名，所以不会误伤正常的「Foo_bar」式标题。
  var seps=[' - ',' | ',' – ',' — ',' _ ','_',' · ','－'];
    for(var i=0;i<names.length;i++){
      var ks=siteKeys(names[i]);
      for(var j=0;j<ks.length;j++){
        var k=ks[j]; if(!k||k.length<2) continue;
        for(var m=0;m<seps.length;m++){
          var suf=seps[m]+k, lower=s.toLowerCase();
          if(s.length>suf.length && lower.slice(-suf.length)===suf.toLowerCase()) s=s.slice(0,s.length-suf.length).trim();
        }
      }
    }
    return s;
  }
  function isBlockWord(text){
    var t=normTitle(text).toLowerCase();
    if(!t) return true;
    for(var i=0;i<TITLE_BLOCK_WORDS.length;i++) if(t===TITLE_BLOCK_WORDS[i]) return true;
    return false;
  }
  // 相对时间（刚刚 / 3 分钟前 / 2 hours ago …）：出现在文字开头说明这是
  // 「发布于 xx」这类元数据，不是标题。
  var TITLE_REL_TIME_HEAD = /^(刚刚|刚才|今天|昨天|前天|\d+\s*(秒|分钟|分|小时|天|周|个?月|年)前|ago\b|just now|\d+\s*(seconds?|minutes?|mins?|hours?|hrs?|days?|weeks?|months?|years?)\s+ago\b)/i;
  var TITLE_REL_TIME_ANY = /(刚刚|\d+\s*(秒|分钟|分|小时|天|周|个?月|年)前|just now|\d+\s*(seconds?|minutes?|mins?|hours?|hrs?|days?|weeks?)\s+ago\b)/i;
  function isRelativeTimeText(text){
    var t=normTitle(text);
    if(!t) return false;
    return TITLE_REL_TIME_HEAD.test(t);
  }
  function containsRelativeTime(text){
    var t=normTitle(text);
    if(!t) return false;
    return TITLE_REL_TIME_ANY.test(t);
  }
  // 从一段描述文字里取「像标题」的部分：优先首句，其次按逗号切，最多 max 字。
  function titleFromDescription(text,max){
    var t=normTitle(text);
    if(!t) return '';
    var lim=max||40;
    // 正文后面常跟着「作者名 + 链接」（真实站点实测微博视频页：
    // 「小猫会用手探主人鼻息 http://t.cn/AXQODGCR 都是猫狗5」），链接之前的才是标题
    var link=t.match(/^([^\s]{1,120}?)\s*(https?:\/\/|www\.)\S+/i);
    if(link&&link[1]) t=link[1].trim();
    var sent=t.match(/^[\s\S]{0,200}?[。！？!?；;…]/);
    if(sent) t=sent[0].replace(/[。！？!?；;…\s]+$/,'');
    if(t.length>lim){
      // 贪婪匹配：取窗口内**最后一个**逗号/顿号，保留尽可能多的正文。
      // （惰性匹配会取第一个逗号，「当你意识到，人生本来…」会被砍成「当你意识到」。）
      var part=t.slice(0,lim).match(/^[\s\S]*[，,、]/);
      t=(part?part[0]:t.slice(0,lim)).replace(/[，,、\s]+$/,'');
    }
    return t.slice(0,lim);
  }
  // 文本是否像「类名 / 标识符」而不是人话标题。
  // 真实站点实测（微博首页）：video.js 字幕设置面板里 <select> 的选项文字
  // （White/Black/Red/Green/Blue/Yellow/Magenta）拼在一起就成了
  // 「ColorWhiteBlackRedGreenBlueYellowMagenta」，被当成描述文案取了进去。
  function looksLikeIdentifier(text){
    var t=normTitle(text);
    if(!t) return true;
    if(/\s/.test(t)) return false;        // 有空白 → 是句子
    if(t.length<16) return false;           // 太短，不可能是类名
    if(!/^[A-Za-z]+$/.test(t)) return false; // 含数字/符号 → 不是纯类名
    return /[a-z][A-Z]/.test(t);            // 内部大写 → CamelCase 拼接
  }
  function pickTitle(cands,host,siteNames,fallback){
    var names=[];
    if(host) names.push(String(host));
    if(host) names.push(String(host).replace(/^www\d?\./i,''));
    var sk=siteKeyFromHost(host||''); if(sk) names.push(sk);
    if(siteNames) siteNames.forEach(function(n){ if(n) names.push(String(n)); });
    var best=null;
    for(var i=0;i<cands.length;i++){
      var c=cands[i]; if(!c) continue;
      var t=normTitle(c.text);
      if(!t||t.length>TITLE_TEXT_MAX) continue;
      t=stripSiteSuffix(t,names);
      if(!t) continue;
      if(isSiteOnly(t,names)) continue;
      if(isBlockWord(t)) continue;
      if(looksLikeIdentifier(t)) continue;
      var sc=typeof c.score==='number'?c.score:0;
      var src=c.source||'';
      if(!best||sc>best.score) best={text:t,source:src,score:sc};
    }
    if(best){
      // 页面级标题常常就是「周边标题 + 站点后缀」（og:title = "标题 - 站点名"），
      // 这种情况下要的是更具体的那个。判据取「页面标题以周边标题开头」。
      if(best.source==='metaOg'||best.source==='docTitle'){
        for(var i=0;i<cands.length;i++){
          var hc=cands[i];
          if(!hc||hc.source!=='heading') continue;
          var ht=normTitle(hc.text);
          if(ht.length<2) continue;
          var trimmed=best.text.toLowerCase().replace(/^[\s\-_|–—·・]+/,'');
          if(trimmed.indexOf(ht.toLowerCase())===0){ best={text:ht,source:'heading',score:best.score}; break; }
        }
      }
      return best.text.slice(0,TITLE_MAX_LEN);
    }
    var fb=normTitle(fallback||'');
    if(fb){ var ft=stripSiteSuffix(fb,names); if(ft && !isSiteOnly(ft,names) && !isBlockWord(ft)) return ft.slice(0,TITLE_MAX_LEN); }
    var hn=normTitle(host||'');
    return hn?hn.slice(0,TITLE_MAX_LEN):'';
  }
  function attrText(el,name){ try{ return el?normTitle(el.getAttribute(name)||''):''; }catch(e){ return ''; } }
  function cleanText(el,max){
    if(!el) return '';
    var node=el, t='';
    try{
      node=el.cloneNode(true);
      var junk=node.querySelectorAll('time, [class*="time" i], [class*="duration" i], [class*="badge" i]');
      for(var i=0;i<junk.length;i++){ var j=junk[i]; if(j&&j.parentNode) j.parentNode.removeChild(j); }
    }catch(e){ node=el; }
    try{ t=node.textContent||''; }catch(e){ t=''; }
    return normTitle(t).slice(0,max||120);
  }
  function inChrome(el){
    var n=el,d=0;
    while(n&&n.nodeType===1&&d<12){
      var tg=n.tagName;
      if(tg==='NAV'||tg==='HEADER'||tg==='FOOTER'||tg==='ASIDE') return true;
      n=n.parentElement; d++;
    }
    return false;
  }
  // 返回 { el, relation }：relation='before'（视频之前）/ 'after'（视频之后）。
  // 「之后」的标题多半属于别的区块（真实站点实测：Wikimedia 文件页播放器下方的
  // <h2>Captions</h2> 是字幕区标题，不是视频名），要区分开、权重压低。
  function nearestHeading(container,videoEl){
    if(!container||!videoEl) return null;
    var heads=null;
    try{ heads=container.querySelectorAll('h1,h2,h3,h4,h5,h6'); }catch(e){ return null; }
    if(!heads||!heads.length) return null;
    var before=null, after=null;
    for(var i=0;i<heads.length;i++){
      var h=heads[i]; if(!h||h.nodeType!==1) continue;
      var pos=0; try{ pos=h.compareDocumentPosition(videoEl); }catch(e){ pos=0; }
      // 4 = DOCUMENT_POSITION_FOLLOWING（video 在 h 之后）；2 = PRECEDING
      if(pos&4) before=h; else if(pos&2 && !after) after=h;
    }
    if(before) return {el:before,relation:'before'};
    if(after) return {el:after,relation:'after'};
    return null;
  }
  // 元素是否「看得见」：隐藏的播放器面板里的文字不能当标题
  // （video.js 的字幕设置弹窗：display:none，矩形宽高都是 0）
  function elVisible(el){
    if(!el) return false;
    try{
      if(el.isConnected===false) return false;
      var r=el.getBoundingClientRect();
      if(!r||(r.width<=0&&r.height<=0)) return false;
      var view=(el.ownerDocument&&el.ownerDocument.defaultView)||window;
      if(view&&typeof view.getComputedStyle==='function'){
        var cs=view.getComputedStyle(el);
        if(cs){
          if(cs.display==='none'||cs.visibility==='hidden'||cs.visibility==='collapse') return false;
          if(parseFloat(cs.opacity||'1')===0) return false;
        }
      }
      return true;
    }catch(e){ return true; }
  }
  // 候选元素与视频是否「横向对齐」：完全不在视频所在那一列的（侧栏）不是标题。
  // 真实站点实测：微博首页左栏的 <h3>自定义分组</h3> 在文档顺序上排在视频前面，
  // 于是被当成了视频的标题，但它在左栏、视频在中间内容栏，两者横向不重叠。
  function horizontallyAligned(el,videoEl){
    if(!el||!videoEl) return true;
    try{
      var a=el.getBoundingClientRect(), b=videoEl.getBoundingClientRect();
      if(!a||!b) return true;
      if(b.width<=0||b.height<=0) return true; // 视频还没布局出来，判不了就放行
      var tol=8;
      return a.left<=b.right+tol && a.right+tol>=b.left;
    }catch(e){ return true; }
  }
  // 候选元素与视频的「最近公共祖先」离视频有多远（层数）：越小越贴近这个视频。
  // 真实站点实测（微博首页信息流）：本帖正文 → 8；旁边帖子的正文 → 13。
  function caDepthFromVideo(el,videoEl){
    if(!el||!videoEl) return 40;
    var chain=[]; var n=el; var guard=0;
    while(n&&n.nodeType===1&&guard++<60){ chain.push(n); n=n.parentElement; }
    var d=0; n=videoEl; guard=0;
    while(n&&n.nodeType===1&&guard++<60){
      if(chain.indexOf(n)>=0) return d;
      n=n.parentElement; d++;
    }
    return 40;
  }
  // 候选元素是否与视频「同块」：祖先里必须有一个（6 层以内）包含这个视频
  function sameBlockWithVideo(el,videoEl){
    if(!el||!videoEl) return false;
    var node=el; var level=0;
    while(node&&node.nodeType===1&&level<6){
      try{ if(node.contains&&node.contains(videoEl)) return true; }catch(e){}
      node=node.parentElement; level++;
    }
    return false;
  }
  // 播放器自己的 UI 文字（控件、菜单、弹窗）永远不是标题
  function isInsidePlayer(el,videoRoot){
    if(!el||!videoRoot) return false;
    try{ return videoRoot.contains(el); }catch(e){ return false; }
  }
  // 视频附近的描述/正文文本：社交站点（微博等）没有真正的标题元素，
  // 视频的说明文字就在播放器旁边。返回「像标题」的部分（首句，最多 40 字）。
  function descriptionCandidate(container,videoRoot,videoEl){
    var nodes=null;
    try{ nodes=container.querySelectorAll('[class*="desc"], [class*="caption"], [class*="summary"], [class*="intro"], [class*="abstract"], [class*="content"], [class*="text"]'); }catch(e){ return ''; }
    if(!nodes||!nodes.length) return null;
    var best=''; var bestEl=null;
    for(var i=0;i<nodes.length;i++){
      var n=nodes[i];
      if(!n||n.nodeType!==1) continue;
      // 注意：这里**不能**排除播放器内部的元素 —— 微博视频页的文案就显示在
      // 播放器浮层里。播放器的控件文字靠下面的 class 规则排除（control/menu/dialog…）。
      var cls='';
      try{ cls=(typeof n.className==='string'?n.className:'')+' '+(n.id||''); }catch(e){ cls=''; }
      // 排除播放器控件 / 按钮 / 图标等 UI 元素
      // （微博的 vjs-control-text 就是这类，否则会抽出「正在加载 视频播放器。」）
      if(/control|btn|button|label|icon|menu|toolbar|player|count|time|meta|tag|dialog|modal|tip|tooltip|hint|alert|toast/i.test(cls)) continue;
      // 隐藏的面板里的文字不是标题（见 elVisible 注释里的真实案例）
      if(!elVisible(n)) continue;
      // 不在视频所在那一列的（侧栏等）不算标题
      if(!horizontallyAligned(n,videoEl)) continue;
      var t='';
      try{ t=normTitle(n.textContent||''); }catch(e){ t=''; }
      var len=t.length;
      if(len<20||len>400) continue;
      if(!bestEl||len>best.length){ best=t; bestEl=n; }
    }
    if(!best) return null;
    return {text:titleFromDescription(best,40), el:bestEl};
  }
  function classTitleText(container,videoEl,videoRoot){
    var nodes=null;
    try{ nodes=container.querySelectorAll('[class*="title"], [class*="Title"], [class*="name"], [class*="Name"], [class*="heading"], [class*="subject"]'); }catch(e){ return ''; }
    if(!nodes||!nodes.length) return '';
    for(var i=0;i<nodes.length;i++){
      var n=nodes[i]; if(!n||n.nodeType!==1) continue;
      if(isInsidePlayer(n,videoRoot)) continue;
      if(!elVisible(n)) continue;
      if(!sameBlockWithVideo(n,videoEl)) continue;
      if(!horizontallyAligned(n,videoEl)) continue;
      var cls='';
      try{ cls=(typeof n.className==='string'?n.className:'')+' '+(n.id||''); }catch(e){ cls=''; }
      // 排除「下一个视频 / 推荐视频 / 相关推荐」这类**别的视频**的标题元素
      // （真实站点实测微博视频页的 wbpv-next-video-name 是「下一个视频」的作者名）
      if(/next|prev|recommend|related|others|similar|more/i.test(cls)) continue;
      try{ if(videoEl&&n.contains(videoEl)) continue; }catch(e){}
      var inner=null;
      try{ inner=n.querySelector('[class*="title"], [class*="Title"], [class*="name"], [class*="Name"]'); }catch(e){ inner=null; }
      if(inner) continue;
      var t=cleanText(n,100);
      if(t&&t.length>=2) return {text:t, el:n};
    }
    return null;
  }
  function metaContent(doc,names){
    if(!doc) return '';
    for(var i=0;i<names.length;i++){
      var el=null;
      try{ el=doc.querySelector('meta[property="'+names[i]+'"], meta[name="'+names[i]+'"]'); }catch(e){ el=null; }
      if(!el) continue;
      var c=normTitle(el.getAttribute('content')||'');
      if(c) return c;
    }
    return '';
  }
  function smartTitle(v){
    if(!v||v.nodeType!==1) return '';
    var doc=v.ownerDocument; if(!doc) return '';
    var host=(location.host||'');
    var cands=[];
    var own=['title','data-title','data-video-title','data-name','aria-label'];
    for(var i=0;i<own.length;i++){ var t=attrText(v,own[i]); if(t) cands.push({text:t,score:TITLE_SCORE.elementAttr}); }
    var videoRoot=v.parentElement||null;
    var node=v.parentElement, depth=1;
    // 深度上限 12：真实站点里 <h1> 往往在好几层之外
    // （Wikimedia 文件页：video → span → div#file → div#mw-content-text →
    //   div#bodyContent → div#content 才够到 h1），8 层不够。
    while(node&&depth<=12){
      if(node.tagName==='HTML') break;
      if(!inChrome(node)){
        var ca=attrText(node,'title')||attrText(node,'aria-label');
        if(ca) cands.push({text:ca,score:TITLE_SCORE.containerAttr-depth*2});
        var h=nearestHeading(node,v);
        // 必须与视频同块、且在同一列：否则会取到别的区块的标题
        // （微博左侧导航的 <h3>自定义分组</h3>）
        if(h&&sameBlockWithVideo(h.el,v)&&horizontallyAligned(h.el,v)){
          var raw='';
          try{ raw=normTitle(h.el.textContent||''); }catch(e){ raw=''; }
          var ht=cleanText(h.el,120);
          // 「1分钟前 来自 华为Mate XT 非凡大师」这类是发布元数据，不是标题 → 直接丢
          if(ht&&!isRelativeTimeText(raw)){
            var base=h.relation==='before'?TITLE_SCORE.heading:TITLE_SCORE.headingAfter;
            // 距离用「最近公共祖先离视频有多远」：同一区块里的标题才拿得到高分
            var hDist=Math.max(depth,caDepthFromVideo(h.el,v));
            var sc=base-hDist*(h.relation==='before'?3:2);
            // 短标题 + 父容器里有相对时间 → 是「作者名 + 时间」的署名栏，不是视频名
            // （真实站点实测：微博博文页的 <h3> 是博主昵称）
            if(h.relation==='before'&&ht.length<=6){
              var ptext='';
              try{ var pe=h.el.parentElement; ptext=pe?normTitle(pe.textContent||''):''; }catch(e){ ptext=''; }
              if(containsRelativeTime(ptext)) sc=TITLE_SCORE.headingByline;
            }
            cands.push({text:ht,source:'heading',score:sc});
          }
        }
        // 描述/正文文本：社交站点的视频说明就在播放器旁边
        if(depth<=10){ var dt=descriptionCandidate(node,videoRoot,v); if(dt) cands.push({text:dt.text,source:'desc',score:TITLE_SCORE.desc-Math.max(depth,caDepthFromVideo(dt.el,v))}); }
        if(depth<=6){ var ct=classTitleText(node,v,videoRoot); if(ct) cands.push({text:ct.text,source:'classTitle',score:TITLE_SCORE.classTitle-Math.max(depth,caDepthFromVideo(ct.el,v))*2}); }
      }
      node=node.parentElement; depth++;
    }
    var meta=metaContent(doc,['og:title','twitter:title','title']);
    if(meta) cands.push({text:meta,score:TITLE_SCORE.metaOg});
    var dt=normTitle(doc.title||'');
    if(dt) cands.push({text:dt,score:TITLE_SCORE.docTitle});
    if(host) cands.push({text:host,score:TITLE_SCORE.host});
    var siteName=metaContent(doc,['og:site_name']).slice(0,40);
    var out=pickTitle(cands,host,[siteName],doc.title||'');
    return out||'video';
  }

  function reportVideos(force){
    scanM3u8(); var list=[];
    videoRegistry.forEach(function(v){ var s=collectSources(v); if(s.length) list.push({sources:s, title:smartTitle(v)}); });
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
