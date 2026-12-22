package com.minibrowser.web

/**
 * 页面增强注入脚本（对应 Electron 版 renderer.js 里的
 * 去粗体 / 黑白模式 / 纯文本视图 + element-eraser.js 的橡皮擦）。
 *
 * 端上用 evaluateJavascript 注入，样式/覆盖层都由脚本自行创建与移除：
 *  - 导航后注入失效，由 BrowserWebView 在 onPageFinished 里按开关状态重放；
 *  - 全部逻辑只依赖 DOM，不依赖 Node / Electron API，规则与桌面端保持一致。
 */
object PageEnhance {

    /** 去粗体：所有元素字重降为 normal（与桌面端 DEBOLD_PAGE_CSS 同口径）。 */
    fun debold(on: Boolean): String = """
(function(on){
  var id = '__mb_debold_style';
  var el = document.getElementById(id);
  if (!on) { if (el) el.remove(); return; }
  if (el) return;
  var s = document.createElement('style');
  s.id = id;
  s.textContent = '*, *::before, *::after { font-weight: normal !important; }';
  (document.head || document.documentElement).appendChild(s);
})(${if (on) "true" else "false"});
""".trimIndent()

    /**
     * 黑白模式：改写元素颜色值而不是加滤镜，避免文字抗锯齿变灰（与桌面端 GRAYSCALE_SCRIPT 一致）。
     * 图片/视频/canvas 等媒体元素用 grayscale 滤镜。
     */
    fun grayscale(on: Boolean): String = """
(function(on) {
  var FLAG = '__mbGrayOn';
  var ORIG = '__mbGrayOrig';
  var PROPS = [
    'color', 'background-color',
    'border-top-color', 'border-right-color', 'border-bottom-color', 'border-left-color',
    'outline-color', 'text-decoration-color', 'column-rule-color', 'caret-color',
    'fill', 'stroke',
    'background-image', 'box-shadow', 'text-shadow'
  ];
  var MEDIA = /^(IMG|VIDEO|CANVAS|PICTURE)$/;
  var timer = null;

  function gray(c) {
    var m = /^rgba?\(([^)]+)\)/.exec(c || '');
    if (!m) return null;
    var p = m[1].split(',').map(function(s) { return parseFloat(s); });
    if (p.length < 3 || isNaN(p[0]) || isNaN(p[1]) || isNaN(p[2])) return null;
    var r = p[0], g = p[1], b = p[2], a = p.length > 3 ? p[3] : 1;
    if (r === g && g === b) return null;
    var l = Math.round(0.2126 * r + 0.7152 * g + 0.0722 * b);
    return a === 1
      ? 'rgb(' + l + ',' + l + ',' + l + ')'
      : 'rgba(' + l + ',' + l + ',' + l + ',' + a + ')';
  }

  function grayColors(v) {
    if (!v || v === 'none') return null;
    var out = v.replace(/rgba?\([^)]+\)/g, function(m) {
      var g = gray(m);
      return g || m;
    });
    return out === v ? null : out;
  }

  function applyTo(doc) {
    if (!doc || !doc.defaultView) return;
    var win = doc.defaultView;
    var all = doc.querySelectorAll('*');
    for (var i = 0; i < all.length; i++) {
      var el = all[i];
      if (!el.style) continue;
      var orig = el[ORIG];
      if (on && !orig) {
        orig = {};
        for (var k = 0; k < PROPS.length; k++) {
          var prop = PROPS[k];
          var v = el.style.getPropertyValue(prop);
          orig[prop] = { value: v || null, priority: el.style.getPropertyPriority(prop) };
        }
        if (MEDIA.test(el.tagName)) {
          var f = el.style.getPropertyValue('filter');
          orig.filter = { value: f || null, priority: el.style.getPropertyPriority('filter') };
        }
        el[ORIG] = orig;
      }
      if (on) {
        var cs = win.getComputedStyle(el);
        for (var j = 0; j < PROPS.length; j++) {
          var p2 = PROPS[j];
          var raw = cs.getPropertyValue(p2);
          var stringProp = (p2 === 'background-image' || p2 === 'box-shadow' || p2 === 'text-shadow');
          var nv = stringProp ? grayColors(raw) : gray(raw);
          if (nv && el.style.getPropertyValue(p2) !== nv) {
            try { el.style.setProperty(p2, nv, 'important'); } catch (e) {}
          }
        }
        if (MEDIA.test(el.tagName) && el.style.getPropertyValue('filter') !== 'grayscale(1)') {
          try { el.style.setProperty('filter', 'grayscale(1)', 'important'); } catch (e) {}
        }
      } else if (orig) {
        Object.keys(orig).forEach(function(prop) {
          var o = orig[prop];
          if (o.value) el.style.setProperty(prop, o.value, o.priority);
          else el.style.removeProperty(prop);
        });
        delete el[ORIG];
      }
    }
    var frames = doc.querySelectorAll('iframe, frame');
    for (var n = 0; n < frames.length; n++) {
      try { applyTo(frames[n].contentDocument); } catch (e) {}
    }
  }

  function winOn() { return !!window[FLAG]; }
  function schedule() {
    if (timer) clearTimeout(timer);
    timer = setTimeout(function() { timer = null; if (winOn()) applyTo(document); }, 120);
  }

  window[FLAG] = !!on;
  if (on) {
    applyTo(document);
    if (!window[FLAG + 'Observer']) {
      window[FLAG + 'Observer'] = new MutationObserver(schedule);
      window[FLAG + 'Observer'].observe(document.documentElement, {
        childList: true, subtree: true, attributes: true, attributeFilter: ['style', 'class']
      });
    }
  } else {
    if (window[FLAG + 'Observer']) {
      window[FLAG + 'Observer'].disconnect();
      window[FLAG + 'Observer'] = null;
    }
    applyTo(document);
  }
  return { on: !!on, flag: window[FLAG] };
})(${if (on) "true" else "false"});
""".trimIndent()

    /** 纯文本视图：把 innerText 提取到铺满视口的 pre 覆盖层，关闭时移除即可恢复。 */
    fun plainText(on: Boolean): String = """
(function(on) {
  var ID = '__mb_plain_text_view';
  var prev = document.getElementById(ID);
  if (!on) {
    if (prev) prev.remove();
    if (document.documentElement) document.documentElement.style.overflow = '';
    return { on: false, removed: !!prev };
  }
  if (prev) return { on: true, reused: true, chars: (prev.textContent || '').length };

  var host = document.body || document.documentElement;
  if (!host) return { on: false, error: 'no-body' };

  var text = '';
  try { text = host.innerText || ''; } catch (_) {}
  if (!text.trim()) {
    var parts = [];
    var frames = document.getElementsByTagName('iframe');
    for (var i = 0; i < frames.length; i++) {
      try {
        var d = frames[i].contentDocument;
        if (d && d.body) {
          var s = d.body.innerText || d.body.textContent || '';
          if (s.trim()) parts.push(s.trim());
        }
      } catch (_) {}
    }
    text = parts.join('\n\n');
  }
  if (!text.trim()) {
    try { text = host.textContent || ''; } catch (_) {}
  }
  text = String(text).replace(/\r\n?/g, '\n').replace(/\n{3,}/g, '\n\n').trim();

  var pre = document.createElement('pre');
  pre.id = ID;
  pre.setAttribute('style',
    'position:fixed !important;top:0 !important;left:0 !important;' +
    'right:0 !important;bottom:0 !important;z-index:2147483647 !important;' +
    'box-sizing:border-box !important;margin:0 !important;padding:18px 16px !important;' +
    'background:#ffffff !important;color:#111111 !important;' +
    'font:15px/1.7 -apple-system,BlinkMacSystemFont,"Segoe UI","Microsoft YaHei",sans-serif !important;' +
    'white-space:pre-wrap !important;word-break:break-word !important;overflow-wrap:break-word !important;' +
    'overflow:auto !important;text-align:left !important;' +
    'user-select:text !important;-webkit-user-select:text !important;');
  pre.textContent = text;
  host.appendChild(pre);
  try { document.documentElement.style.overflow = 'hidden'; } catch (_) {}
  return { on: true, chars: text.length };
})(${if (on) "true" else "false"});
""".trimIndent()

    /**
     * 橡皮擦（触屏版）：高亮命中元素，点击/按下即删除元素及其全部子元素。
     * 用 pointer 事件（WebView Chromium 支持），不可用时退化为 touch/mouse 事件；
     * 与桌面 element-eraser.js 的 Shadow DOM 覆盖层同思路，并打上 data-mb-eraser
     * 标记让 VideoDetector 的链接点击拦截让路。
     */
    fun eraser(on: Boolean): String = """
(function(on){
  var HOST_ID = '__mb_eraser_overlay__';
  if (!on) {
    try {
      if (window.__mbEraserCleanup) { window.__mbEraserCleanup(); window.__mbEraserCleanup = null; }
    } catch (_) {}
    var prev = document.getElementById(HOST_ID);
    if (prev) prev.remove();
    try {
      document.documentElement.style.cursor = '';
      document.documentElement.removeAttribute('data-mb-eraser');
    } catch (_) {}
    return;
  }
  if (document.getElementById(HOST_ID)) return;

  var host = document.createElement('div');
  host.id = HOST_ID;
  host.style.cssText = 'all:initial;position:fixed;left:0;top:0;width:0;height:0;z-index:2147483647;';
  var root = host.attachShadow ? host.attachShadow({ mode: 'open' }) : host;
  var style = document.createElement('style');
  style.textContent =
    '.box{position:fixed;pointer-events:none;border:2px solid #ff3b30;' +
    'background:rgba(255,59,48,0.18);z-index:2147483647;display:none;box-sizing:border-box;}' +
    '.bar{position:fixed;top:0;left:0;padding:4px 10px;background:rgba(20,20,20,.92);color:#fff;' +
    'font:12px/1.6 monospace;z-index:2147483647;pointer-events:none;display:none;max-width:100%;' +
    'overflow:hidden;white-space:nowrap;text-overflow:ellipsis;}';
  var box = document.createElement('div');
  box.className = 'box';
  var bar = document.createElement('div');
  bar.className = 'bar';
  root.appendChild(style);
  root.appendChild(box);
  root.appendChild(bar);
  (document.body || document.documentElement).appendChild(host);

  try { document.documentElement.setAttribute('data-mb-eraser', '1'); } catch (_) {}
  document.documentElement.style.cursor = 'crosshair';
  var suppressClickUntil = 0;

  function esc(s) {
    return String(s).replace(/[&<>"']/g, function(c) {
      return { '&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;' }[c];
    });
  }
  function paint(el) {
    if (!el || !el.isConnected) {
      box.style.display = 'none';
      bar.style.display = 'none';
      return;
    }
    var r = el.getBoundingClientRect();
    box.style.display = 'block';
    box.style.left = r.left + 'px';
    box.style.top = r.top + 'px';
    box.style.width = Math.max(r.width, 1) + 'px';
    box.style.height = Math.max(r.height, 1) + 'px';
    var cls = ((el.getAttribute && el.getAttribute('class')) || '').trim().split(/\s+/).filter(Boolean).slice(0, 3).join('.');
    bar.style.display = 'block';
    bar.innerHTML =
      '<span style="color:#ff6b6b">' + esc(el.tagName.toLowerCase()) + '</span>' +
      (el.id ? '<span style="color:#7ec8ff">#' + esc(el.id) + '</span>' : '') +
      (cls ? '<span style="color:#9fe870">.' + esc(cls) + '</span>' : '') +
      ' <span style="opacity:.75">' + Math.round(r.width) + ' × ' + Math.round(r.height) + '</span>';
    var barH = bar.offsetHeight || 22;
    bar.style.top = (r.top < barH + 4 ? Math.max(r.bottom + 4, 0) : r.top - barH) + 'px';
  }
  function at(x, y) {
    var stack = document.elementsFromPoint ? document.elementsFromPoint(x, y) : [];
    for (var i = 0; i < stack.length; i++) {
      var el = stack[i];
      if (!el || el.nodeType !== 1) continue;
      if (el.id === HOST_ID) continue;
      if (el.tagName === 'HTML' || el.tagName === 'BODY') continue;
      return el;
    }
    return null;
  }
  function pointOf(e) {
    if (e.touches && e.touches.length) return e.touches[0];
    if (e.changedTouches && e.changedTouches.length) return e.changedTouches[0];
    return e;
  }
  function onMove(e) {
    var p = pointOf(e);
    paint(at(p.clientX, p.clientY));
  }
  function onDelete(e) {
    if (Date.now() < suppressClickUntil) return;
    var p = pointOf(e);
    var el = at(p.clientX, p.clientY);
    if (!el) return;
    e.preventDefault();
    e.stopPropagation();
    try { el.remove(); } catch (_) {}
    suppressClickUntil = Date.now() + 400;
    paint(null);
  }
  function onSuppress(e) {
    if (Date.now() < suppressClickUntil) { e.preventDefault(); e.stopPropagation(); }
  }
  function onKey(e) { if (e.key === 'Escape') { /* 由宿主菜单退出 */ } }

  var usePointer = ('onpointerdown' in window);
  var evMove = usePointer ? 'pointermove' : 'touchmove';
  var evDown = usePointer ? 'pointerdown' : 'touchstart';
  var opts = { capture: true, passive: false };
  document.addEventListener(evMove, onMove, { capture: true, passive: true });
  document.addEventListener(evDown, onDelete, opts);
  if (!usePointer) document.addEventListener('mousedown', onDelete, true);
  document.addEventListener('click', onSuppress, true);
  document.addEventListener('keydown', onKey, true);

  window.__mbEraserCleanup = function() {
    try {
      document.removeEventListener(evMove, onMove, { capture: true, passive: true });
      document.removeEventListener(evMove, onMove, true);
    } catch (_) {}
    try { document.removeEventListener(evDown, onDelete, opts); } catch (_) {}
    try { document.removeEventListener(evDown, onDelete, true); } catch (_) {}
    try { document.removeEventListener('mousedown', onDelete, true); } catch (_) {}
    try { document.removeEventListener('click', onSuppress, true); } catch (_) {}
    try { document.removeEventListener('keydown', onKey, true); } catch (_) {}
  };
})(${if (on) "true" else "false"});
""".trimIndent()

    /**
     * 每页注入的观察脚本：
     *  1) 选区上报：把选中的文字发给宿主，用于「查词 / 收藏选中文字」浮动条；
     *  2) 滚动上报：把滚动比例发给宿主，用于阅读进度记录；
     *  3) 点读取词：window.__mbPointRead 为 true 时，点击英文单词按桌面
     *     point-read-core.js 的规则取词并通过 MBBridge.lookupWord 上报。
     */
    val OBSERVER_SCRIPT: String = """
(function(){
  if (window.__mbObserverInstalled) return;
  window.__mbObserverInstalled = true;

  function bridgeCall(name, args) {
    try {
      if (!window.MBBridge) return;
      window.MBBridge[name].apply(window.MBBridge, args || []);
    } catch (e) {}
  }

  // ---- 选区上报 ----
  var selTimer = null;
  function reportSelection() {
    var s = '';
    try { s = String(window.getSelection ? window.getSelection().toString() : ''); } catch (e) {}
    if (s.length > 2000) s = s.slice(0, 2000);
    bridgeCall('reportSelection', [s]);
  }
  function scheduleSelection() {
    if (selTimer) clearTimeout(selTimer);
    selTimer = setTimeout(function() { selTimer = null; reportSelection(); }, 120);
  }
  document.addEventListener('selectionchange', scheduleSelection, true);
  document.addEventListener('mouseup', function() { setTimeout(reportSelection, 30); }, true);
  document.addEventListener('touchend', function() { setTimeout(reportSelection, 120); }, true);

  // ---- 滚动上报（阅读进度） ----
  var scrollTimer = null;
  window.addEventListener('scroll', function() {
    if (scrollTimer) return;
    scrollTimer = setTimeout(function() {
      scrollTimer = null;
      try {
        var d = document.documentElement || document.body;
        var vh = window.innerHeight || 1;
        var sh = Math.max(d.scrollHeight || 0, vh);
        var y = window.scrollY || d.scrollTop || 0;
        bridgeCall('reportScroll', [y, sh, vh]);
      } catch (e) {}
    }, 300);
  }, { passive: true });

  window.MB_getSelection = function() {
    try { return String(window.getSelection ? window.getSelection().toString() : ''); } catch (e) { return ''; }
  };
  window.MB_scrollToRatio = function(ratio) {
    try {
      var d = document.documentElement || document.body;
      var vh = window.innerHeight || 1;
      var max = Math.max(0, Math.max(d.scrollHeight || 0, vh) - vh);
      window.scrollTo(0, max * (Number(ratio) || 0));
    } catch (e) {}
  };

  // ---- 点读取词（与桌面 point-read-core.js 同规则） ----
  function isCjk(ch) {
    if (!ch) return false;
    var c = ch.codePointAt(0);
    return (c >= 0x2e80 && c <= 0x9fff) ||
           (c >= 0xac00 && c <= 0xd7af) ||
           (c >= 0xf900 && c <= 0xfaff);
  }
  function isLetter(ch) {
    if (!ch) return false;
    if (isCjk(ch)) return false;
    try { return /\p{L}/u.test(ch); } catch (e) { return /[A-Za-z]/.test(ch); }
  }
  function isAlnum(ch) {
    if (!ch) return false;
    try { return /[\p{L}\p{N}]/u.test(ch); } catch (e) { return /[A-Za-z0-9]/.test(ch); }
  }
  function isInnerJoiner(text, i) {
    if (i <= 0 || i >= text.length - 1) return false;
    var c = text[i];
    if (c !== '-' && c !== '\u2019' && c !== '\u2018' && c !== "'") return false;
    return isAlnum(text[i - 1]) && isAlnum(text[i + 1]);
  }
  function stripWord(text) {
    try { return String(text || '').replace(/[^\p{L}\p{N}]/gu, '').toLowerCase(); }
    catch (e) { return String(text || '').replace(/[^A-Za-z0-9]/g, '').toLowerCase(); }
  }
  function isEnglishWord(text) {
    var s = String(text == null ? '' : text);
    if (!s.trim()) return false;
    for (var i = 0; i < s.length; i++) if (isCjk(s[i])) return false;
    return stripWord(s).length > 0;
  }
  function pointReadWordRangeAt(text, offset) {
    var s = String(text == null ? '' : text);
    if (!s.length) return null;
    var off = Number(offset);
    if (!isFinite(off) || off < 0 || off >= s.length) return null;
    var idx = Math.floor(off);
    if (!isLetter(s[idx])) return null;
    var start = idx;
    while (start > 0) {
      if (isInnerJoiner(s, start - 1)) { start -= 2; continue; }
      if (!isAlnum(s[start - 1])) break;
      start--;
    }
    var end = idx + 1;
    while (end < s.length) {
      if (isInnerJoiner(s, end)) { end += 2; continue; }
      if (!isAlnum(s[end])) break;
      end++;
    }
    var word = s.slice(start, end);
    if (!word || word.length > 64 || !isEnglishWord(word)) return null;
    return { start: start, end: end };
  }
  function wordAtPoint(x, y) {
    var node = null, offset = 0;
    try {
      if (document.caretRangeFromPoint) {
        var r = document.caretRangeFromPoint(x, y);
        if (r) { node = r.startContainer; offset = r.startOffset; }
      } else if (document.caretPositionFromPoint) {
        var p = document.caretPositionFromPoint(x, y);
        if (p) { node = p.offsetNode; offset = p.offset; }
      }
    } catch (e) {}
    if (!node || node.nodeType !== 3) return null;
    var text = node.nodeValue || '';
    var range = pointReadWordRangeAt(text, offset) || (offset > 0 ? pointReadWordRangeAt(text, offset - 1) : null);
    if (!range) return null;
    return text.slice(range.start, range.end);
  }
  document.addEventListener('click', function(e) {
    if (!window.__mbPointRead) return;
    if (e.button !== 0) return;
    try {
      var sel = window.getSelection ? String(window.getSelection().toString()) : '';
      if (sel && sel.trim()) return;
    } catch (_) {}
    var t = e.target;
    if (t && t.closest && t.closest('a,button,input,textarea,select,label')) return;
    var word = wordAtPoint(e.clientX, e.clientY);
    if (word) bridgeCall('lookupWord', [word]);
  }, true);
})();
""".trimIndent()
}
