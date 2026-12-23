/* Android PDF 阅读器扩展：缩放（CSS zoom）、查找导航、标注（高亮/下划线/批注/书签）、
 * 阅读进度上报与恢复、整书文本索引提取。
 * 运行在 pdf-viewer.js 之后，通过 window.__mbPdfViewer 提供的能力工作，
 * 通过 window.MBBridge 与 Android 侧交互（PdfActivity 注入）。 */
(function () {
  if (window.__mbAndroidPdf) return;
  window.__mbAndroidPdf = true;

  const api = window.__mbPdfViewer;
  if (!api) return;
  const pagesEl = document.getElementById('mbPdfPages');
  const tbEl = document.getElementById('mbPdfToolbar');
  const tbFindInput = document.getElementById('mbTbFind');
  const bridge = window.MBBridge || null;

  function call(name, args) {
    try {
      if (!window.MBBridge || typeof window.MBBridge[name] !== 'function') return null;
      return window.MBBridge[name].apply(window.MBBridge, args || []);
    } catch (_) { return null; }
  }

  // 工具栏在手机上按钮多：允许横向滚动，并紧凑一点
  const style = document.createElement('style');
  style.textContent =
    '.tb { overflow-x: auto; overflow-y: hidden; -webkit-overflow-scrolling: touch; gap: 3px; padding: 0 6px; }' +
    '.tb > * { flex: 0 0 auto; }' +
    '.mb-anno-layer { position: absolute; left: 0; top: 0; right: 0; bottom: 0; pointer-events: none; z-index: 2; }' +
    '.mb-anno-rect { position: absolute; pointer-events: auto; border-radius: 2px; }' +
    '.mb-anno-rect.highlight { background: rgba(255, 214, 0, 0.42); }' +
    '.mb-anno-rect.underline { border-bottom: 2px solid #2f81f7; background: transparent; }' +
    '.mb-anno-rect.note { background: rgba(255, 159, 10, 0.30); border-bottom: 2px dashed #ff9f0a; }' +
    '.mb-anno-bookmark { position: absolute; right: 6px; top: 4px; padding: 2px 6px; border-radius: 4px;' +
    ' background: rgba(255, 214, 0, 0.92); color: #222; font-size: 11px; pointer-events: auto; }' +
    '#mbSelBar { position: fixed; left: 50%; bottom: 18px; transform: translateX(-50%); z-index: 9999;' +
    ' display: flex; gap: 4px; padding: 4px 6px; border-radius: 8px; background: #1f2328;' +
    ' box-shadow: 0 4px 18px rgba(0,0,0,.4); color: #fff; font: 13px sans-serif; }' +
    '#mbSelBar button { border: 0; background: rgba(255,255,255,.14); color: #fff; border-radius: 6px; padding: 6px 9px; font-size: 13px; }' +
    '#mbAnnoPanel { position: fixed; right: 0; top: 34px; bottom: 0; width: min(82vw, 340px); z-index: 9998;' +
    ' background: #161b22; color: #e6edf3; box-shadow: -4px 0 18px rgba(0,0,0,.45); display: none; flex-direction: column; }' +
    '#mbAnnoPanel.open { display: flex; }' +
    '#mbAnnoPanel .hd { display: flex; align-items: center; justify-content: space-between; padding: 8px 10px; border-bottom: 1px solid rgba(255,255,255,.12); font-size: 14px; }' +
    '#mbAnnoPanel .list { flex: 1; overflow: auto; padding: 6px; }' +
    '#mbAnnoPanel .item { padding: 8px; border-radius: 6px; background: rgba(255,255,255,.06); margin-bottom: 6px; cursor: pointer; }' +
    '#mbAnnoPanel .item .meta { font-size: 11px; color: #9da7b3; margin-bottom: 3px; }' +
    '#mbAnnoPanel .item .txt { font-size: 13px; word-break: break-word; }' +
    '#mbAnnoPanel .item .del { float: right; border: 0; background: transparent; color: #ff7b72; font-size: 12px; }' +
    '#mbAnnoNoteBox { position: fixed; left: 50%; top: 50%; transform: translate(-50%, -50%); z-index: 10000;' +
    ' width: min(86vw, 360px); background: #161b22; color: #e6edf3; border-radius: 10px; padding: 12px;' +
    ' box-shadow: 0 8px 30px rgba(0,0,0,.5); display: none; }' +
    '#mbAnnoNoteBox textarea { width: 100%; height: 100px; box-sizing: border-box; margin: 8px 0;' +
    ' background: #0d1117; color: #e6edf3; border: 1px solid #30363d; border-radius: 6px; padding: 6px; }' +
    '#mbAnnoNoteBox .row { display: flex; justify-content: flex-end; gap: 8px; }' +
    '#mbAnnoNoteBox button { padding: 5px 10px; border-radius: 6px; border: 0; }';
  document.head.appendChild(style);

  // ---------------- 缩放（CSS zoom） ----------------
  let appZoom = 100;
  function applyZoom(pct) {
    appZoom = Math.max(30, Math.min(300, Math.round(Number(pct) || 100)));
    if (pagesEl) pagesEl.style.zoom = String(appZoom / 100);
    try { api.setZoomPercent(appZoom); } catch (_) {}
    repaintAnnotations();
  }
  // 适应宽度：按页面基准宽度换算成 appZoom 百分比
  api.fitWidthPercent = async function () {
    const pageEl = document.querySelector('.page');
    if (!pageEl) return 100;
    const baseW = parseFloat(pageEl.style.width) || pageEl.offsetWidth || 600;
    const cw = document.documentElement.clientWidth || 360;
    return Math.max(30, Math.min(300, Math.round((cw - 16) / baseW * 100)));
  };

  // ---------------- 查找 ----------------
  let lastTerm = '';
  async function runFind(text, forward, restart) {
    const term = String(text || '').trim();
    if (!term) {
      api.clearFind();
      if (tbFindInput) tbFindInput.placeholder = '查找…';
      return;
    }
    const res = await api.find(term, { forward: forward !== false, restart: !!restart });
    lastTerm = term;
    if (!tbFindInput || (res && res.cancelled)) return;
    if (res && res.found) {
      const total = res.total || res.hits || 1;
      tbFindInput.placeholder = total ? ('第 ' + ((res.index || 0) + 1) + ' 处 / 共 ' + total + ' 处') : '已找到';
    } else {
      tbFindInput.placeholder = '未找到';
    }
  }
  if (tbFindInput) {
    const inp = tbFindInput;
    inp.addEventListener('keydown', function (e) {
      if (e.key === 'Enter') {
        e.preventDefault();
        e.stopImmediatePropagation();
        const term = inp.value.trim();
        if (!term) return;
        runFind(term, true, term !== lastTerm);
        inp.blur();
      }
    }, true);
  }
  if (tbEl) {
    const mkFindBtn = function (label, forward) {
      const b = document.createElement('button');
      b.className = 'tb-btn';
      b.type = 'button';
      b.textContent = label;
      b.style.width = '28px';
      b.addEventListener('click', function (e) {
        e.stopPropagation();
        const term = (tbFindInput && tbFindInput.value || '').trim();
        if (!term) { if (tbFindInput) tbFindInput.focus(); return; }
        runFind(term, forward, term !== lastTerm);
      });
      return b;
    };
    const prev = mkFindBtn('▲', false);
    const next = mkFindBtn('▼', true);
    const anchor = tbFindInput || null;
    if (anchor && anchor.parentNode) {
      anchor.parentNode.insertBefore(prev, anchor);
      anchor.parentNode.insertBefore(next, anchor.nextSibling);
    } else {
      tbEl.appendChild(prev);
      tbEl.appendChild(next);
    }
  }

  // 拦截阅读器发出的缩放/查找命令，改为阅读器内部处理
  window.addEventListener('mb-pdf-toolbar-cmd', function (e) {
    const a = e && e.detail && e.detail.args;
    if (!a) return;
    if (a.action === 'zoom') {
      e.stopImmediatePropagation();
      applyZoom(a.percent);
    } else if (a.action === 'find') {
      e.stopImmediatePropagation();
      const term = String(a.text || '').trim();
      runFind(term, true, term !== lastTerm);
    } else if (a.action === 'find_stop') {
      e.stopImmediatePropagation();
      lastTerm = '';
      api.clearFind();
      if (tbFindInput) tbFindInput.placeholder = '查找…';
    }
  }, true);

  // ---------------- 标注（高亮 / 下划线 / 批注 / 书签） ----------------
  let annotations = [];
  try {
    const raw = call('pdfGetAnnotations');
    if (raw) annotations = JSON.parse(String(raw)) || [];
    if (!Array.isArray(annotations)) annotations = [];
  } catch (_) { annotations = []; }

  function persist() {
    const json = JSON.stringify(annotations);
    call('pdfSaveAnnotations', [json]);
    try { localStorage.setItem('mb_pdf_annos', json); } catch (_) {}
  }
  function saveLocalOnly() {
    try { localStorage.setItem('mb_pdf_annos', JSON.stringify(annotations)); } catch (_) {}
  }
  if (!call('pdfGetAnnotations')) {
    try {
      const local = localStorage.getItem('mb_pdf_annos');
      if (local) annotations = JSON.parse(local) || [];
    } catch (_) {}
  }

  function pageElOf(n) {
    return document.querySelector('.page[data-page-number="' + n + '"]');
  }
  function spansForRange(spans, from, to) {
    const out = [];
    let pos = 0;
    for (let i = 0; i < spans.length; i++) {
      const sp = spans[i];
      const t = sp.textContent || '';
      const s = pos, e = pos + t.length;
      pos = e;
      if (e <= from) continue;
      if (s >= to) break;
      out.push({ span: sp, start: Math.max(0, from - s), end: Math.min(t.length, to - s) });
    }
    return out;
  }
  function layerText(layer) {
    const spans = layer.querySelectorAll('span');
    let text = '';
    for (let i = 0; i < spans.length; i++) text += (spans[i].textContent || '');
    return { text: text, spans: spans };
  }
  function findOccurrence(text, needle, offset, prefix, suffix) {
    let best = -1, bestScore = -1e9;
    if (!needle) return -1;
    const lower = text.toLowerCase();
    const nd = needle.toLowerCase();
    let from = 0;
    for (;;) {
      const at = lower.indexOf(nd, from);
      if (at < 0) break;
      let score = 0;
      if (offset != null) score -= Math.abs(at - offset) * 0.001;
      if (prefix) {
        const p = text.slice(Math.max(0, at - prefix.length), at);
        score += p === prefix ? 100 : (prefix.endsWith(p) ? 10 : 0);
      }
      if (suffix) {
        const s = text.slice(at + needle.length, at + needle.length + suffix.length);
        score += s === suffix ? 100 : (suffix.startsWith(s) ? 10 : 0);
      }
      if (score > bestScore) { bestScore = score; best = at; }
      from = at + Math.max(1, nd.length);
    }
    return best;
  }
  function ensureLayer(pageEl) {
    let layer = pageEl.querySelector('.mb-anno-layer');
    if (!layer) {
      layer = document.createElement('div');
      layer.className = 'mb-anno-layer';
      pageEl.appendChild(layer);
    }
    return layer;
  }
  function renderOne(anno) {
    const pageEl = pageElOf(anno.page);
    if (!pageEl) return;
    const layer = ensureLayer(pageEl);
    if (anno.type === 'bookmark') {
      const badge = document.createElement('div');
      badge.className = 'mb-anno-bookmark';
      badge.textContent = '书签' + (anno.note ? ' · ' + anno.note : '');
      badge.title = '点击删除书签';
      badge.addEventListener('click', function (ev) {
        ev.stopPropagation();
        annotations = annotations.filter(function (a) { return a.id !== anno.id; });
        persist();
        repaintAnnotations();
      });
      layer.appendChild(badge);
      return;
    }
    const tl = pageEl.querySelector('.textLayer');
    if (!tl) return;
    const info = layerText(tl);
    if (!info.text) return;
    const at = findOccurrence(info.text, anno.text, anno.offset, anno.prefix, anno.suffix);
    if (at < 0) return;
    const parts = spansForRange(info.spans, at, at + anno.text.length);
    const pageRect = pageEl.getBoundingClientRect();
    const scale = pageEl.offsetWidth ? pageRect.width / pageEl.offsetWidth : 1;
    parts.forEach(function (part) {
      const node = part.span.firstChild;
      if (!node || node.nodeType !== 3) return;
      const len = (node.nodeValue || '').length;
      const s = Math.max(0, Math.min(len, part.start));
      const e = Math.max(s + 1, Math.min(len, part.end));
      try {
        const range = document.createRange();
        range.setStart(node, s);
        range.setEnd(node, e);
        const rects = range.getClientRects();
        for (let i = 0; i < rects.length; i++) {
          const r = rects[i];
          if (r.width <= 0 || r.height <= 0) continue;
          const box = document.createElement('div');
          box.className = 'mb-anno-rect ' + anno.type;
          box.style.left = ((r.left - pageRect.left) / scale) + 'px';
          box.style.top = ((r.top - pageRect.top) / scale) + 'px';
          box.style.width = (r.width / scale) + 'px';
          box.style.height = (r.height / scale) + 'px';
          if (anno.type === 'note') {
            box.title = anno.note || '';
            box.addEventListener('click', function (ev) {
              ev.stopPropagation();
              showNoteAnno(anno);
            });
          }
          layer.appendChild(box);
        }
      } catch (_) {}
    });
  }
  function repaintAnnotations() {
    document.querySelectorAll('.mb-anno-layer').forEach(function (l) {
      while (l.firstChild) l.removeChild(l.firstChild);
    });
    for (let i = 0; i < annotations.length; i++) renderOne(annotations[i]);
  }
  function scheduleRepaint() {
    clearTimeout(scheduleRepaint._t);
    scheduleRepaint._t = setTimeout(repaintAnnotations, 80);
  }
  // 文本层是懒加载的，新页面文本层建好后也要把标注画上
  window.addEventListener('scroll', function () { scheduleRepaint(); }, { passive: true });

  // ---- 选区浮条 ----
  let pendingSel = null;
  let selBar = null;
  function hideSelBar() {
    if (selBar) selBar.style.display = 'none';
    pendingSel = null;
  }
  function ensureSelBar() {
    if (selBar) return selBar;
    selBar = document.createElement('div');
    selBar.id = 'mbSelBar';
    selBar.style.display = 'none';
    function addBtn(label, fn) {
      const b = document.createElement('button');
      b.textContent = label;
      b.addEventListener('click', function (e) {
        e.preventDefault();
        e.stopPropagation();
        fn();
      });
      selBar.appendChild(b);
    }
    addBtn('高亮', function () { addSelAnno('highlight'); });
    addBtn('下划线', function () { addSelAnno('underline'); });
    addBtn('批注', function () { addNoteForSelection(); });
    addBtn('书签', function () { addBookmarkForSelection(); });
    addBtn('✕', hideSelBar);
    document.body.appendChild(selBar);
    return selBar;
  }
  function offsetInLayer(layer, range) {
    const spans = layer.querySelectorAll('span');
    let pos = 0;
    for (let i = 0; i < spans.length; i++) {
      const sp = spans[i];
      if (sp.contains(range.startContainer)) {
        try {
          const r = document.createRange();
          r.setStart(sp, 0);
          r.setEnd(range.startContainer, range.startOffset);
          return pos + r.toString().length;
        } catch (_) { return pos; }
      }
      pos += (sp.textContent || '').length;
    }
    return 0;
  }
  function captureSelection() {
    try {
      const sel = window.getSelection ? window.getSelection() : null;
      if (!sel || sel.isCollapsed || !sel.rangeCount) { hideSelBar(); return; }
      const text = String(sel.toString() || '').trim();
      if (!text) { hideSelBar(); return; }
      const range = sel.getRangeAt(0);
      let node = range.startContainer;
      const pageEl = (node.nodeType === 3 ? node.parentElement : node) &&
        (node.nodeType === 3 ? node.parentElement : node).closest('.page');
      if (!pageEl) { hideSelBar(); return; }
      const page = Number(pageEl.dataset.pageNumber) || 1;
      const layer = pageEl.querySelector('.textLayer');
      if (!layer) { hideSelBar(); return; }
      const info = layerText(layer);
      const offset = offsetInLayer(layer, range);
      const prefix = info.text.slice(Math.max(0, offset - 20), offset);
      const suffix = info.text.slice(offset + text.length, offset + text.length + 20);
      pendingSel = { text: text, page: page, offset: offset, prefix: prefix, suffix: suffix };
      const bar = ensureSelBar();
      bar.style.display = 'flex';
    } catch (_) { hideSelBar(); }
  }
  function onSelTick() {
    clearTimeout(onSelTick._t);
    onSelTick._t = setTimeout(captureSelection, 150);
  }
  document.addEventListener('selectionchange', onSelTick, true);
  document.addEventListener('mouseup', onSelTick, true);
  document.addEventListener('touchend', onSelTick, true);

  function addAnno(anno) {
    anno.id = 'a_' + Date.now() + '_' + Math.floor(Math.random() * 1e6);
    anno.createdAt = new Date().toISOString();
    annotations.push(anno);
    persist();
    repaintAnnotations();
  }
  function addSelAnno(type) {
    if (!pendingSel) return;
    addAnno({
      type: type,
      page: pendingSel.page,
      text: pendingSel.text,
      offset: pendingSel.offset,
      prefix: pendingSel.prefix,
      suffix: pendingSel.suffix,
      note: ''
    });
    hideSelBar();
    try { window.getSelection().removeAllRanges(); } catch (_) {}
  }
  function addBookmarkForSelection() {
    const page = pendingSel ? pendingSel.page : (api.getCurrentPage ? api.getCurrentPage() : 1);
    addAnno({ type: 'bookmark', page: page, text: '', note: '' });
    hideSelBar();
  }
  function showNoteAnno(anno) {
    const box = ensureNoteBox();
    const ta = box.querySelector('textarea');
    ta.value = anno.note || '';
    box.style.display = 'block';
    box._target = anno;
  }
  function ensureNoteBox() {
    if (document.getElementById('mbAnnoNoteBox')) return document.getElementById('mbAnnoNoteBox');
    const box = document.createElement('div');
    box.id = 'mbAnnoNoteBox';
    box.innerHTML = '<div style="font-size:14px">添加批注</div><textarea placeholder="输入批注内容…"></textarea>' +
      '<div class="row"><button id="mbNoteCancel">取消</button><button id="mbNoteOk" style="background:#2f81f7;color:#fff">保存</button></div>';
    document.body.appendChild(box);
    box.querySelector('#mbNoteCancel').addEventListener('click', function () { box.style.display = 'none'; });
    box.querySelector('#mbNoteOk').addEventListener('click', function () {
      const text = box.querySelector('textarea').value.trim();
      box.style.display = 'none';
      if (box._target) {
        box._target.note = text;
        persist();
        repaintAnnotations();
        box._target = null;
      } else if (pendingSel && text) {
        addAnno({
          type: 'note', page: pendingSel.page, text: pendingSel.text,
          offset: pendingSel.offset, prefix: pendingSel.prefix, suffix: pendingSel.suffix, note: text
        });
        hideSelBar();
      }
    });
    return box;
  }
  function addNoteForSelection() {
    if (!pendingSel) return;
    const box = ensureNoteBox();
    box._target = null;
    const ta = box.querySelector('textarea');
    ta.value = '';
    box.style.display = 'block';
    ta.focus();
  }

  // ---- 标注面板 ----
  let annoPanel = null;
  function ensureAnnoPanel() {
    if (annoPanel) return annoPanel;
    annoPanel = document.createElement('div');
    annoPanel.id = 'mbAnnoPanel';
    annoPanel.innerHTML = '<div class="hd"><span>标注列表</span><button id="mbAnnoClose" style="border:0;background:transparent;color:#e6edf3">✕</button></div><div class="list"></div>';
    document.body.appendChild(annoPanel);
    annoPanel.querySelector('#mbAnnoClose').addEventListener('click', function () {
      annoPanel.classList.remove('open');
    });
    return annoPanel;
  }
  function openAnnoPanel() {
    const panel = ensureAnnoPanel();
    const list = panel.querySelector('.list');
    list.innerHTML = '';
    if (!annotations.length) {
      const empty = document.createElement('div');
      empty.style.cssText = 'padding:12px;color:#9da7b3;font-size:13px';
      empty.textContent = '还没有标注。选中文字后可添加高亮、下划线、批注或书签。';
      list.appendChild(empty);
    }
    annotations.slice().sort(function (a, b) { return (a.page || 1) - (b.page || 1); }).forEach(function (a) {
      const item = document.createElement('div');
      item.className = 'item';
      const meta = document.createElement('div');
      meta.className = 'meta';
      const labels = { highlight: '高亮', underline: '下划线', note: '批注', bookmark: '书签' };
      meta.textContent = '第 ' + (a.page || 1) + ' 页 · ' + (labels[a.type] || a.type);
      const del = document.createElement('button');
      del.className = 'del';
      del.textContent = '删除';
      del.addEventListener('click', function (e) {
        e.stopPropagation();
        annotations = annotations.filter(function (x) { return x.id !== a.id; });
        persist();
        repaintAnnotations();
        openAnnoPanel();
      });
      meta.appendChild(del);
      const txt = document.createElement('div');
      txt.className = 'txt';
      txt.textContent = (a.text || '') + (a.note ? ('\n批注：' + a.note) : '');
      item.appendChild(meta);
      item.appendChild(txt);
      item.addEventListener('click', function () {
        api.goToPage(a.page || 1);
        panel.classList.remove('open');
      });
      list.appendChild(item);
    });
    panel.classList.add('open');
  }
  if (tbEl) {
    const b = document.createElement('button');
    b.className = 'tb-btn';
    b.type = 'button';
    b.textContent = '标注';
    b.style.cssText = 'width:auto;padding:0 6px;font-size:12px';
    b.addEventListener('click', openAnnoPanel);
    tbEl.appendChild(b);
  }

  // ---------------- 阅读进度 ----------------
  let progressTimer = null;
  function reportProgress() {
    const d = document.documentElement;
    const ratio = d.scrollHeight > 0 ? window.scrollY / Math.max(1, d.scrollHeight - window.innerHeight) : 0;
    const page = api.getCurrentPage ? api.getCurrentPage() : 1;
    call('pdfReportProgress', [Math.max(0, Math.min(1, ratio)), page]);
  }
  window.addEventListener('scroll', function () {
    if (progressTimer) return;
    progressTimer = setTimeout(function () { progressTimer = null; reportProgress(); }, 500);
  }, { passive: true });

  // ---------------- 整书文本索引 ----------------
  async function extractIndex() {
    if (call('pdfHasIndex')) return;
    let doc = null;
    try { doc = api.getDocument ? api.getDocument() : null; } catch (_) {}
    if (!doc) return;
    const total = doc.numPages || 0;
    if (!total) return;
    for (let n = 1; n <= total; n++) {
      let text = '';
      try {
        const page = await doc.getPage(n);
        const content = await page.getTextContent();
        const items = content.items || [];
        let buf = '';
        for (let i = 0; i < items.length; i++) {
          buf += (items[i].str || '');
          if (items[i].hasEOL) buf += '\n';
        }
        text = buf;
      } catch (_) { text = ''; }
      call('pdfIndexPage', [n, text, total]);
      // 每页让出事件循环，保证阅读/滚动流畅
      await new Promise(function (r) { setTimeout(r, 0); });
    }
    // 目录（outline）
    let outline = [];
    try {
      const raw = await doc.getOutline();
      async function destPage(dest) {
        if (!dest) return 0;
        let d = dest;
        try { if (typeof d === 'string') d = await doc.getDestination(d); } catch (_) { return 0; }
        if (!Array.isArray(d) || !d.length) return 0;
        const first = d[0];
        try {
          if (typeof first === 'number') return first + 1;
          if (first && typeof first === 'object' && doc.getPageIndex) {
            const idx = await doc.getPageIndex(first);
            return Number.isFinite(idx) && idx >= 0 ? idx + 1 : 0;
          }
        } catch (_) {}
        return 0;
      }
      async function walk(nodes, depth) {
        if (!Array.isArray(nodes) || outline.length > 500) return;
        for (let i = 0; i < nodes.length; i++) {
          const n = nodes[i];
          if (!n || typeof n !== 'object') continue;
          const title = String(n.title || '').replace(/\s+/g, ' ').trim().slice(0, 200);
          const page = n.dest ? await destPage(n.dest) : 0;
          if (title && page) outline.push({ title: title, page: page, depth: depth });
          if (n.items && n.items.length) await walk(n.items, depth + 1);
        }
      }
      await walk(Array.isArray(raw) ? raw : [], 0);
    } catch (_) {}
    call('pdfIndexDone', [total, JSON.stringify(outline)]);
  }

  // ---------------- 启动后：恢复进度 + 触发索引 ----------------
  let booted = false;
  function onReady() {
    if (booted) return;
    booted = true;
    let prog = null;
    try {
      const raw = call('pdfGetProgress');
      if (raw) prog = JSON.parse(String(raw));
    } catch (_) {}
    if (prog && prog.page > 1) {
      setTimeout(function () { api.goToPage(prog.page); }, 80);
    } else if (prog && prog.ratio > 0.005) {
      setTimeout(function () {
        const d = document.documentElement;
        window.scrollTo(0, Math.max(0, (d.scrollHeight - window.innerHeight) * prog.ratio));
      }, 120);
    }
    setTimeout(function () { repaintAnnotations(); }, 500);
    setTimeout(function () { repaintAnnotations(); }, 2000);
    setTimeout(function () { repaintAnnotations(); }, 5000);
    window.addEventListener('mb-pdf-text-ready', function () { repaintAnnotations(); });
    try {
      const mo = new MutationObserver(function () { scheduleRepaint(); });
      mo.observe(document.getElementById('mbPdfPages') || document.body, { childList: true, subtree: true });
    } catch (_) {}
    setTimeout(function () { extractIndex(); }, 1000);
  }
  window.addEventListener('mb-pdf-toolbar-ready', onReady);
  // 兜底：若事件已错过，轮询 state.total
  let polls = 0;
  const poll = setInterval(function () {
    polls++;
    try {
      const st = api.getState ? api.getState() : null;
      if (st && st.total > 0) { clearInterval(poll); onReady(); }
    } catch (_) {}
    if (polls > 600) clearInterval(poll);
  }, 100);
})();
