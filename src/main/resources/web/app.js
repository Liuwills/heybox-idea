/* HeyBox Forum for IntelliJ IDEA — 工具窗口前端逻辑（内联进 JCEF 页面） */
(function () {
  'use strict';

  // ───────────────────────────── 基础工具 ─────────────────────────────

  function $(sel, root) { return (root || document).querySelector(sel); }
  function $$(sel, root) { return Array.prototype.slice.call((root || document).querySelectorAll(sel)); }

  function esc(value) {
    if (value === null || value === undefined) return '';
    return String(value).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;').replace(/'/g, '&#039;');
  }

  function num(value) {
    var n = Number(value);
    return isFinite(n) ? n : 0;
  }

  function isHttpUrl(value) {
    return typeof value === 'string' && /^https?:\/\//i.test(value);
  }

  function isImageUrl(value) {
    return typeof value === 'string' && /^(https?:\/\/|data:image\/(?:png|jpe?g|gif|webp);)/i.test(value);
  }

  function postUrl(linkId) {
    return 'https://www.xiaoheihe.cn/app/bbs/link/' + linkId;
  }

  function formatTs(ts) {
    var value = Number(ts);
    if (!value || !isFinite(value)) return '';
    if (value > 1e12) value = Math.floor(value / 1000);
    var nowSec = Math.floor(Date.now() / 1000);
    var diff = nowSec - value;
    if (diff < 60) return '刚刚';
    if (diff < 3600) return Math.floor(diff / 60) + '分钟前';
    if (diff < 86400) return Math.floor(diff / 3600) + '小时前';
    var now = new Date();
    var date = new Date(value * 1000);
    var dayDiff = Math.floor(diff / 86400);
    if (dayDiff < 7) return dayDiff + '天前';
    if (dayDiff < 30) return Math.floor(dayDiff / 7) + '周前';
    var monthDiff = (now.getFullYear() - date.getFullYear()) * 12 + (now.getMonth() - date.getMonth());
    if (monthDiff < 12) return Math.max(1, monthDiff) + '个月前';
    return date.getFullYear() + '年' + (date.getMonth() + 1) + '月' + date.getDate() + '日';
  }

  function formatHistoryTime(ms) {
    var value = Number(ms);
    if (!value) return '';
    try {
      return new Date(value).toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' });
    } catch (e) {
      return '';
    }
  }

  function imageKey(url) {
    try {
      var u = new URL(url, 'https://x.invalid/');
      var path = u.pathname || '';
      return path.substring(path.lastIndexOf('/') + 1).toLowerCase();
    } catch (e) {
      var s = String(url).split('?')[0];
      return s.substring(s.lastIndexOf('/') + 1).toLowerCase();
    }
  }

  function collapseWs(text) {
    return String(text || '').replace(/\s+/g, ' ').trim();
  }

  // ───────────────────────────── 状态 ─────────────────────────────

  function defaultSearch() { return { active: false, query: '', input: '', items: [], offset: 0, hasMore: true, loading: false, error: '', done: false }; }
  function defaultFeed() { return { posts: [], offset: 0, hasMore: true, loading: false, error: '', loaded: false }; }
  function defaultTopics() { return { list: [], loading: false, error: '', loaded: false }; }
  function defaultFavourites() { return { posts: [], offset: 0, hasMore: true, loaded: false, loading: false, error: '' }; }
  function defaultDetail(linkId) {
    return {
      linkId: linkId || '', post: null, commentNote: '', foldedTips: '', readPosition: 0,
      loading: false, error: '', errorKind: '', favState: 'unknown', favBusy: false,
      revealed: new Set(), repliesDone: new Set(), loadingReplies: {}, loadingMore: false
    };
  }
  function defaultLogin(manual) {
    return { phase: 'loading', qrDataUrl: '', message: '正在生成二维码…', remaining: 0, nickname: '', manual: !!manual, cookieInput: '', error: '', busy: false, done: false, state: '' };
  }
  function defaultViewer() {
    return { open: false, list: [], index: 0, shown: false, originalUrl: '', originalLoading: false, status: '' };
  }

  var state = {
    ready: false,
    settings: { showImages: false, stealthMode: false, minimalMode: false, theme: 'auto', notifyEnabled: true, proxy: '', webVersion: '' },
    loggedIn: false,
    version: '',
    ideTheme: (document.documentElement.getAttribute('data-theme') === 'light' ? 'light' : 'dark'),
    history: [],
    lastPostId: 0,
    unread: 0,
    mode: 'recommend',
    view: 'list',
    search: defaultSearch(),
    feed: defaultFeed(),
    topics: defaultTopics(),
    topicView: null,
    favourites: defaultFavourites(),
    messages: { section: 'comment', pages: {} },
    detail: defaultDetail(''),
    nav: { entries: [], index: -1 },
    menuOpen: false,
    menuView: 'main',
    urlInput: '',
    overlay: null,
    login: defaultLogin(false),
    viewer: defaultViewer(),
    readingSettingsOpen: false,
    imgScale: 30,
    scrollCache: {},
    toast: ''
  };

  // ───────────────────────────── 桥接 ─────────────────────────────

  var seq = 0;
  var pending = new Map();

  function invoke(action, payload) {
    return new Promise(function (resolve, reject) {
      var id = ++seq;
      pending.set(id, { resolve: resolve, reject: reject });
      try {
        if (typeof window.__heyboxSend !== 'function') throw new Error('插件桥接尚未就绪，请稍后重试');
        window.__heyboxSend(JSON.stringify({ id: id, action: action, payload: payload || {} }));
      } catch (e) {
        pending.delete(id);
        reject(e);
      }
    });
  }

  function handleIncoming(raw) {
    var msg;
    try { msg = JSON.parse(raw); } catch (e) { return; }
    if (!msg || typeof msg !== 'object') return;
    if (msg.type) { handleEvent(msg); return; }
    if (msg.id === undefined || msg.id === null) return;
    var entry = pending.get(msg.id);
    if (!entry) return;
    pending.delete(msg.id);
    if (msg.ok) {
      entry.resolve(msg.data);
    } else {
      var err = new Error(msg.error || '请求失败');
      err.kind = msg.kind || 'api';
      entry.reject(err);
    }
  }

  function handleEvent(msg) {
    if (msg.type === 'settings') {
      applyInit(msg.data);
      render();
      return;
    }
    if (msg.type === 'navigate') {
      var target = msg.target || '';
      if (target === 'messages') {
        state.menuOpen = false; state.menuView = 'main'; state.readingSettingsOpen = false;
        state.view = 'list'; state.search.active = false; state.topicView = null; state.mode = 'messages';
        render();
        loadMode('messages', false);
      }
    }
  }

  function applyInit(data) {
    if (!data) return;
    if (data.settings) {
      var prevShow = !!state.settings.showImages;
      state.settings = Object.assign({}, state.settings, data.settings);
      if (prevShow !== !!state.settings.showImages && state.viewer.open) {
        state.viewer.shown = !!state.settings.showImages;
        state.viewer.status = '';
      }
    }
    state.loggedIn = !!data.loggedIn;
    if (typeof data.version === 'string') state.version = data.version;
    state.unread = num(data.unread);
    state.lastPostId = num(data.lastPostId);
    if (Array.isArray(data.history)) state.history = data.history;
  }

  // ───────────────────────────── 提示条 ─────────────────────────────

  var toastTimer = 0;
  function setToast(message, ms) {
    state.toast = message || '';
    renderToast();
    clearTimeout(toastTimer);
    if (message) {
      toastTimer = setTimeout(function () {
        if (state.toast === message) { state.toast = ''; renderToast(); }
      }, ms || 1900);
    }
  }
  function renderToast() {
    var root = document.getElementById('toastRoot');
    if (root) root.innerHTML = state.toast ? '<div class="toast">' + esc(state.toast) + '</div>' : '';
  }

  // ───────────────────────────── 富文本 / 内容渲染（移植自 htmlRenderer.ts + sanitizeRichText.ts） ─────────────────────────────

  var CONTENT_TAGS = { p: 1, br: 1, div: 1, span: 1, strong: 1, b: 1, em: 1, i: 1, u: 1, ol: 1, ul: 1, li: 1, blockquote: 1, img: 1, a: 1 };
  var DISCARD_TAGS = { script: 1, style: 1, iframe: 1, object: 1, embed: 1, form: 1, template: 1 };

  function sanitizeRichText(value, embeddedImageKeys, imageRenderer) {
    if (typeof value !== 'string' || !value) return '';
    var doc;
    try { doc = new DOMParser().parseFromString(value, 'text/html'); } catch (e) { return ''; }
    var body = doc && doc.body ? doc.body : doc.documentElement;
    if (!body) return '';
    return renderSanitizedNodes(body.childNodes, embeddedImageKeys, imageRenderer);
  }

  function renderSanitizedNodes(nodes, embeddedImageKeys, imageRenderer) {
    var out = '';
    var list = Array.prototype.slice.call(nodes || []);
    for (var i = 0; i < list.length; i++) {
      var node = list[i];
      if (node.nodeType === 3) { out += esc(node.nodeValue || ''); continue; }
      if (node.nodeType !== 1) continue;
      var tag = String(node.tagName || '').toLowerCase();
      if (DISCARD_TAGS[tag]) continue;
      if (!CONTENT_TAGS[tag]) { out += renderSanitizedNodes(node.childNodes, embeddedImageKeys, imageRenderer); continue; }
      if (tag === 'br') { out += '<br>'; continue; }
      if (tag === 'img') {
        var src = node.getAttribute('data-original') || node.getAttribute('data-src') || node.getAttribute('src') || '';
        if (!isImageUrl(src)) continue;
        var key = imageKey(src);
        if (key) embeddedImageKeys.add(key);
        out += imageRenderer(src, node.getAttribute('alt') || '帖子图片');
        continue;
      }
      if (tag === 'a') {
        var href = node.getAttribute('href') || '';
        var inner = renderSanitizedNodes(node.childNodes, embeddedImageKeys, imageRenderer);
        out += isHttpUrl(href)
          ? '<a href="' + esc(href) + '" rel="noopener noreferrer" data-action="open-link">' + inner + '</a>'
          : inner;
        continue;
      }
      out += '<' + tag + '>' + renderSanitizedNodes(node.childNodes, embeddedImageKeys, imageRenderer) + '</' + tag + '>';
    }
    return out;
  }

  function unsupportedBlock(type) {
    if (type === 'video') {
      return '<p class="unsupported">此视频暂不支持在插件中展示。<button type="button" class="link-btn" data-action="openInBrowser">打开原帖</button></p>';
    }
    if (type === 'vote' || type === 'poll') {
      return '<p class="unsupported">此互动内容暂不支持在插件中展示。<button type="button" class="link-btn" data-action="openInBrowser">打开原帖</button></p>';
    }
    return '<p class="unsupported">暂不支持的内容类型：' + esc(type) + '。<button type="button" class="link-btn" data-action="openInBrowser">打开原帖</button></p>';
  }

  function renderContent(text) {
    if (!text) return '';
    var blocks = null;
    try {
      var parsed = JSON.parse(text);
      if (Array.isArray(parsed)) blocks = parsed;
    } catch (e) { blocks = null; }
    if (!blocks) return '<p>' + esc(text) + '</p>';

    var embeddedImageKeys = new Set();
    var renderedHtml = {};
    blocks.forEach(function (b, index) {
      if (b && typeof b === 'object' && String(b.type || '').toLowerCase() === 'html') {
        renderedHtml[index] = sanitizeRichText(b.html || b.text || b.content || '', embeddedImageKeys, function (src, alt) {
          return imageWidget(src, alt);
        });
      }
    });

    return blocks.map(function (b, index) {
      if (!b || typeof b !== 'object') return '';
      var type = String(b.type || '').toLowerCase();
      var url = b.url || (typeof b.content === 'string' && /^https?:\/\//i.test(b.content) ? b.content : '');
      if (['img', 'image', 'picture', 'pic'].indexOf(type) >= 0 && url) {
        return embeddedImageKeys.has(imageKey(url)) ? '' : imageWidget(url, '帖子图片');
      }
      if ((type === 'text' || type === 'txt') && (b.text || b.content)) return '<p>' + esc(b.text || b.content) + '</p>';
      if (type === 'html') return renderedHtml[index] || '';
      if (['video', 'vote', 'poll'].indexOf(type) >= 0) return unsupportedBlock(type);
      if (type) return unsupportedBlock(type);
      return '';
    }).join('');
  }

  // ───────────────────────────── 图片：占位 / 显示 / 隐藏 ─────────────────────────────

  /**
   * 图片槽位。
   * - 当 settings.showImages 为 false（默认）且该图片未被点击展开时：只输出占位条，不创建 <img>，不发起图片请求。
   * - 点击占位条 → 显示图片；点击图片 → 隐藏图片回到占位条。
   * - 当 settings.showImages 为 true 时：直接显示图片，点击图片打开预览（与原版一致）。
   */
  function imageWidget(src, alt) {
    if (!isImageUrl(src)) return '';
    var shown = !!state.settings.showImages || (state.detail && state.detail.revealed && state.detail.revealed.has(src));
    return '<div class="img-slot ' + (shown ? 'is-shown' : 'is-hidden') + '" data-src="' + esc(src) + '" data-alt="' + esc(alt || '帖子图片') + '">'
      + imageSlotInner(src, alt, shown) + '</div>';
  }

  function imageSlotInner(src, alt, shown) {
    if (!src) return '';
    if (shown) {
      var title = state.settings.showImages ? '点击打开图片预览' : '点击隐藏图片';
      return '<img class="post-img" src="' + esc(src) + '" alt="' + esc(alt || '帖子图片') + '" loading="lazy" data-action="image-click" title="' + esc(title) + '">'
        + '<button type="button" class="img-preview-btn" data-action="preview-image" title="打开图片预览">🔍 预览</button>';
    }
    return '<button type="button" class="img-placeholder" data-action="toggle-image" title="点击显示图片">'
      + '<span class="ph-icon">🖼</span><span class="ph-text">图片已隐藏 · 点击显示</span></button>'
      + '<button type="button" class="img-preview-link" data-action="preview-image" title="在预览中查看（预览同样默认隐藏图片）">预览</button>';
  }

  function setSlot(slot, shown) {
    var src = slot.getAttribute('data-src') || '';
    var alt = slot.getAttribute('data-alt') || '帖子图片';
    if (!src) return;
    slot.classList.toggle('is-shown', shown);
    slot.classList.toggle('is-hidden', !shown);
    slot.innerHTML = imageSlotInner(src, alt, shown);
  }

  function showImageSlot(slot) {
    var src = slot.getAttribute('data-src') || '';
    if (!src) return;
    if (state.detail && state.detail.revealed) state.detail.revealed.add(src);
    setSlot(slot, true);
    var img = slot.querySelector('img');
    if (img) { img.setAttribute('tabindex', '-1'); try { img.focus(); } catch (e) { /* ignore */ } }
  }

  function hideImageSlot(slot) {
    var src = slot.getAttribute('data-src') || '';
    if (state.detail && state.detail.revealed) state.detail.revealed.delete(src);
    setSlot(slot, false);
    var btn = slot.querySelector('[data-action="toggle-image"]');
    if (btn) { try { btn.focus(); } catch (e) { /* ignore */ } }
  }

  function openViewerForSlot(slot) {
    var slots = $$('#app .img-slot');
    var index = slots.indexOf(slot);
    openViewer(index >= 0 ? index : 0);
  }

  // ───────────────────────────── 图片预览（查看器） ─────────────────────────────

  function openViewer(index) {
    var slots = $$('#app .img-slot');
    var list = [];
    slots.forEach(function (slot) {
      var src = slot.getAttribute('data-src') || '';
      if (src) list.push({ src: src, alt: slot.getAttribute('data-alt') || '帖子图片' });
    });
    if (!list.length) return;
    index = Math.max(0, Math.min(list.length - 1, index));
    state.viewer = {
      open: true, list: list, index: index, shown: !!state.settings.showImages,
      originalUrl: '', originalLoading: false, status: ''
    };
    renderViewer();
    var closeBtn = $('#viewerRoot [data-action="viewer-close"]');
    if (closeBtn) { try { closeBtn.focus(); } catch (e) { /* ignore */ } }
  }

  function closeViewer() {
    if (!state.viewer.open) return;
    state.viewer = defaultViewer();
    renderViewer();
  }

  function viewerStep(delta) {
    var v = state.viewer;
    if (!v.open || !v.list.length) return;
    v.index = (v.index + delta + v.list.length) % v.list.length;
    v.originalUrl = ''; v.originalLoading = false; v.status = '';
    renderViewer();
  }

  function renderViewer() {
    var root = document.getElementById('viewerRoot');
    if (!root) return;
    var v = state.viewer;
    if (!v.open) { root.innerHTML = ''; return; }
    var item = v.list[v.index] || { src: '', alt: '帖子图片' };
    var url = v.originalUrl || item.src;
    var baseStatus = (v.index + 1) + ' / ' + v.list.length + ' · ' + (v.originalUrl ? '已加载原图' : '当前为展示图');
    var status = v.status || baseStatus;
    var stage;
    if (v.shown) {
      stage = '<img id="viewerImage" class="viewer-img" src="' + esc(url) + '" alt="' + esc(item.alt || '帖子图片') + '" data-action="viewer-image" title="点击隐藏图片">';
    } else {
      var sub = v.originalUrl ? '已加载原图，点击后显示原图' : '点击显示图片，再次点击图片隐藏';
      stage = '<button type="button" class="viewer-placeholder" data-action="viewer-toggle" title="点击显示图片">'
        + '<span class="vp-icon">🖼</span><span>预览已隐藏图片 · 点击显示</span><span class="vp-sub">' + sub + '</span></button>';
    }
    root.innerHTML = '<section class="image-viewer" role="dialog" aria-label="图片预览">'
      + '<div class="image-toolbar">'
      + '<button class="tool-btn" data-action="viewer-close" title="关闭 (Esc)">关闭</button>'
      + '<button class="tool-btn" data-action="viewer-prev" title="上一张 (←)"' + (v.list.length <= 1 ? ' disabled' : '') + '>上一张</button>'
      + '<button class="tool-btn" data-action="viewer-next" title="下一张 (→)"' + (v.list.length <= 1 ? ' disabled' : '') + '>下一张</button>'
      + '<button class="tool-btn" data-action="viewer-original"' + (v.originalLoading ? ' disabled' : '') + '>' + (v.originalLoading ? '正在加载…' : (v.originalUrl ? '重新加载原图' : '加载原图')) + '</button>'
      + '<span class="viewer-status" id="viewerStatus">' + esc(status) + '</span>'
      + '</div><div class="image-stage" id="viewerStage">' + stage + '</div></section>';
  }

  function viewerLoadOriginal() {
    var v = state.viewer;
    if (!v.open || v.originalLoading) return;
    var item = v.list[v.index];
    if (!item) return;
    v.originalLoading = true; v.status = '正在请求原图…';
    renderViewer();
    invoke('originalImage', { url: item.src }).then(function (res) {
      if (!state.viewer.open) return;
      state.viewer.originalUrl = (res && res.url) || '';
      state.viewer.originalLoading = false;
      state.viewer.status = state.viewer.originalUrl ? '已加载原图' : '';
      renderViewer();
    }).catch(function (e) {
      if (!state.viewer.open) return;
      state.viewer.originalLoading = false;
      state.viewer.status = '原图加载失败：' + (e.message || '未知错误');
      renderViewer();
    });
  }

  // ───────────────────────────── 渲染：通用片段 ─────────────────────────────

  function effectiveTheme() {
    var theme = state.settings.theme;
    if (theme !== 'dark' && theme !== 'light') theme = state.ideTheme === 'light' ? 'light' : 'dark';
    return theme;
  }

  function applyDocumentTheme() {
    var theme = effectiveTheme();
    document.documentElement.setAttribute('data-theme', theme);
    document.body.classList.toggle('stealth', !!state.settings.stealthMode);
    document.body.classList.toggle('minimal', !!state.settings.minimalMode);
    document.documentElement.style.setProperty('--img-scale', String(state.imgScale / 100));
  }

  function loadingState(text) { return '<div class="loading-state"><span class="spinner"></span><span>' + esc(text) + '</span></div>'; }
  function loadingInline(text) { return '<div class="loading-inline"><span class="spinner small"></span><span>' + esc(text) + '</span></div>'; }
  function errorState(text, retryAction, retryLabel) {
    return '<div class="error-state"><div>' + esc(text) + '</div><button class="btn" data-action="' + esc(retryAction) + '">' + esc(retryLabel || '重试') + '</button></div>';
  }
  function emptyState(icon, title, sub) {
    return '<div class="empty-state"><div class="es-icon">' + icon + '</div><div class="es-title">' + esc(title) + '</div>'
      + (sub ? '<div class="es-sub">' + esc(sub) + '</div>' : '') + '</div>';
  }
  function loadMoreRow(action, label) {
    return '<div class="load-more-row"><button class="btn" data-action="' + esc(action) + '">' + esc(label) + '</button></div>';
  }

  function avatarHtml(user, size) {
    if (state.settings.stealthMode) return '';
    user = user || {};
    var name = String(user.username || '匿').trim() || '匿';
    var style = 'width:' + size + 'px;height:' + size + 'px;font-size:' + Math.max(10, Math.round(size * 0.44)) + 'px';
    var avatar = user.avatar || '';
    if (state.settings.showImages && isImageUrl(avatar)) {
      return '<img class="avatar" src="' + esc(avatar) + '" alt="" style="' + style + '" loading="lazy">';
    }
    return '<span class="avatar avatar-fallback" style="' + style + '" aria-hidden="true">' + esc(name.slice(0, 1)) + '</span>';
  }

  // ───────────────────────────── 渲染：顶栏与菜单 ─────────────────────────────

  function renderHeader() {
    var stealth = !!state.settings.stealthMode;
    if (state.view === 'detail') {
      var nav = state.nav;
      var canBack = nav.index > 0;
      var canFwd = nav.index >= 0 && nav.index < nav.entries.length - 1;
      var showImg = !!state.settings.showImages;
      return '<header class="app-header detail-header">'
        + '<div class="header-left">'
        + '<button class="icon-btn" data-action="goBack" title="返回上一帖"' + (canBack ? '' : ' disabled') + '>←</button>'
        + '<button class="icon-btn" data-action="goForward" title="前进到下一帖"' + (canFwd ? '' : ' disabled') + '>→</button>'
        + '<button class="icon-btn" data-action="toList" title="返回列表">☰</button>'
        + '</div>'
        + '<div class="header-title">' + esc(stealth ? 'README.md' : '帖子') + '</div>'
        + '<div class="header-actions">'
        + '<button class="icon-btn' + (showImg ? ' on' : '') + '" data-action="toggleImages" title="' + (showImg ? '图片：直接显示（点击切换为默认隐藏）' : '图片：默认隐藏（点击切换为直接显示）') + '">🖼<span class="img-state">' + (showImg ? '开' : '关') + '</span></button>'
        + '<button class="icon-btn" data-action="refresh" title="刷新">↻</button>'
        + '<button class="icon-btn" data-action="toggleMenu" title="菜单">⋯</button>'
        + '</div>'
        + renderMenu()
        + '</header>';
    }
    var modes = [['recommend', '推荐'], ['categories', '板块'], ['favorites', '收藏'], ['messages', '消息']];
    return '<header class="app-header">'
      + '<div class="brand">'
      + (stealth ? '' : '<span class="brand-logo">黑</span>')
      + '<span class="brand-name">' + esc(stealth ? 'README.md' : 'HeyBox') + '</span>'
      + (state.loggedIn ? '' : '<button class="login-pill" data-action="login">未登录 · 去登录</button>')
      + '</div>'
      + '<div class="header-actions">'
      + '<button class="icon-btn' + (state.search.active ? ' on' : '') + '" data-action="toggleSearch" title="搜索帖子">🔍</button>'
      + '<button class="icon-btn" data-action="refresh" title="刷新">↻</button>'
      + '<button class="icon-btn" data-action="toggleMenu" title="菜单">⋯</button>'
      + '</div>'
      + renderMenu()
      + '</header>'
      + '<nav class="mode-tabs">' + modes.map(function (m) {
        return '<button class="mode-tab' + (!state.search.active && state.mode === m[0] ? ' active' : '') + '" data-action="switchMode" data-mode="' + m[0] + '">' + m[1] + '</button>';
      }).join('') + '</nav>';
  }

  function renderMenu() {
    if (!state.menuOpen) return '';
    var s = state.settings;
    var body;
    if (state.menuView === 'history') {
      body = '<button class="menu-item" data-action="menuBack"><span class="mi-icon">←</span><span class="mi-text">阅读历史</span></button><div class="menu-sep"></div>';
      if (state.history.length) {
        body += state.history.map(function (h) {
          return '<button class="menu-item menu-history-item" data-action="openHistoryPost" data-id="' + esc(h.id) + '">'
            + '<span class="mh-title">' + esc(h.title || '无标题') + '</span>'
            + '<span class="mh-time">' + esc(formatHistoryTime(h.readAt)) + '</span></button>';
        }).join('');
      } else {
        body += '<div class="menu-section"><div class="menu-label">暂无阅读历史</div></div>';
      }
    } else if (state.menuView === 'openUrl') {
      body = '<button class="menu-item" data-action="menuBack"><span class="mi-icon">←</span><span class="mi-text">通过链接打开帖子</span></button><div class="menu-sep"></div>'
        + '<div class="menu-section"><div class="menu-label">粘贴帖子链接或帖子 ID</div>'
        + '<input id="openUrlInput" class="text-input" type="text" placeholder="https://www.xiaoheihe.cn/app/bbs/link/xxxxx" value="' + esc(state.urlInput) + '" autocomplete="off" spellcheck="false">'
        + '<div style="display:flex;justify-content:flex-end;margin-top:8px"><button class="btn primary" data-action="openUrlGo">打开帖子</button></div></div>';
    } else {
      var theme = s.theme || 'auto';
      var seg = [['auto', '跟随'], ['dark', '暗色'], ['light', '亮色']].map(function (t) {
        return '<button class="' + (theme === t[0] ? 'active' : '') + '" data-action="setSetting" data-key="theme" data-value="' + t[0] + '">' + t[1] + '</button>';
      }).join('');
      body = '<button class="menu-item" data-action="menuOpenUrl"><span class="mi-icon">🔗</span><span class="mi-text">通过链接打开帖子</span><span class="mi-arrow">›</span></button>'
        + '<button class="menu-item" data-action="menuHistory"><span class="mi-icon">🕘</span><span class="mi-text">阅读历史</span><span class="mi-arrow">›</span></button>'
        + '<button class="menu-item" data-action="continueReading"><span class="mi-icon">⏵</span><span class="mi-text">继续阅读上次帖子</span></button>'
        + '<div class="menu-sep"></div>'
        + '<div class="menu-section">'
        + menuSwitchRow('showImages', '显示图片', '默认关闭；关闭时正文与预览都不显示图片，正文图片位置点击显示、再点隐藏')
        + menuSwitchRow('stealthMode', '隐身模式', '标题伪装为 README.md，隐藏头像与点赞数')
        + menuSwitchRow('minimalMode', '简约模式', '列表收成文件树样式，仅显示标题')
        + menuSwitchRow('notifyEnabled', '消息提醒', '登录后每 3 分钟检查新消息并弹出提醒')
        + '<div class="menu-row"><div class="mr-text">界面主题</div><div class="seg">' + seg + '</div></div>'
        + '</div>'
        + '<div class="menu-sep"></div>'
        + (state.loggedIn
          ? '<button class="menu-item danger" data-action="logout"><span class="mi-icon">⇥</span><span class="mi-text">退出登录</span></button>'
          : '<button class="menu-item" data-action="login"><span class="mi-icon">⇤</span><span class="mi-text">扫码登录 / 粘贴 Cookie</span></button>')
        + '<button class="menu-item" data-action="openSettings"><span class="mi-icon">⚙</span><span class="mi-text">打开 IDE 设置…</span></button>';
    }
    return '<div class="menu-backdrop" data-action="closeMenu"></div><div class="menu-panel" role="menu">' + body + '</div>';
  }

  function menuSwitchRow(key, label, desc) {
    var on = !!state.settings[key];
    return '<div class="menu-row"><div class="mr-text">' + esc(label) + '<span class="mr-desc">' + esc(desc) + '</span></div>'
      + '<button class="switch' + (on ? ' on' : '') + '" data-action="setSetting" data-key="' + key + '" role="switch" aria-checked="' + (on ? 'true' : 'false') + '" aria-label="' + esc(label) + '"><span class="knob"></span></button></div>';
  }

  // ───────────────────────────── 渲染：列表 ─────────────────────────────

  function render() {
    applyDocumentTheme();
    var app = document.getElementById('app');
    if (!app) return;
    var prevScroller = app.querySelector('.scroll-area');
    if (prevScroller) {
      var prevKey = prevScroller.getAttribute('data-scroll-key');
      if (prevKey) state.scrollCache[prevKey] = prevScroller.scrollTop;
    }
    var active = document.activeElement;
    var focusId = active && active.id && app.contains(active) ? active.id : '';
    var caret = null;
    if (focusId) { try { if (typeof active.selectionStart === 'number') caret = active.selectionStart; } catch (e) { caret = null; } }

    app.innerHTML = state.view === 'detail' ? renderDetail() : renderList();

    var scroller = app.querySelector('.scroll-area');
    if (scroller) {
      var key = scroller.getAttribute('data-scroll-key') || '';
      if (state.pendingScroll && state.pendingScroll.key === key) {
        scroller.scrollTop = state.pendingScroll.top;
        state.pendingScroll = null;
      } else if (state.scrollCache[key] !== undefined) {
        scroller.scrollTop = state.scrollCache[key];
      }
    }
    if (focusId) {
      var el = document.getElementById(focusId);
      if (el && el.focus) {
        el.focus();
        if (caret !== null && el.setSelectionRange) { try { el.setSelectionRange(caret, caret); } catch (e) { /* ignore */ } }
      }
    }
    renderOverlay();
    renderViewer();
  }

  function renderList() {
    var key = state.search.active ? 'list:search' : 'list:' + state.mode + (state.topicView ? ':topic:' + state.topicView.topicId : '');
    return renderHeader()
      + '<main class="scroll-area" id="mainScroll" data-scroll-key="' + esc(key) + '">' + renderListContent() + '</main>';
  }

  function renderListContent() {
    if (!state.loggedIn) return renderLoginPrompt();
    if (state.search.active) return renderSearchView();
    if (state.mode === 'categories') return renderCategoriesView();
    if (state.mode === 'favorites') return renderFavoritesView();
    if (state.mode === 'messages') return renderMessagesView();
    return renderFeedView();
  }

  function renderLoginPrompt() {
    return '<div class="empty-state"><div class="es-icon">🔒</div>'
      + '<div class="es-title">登录后即可浏览小黑盒论坛</div>'
      + '<div class="es-sub">使用小黑盒 App 扫码登录，或粘贴浏览器 Cookie。<br>凭证仅保存在本机 IDE 的安全存储中。</div>'
      + '<div style="display:flex;gap:8px;margin-top:4px">'
      + '<button class="btn primary" data-action="login">扫码登录</button>'
      + '<button class="btn" data-action="loginManual">粘贴 Cookie</button>'
      + '</div></div>';
  }

  function renderPostCard(post) {
    if (!post) return '';
    var id = post.linkid || post.id || '';
    var title = post.title || (post.description ? String(post.description).slice(0, 40) : '') || '无标题';
    var desc = post.description || '';
    var minimal = !!state.settings.minimalMode;
    var stealth = !!state.settings.stealthMode;
    var topics = Array.isArray(post.topics) ? post.topics.map(function (t) { return t && t.name; }).filter(Boolean) : [];
    var up = num(post.up);
    var comments = num(post.comment_num);
    var fav = post.favour_count;
    var meta = '';
    if (!minimal) {
      meta = '<div class="post-meta">'
        + (topics.length ? '<span class="pm-topic">' + esc(topics.join(' · ')) + '</span>' : '')
        + (stealth ? '' : '<span class="pm-stat" title="点赞">👍 ' + up + '</span>')
        + '<span class="pm-stat" title="评论">💬 ' + comments + '</span>'
        + (typeof fav === 'number' ? '<span class="pm-stat" title="收藏">⭐ ' + fav + '</span>' : '')
        + '<span class="pm-id">#' + esc(String(id)) + '</span>'
        + '</div>';
    }
    return '<article class="post-card" data-action="openPost" data-id="' + esc(String(id)) + '" title="' + esc(title) + '">'
      + '<h3 class="post-title">' + esc(title) + '</h3>'
      + (!minimal && desc ? '<p class="post-desc">' + esc(desc) + '</p>' : '')
      + meta
      + '</article>';
  }

  function renderSearchView() {
    var s = state.search;
    var body;
    if (s.loading && s.items.length === 0) body = loadingState('搜索中…');
    else if (s.error && s.items.length === 0) body = errorState('搜索失败：' + s.error, 'retrySearch');
    else if (s.items.length === 0 && s.done) body = emptyState('🔍', '没有找到相关帖子', '换个关键词试试');
    else body = s.items.map(renderPostCard).join('');

    if (s.loading && s.items.length > 0) body += loadingInline('正在加载更多搜索结果…');
    else if (s.error && s.items.length > 0) body += '<div class="error-state"><div>' + esc(s.error) + '</div><button class="btn" data-action="loadMoreSearch">重试</button></div>';
    else if (s.items.length > 0 && s.hasMore) body += loadMoreRow('loadMoreSearch', '加载更多搜索结果');
    else if (s.items.length > 0 && s.done) body += '<div class="footer-tip">没有更多了</div>';

    return '<div class="search-bar">'
      + '<input id="searchInput" class="text-input" type="text" placeholder="搜索帖子关键词，回车搜索" value="' + esc(s.input) + '" autocomplete="off" spellcheck="false">'
      + '<button class="btn primary" data-action="doSearch">搜索</button>'
      + '<button class="btn" data-action="exitSearch" title="返回列表">返回</button>'
      + '</div>' + body;
  }

  function renderFeedView() {
    var f = state.feed;
    if (!f.loaded && f.loading) return loadingState('正在加载推荐…');
    if (!f.loaded && f.error) return errorState('加载推荐失败：' + f.error, 'refresh');
    if (f.posts.length === 0) return emptyState('📭', '暂无推荐帖子', '点击右上角刷新重试');
    var html = f.posts.map(renderPostCard).join('');
    if (f.loading) html += loadingInline('正在加载更多…');
    else if (f.error) html += '<div class="error-state"><div>' + esc(f.error) + '</div><button class="btn" data-action="loadMoreFeed">重试</button></div>';
    else if (f.hasMore) html += loadMoreRow('loadMoreFeed', '加载更多推荐');
    else html += '<div class="footer-tip">没有更多了</div>';
    return html;
  }

  function renderCategoriesView() {
    if (state.topicView) return renderTopicView();
    var t = state.topics;
    if (!t.loaded && t.loading) return loadingState('正在加载板块…');
    if (!t.loaded && t.error) return errorState('加载板块失败：' + t.error, 'refresh');
    if (t.list.length === 0) return emptyState('📂', '暂无板块', '点击右上角刷新重试');
    var minimal = !!state.settings.minimalMode;
    return '<div class="list-heading">板块</div><div class="topic-list">' + t.list.map(function (topic) {
      var hot = !minimal && topic.hot && topic.hot.desc ? topic.hot.desc : '';
      return '<button class="topic-item" data-action="openTopic" data-topic-id="' + esc(String(topic.topic_id)) + '" data-name="' + esc(topic.name || '') + '" data-hot="' + esc(hot) + '">'
        + '<span class="t-icon">' + (minimal ? '📄' : '📁') + '</span>'
        + '<span class="t-name">' + esc(topic.name || '未命名板块') + '</span>'
        + (hot ? '<span class="t-hot">' + esc(hot) + '</span>' : '')
        + '</button>';
    }).join('') + '</div>';
  }

  function renderTopicView() {
    var tv = state.topicView;
    var html = '<div class="topic-header">'
      + '<button class="icon-btn" data-action="backToTopics" title="返回板块列表">←</button>'
      + '<span class="th-name">' + esc(tv.name || '板块') + '</span>'
      + (tv.hotDesc ? '<span class="th-hot">' + esc(tv.hotDesc) + '</span>' : '')
      + '<button class="icon-btn" data-action="refresh" title="刷新">↻</button>'
      + '</div>';
    if (!tv.loaded && tv.loading) return html + loadingState('正在加载帖子…');
    if (!tv.loaded && tv.error) return html + errorState('加载帖子失败：' + tv.error, 'retryTopic');
    if (tv.posts.length === 0) return html + emptyState('📭', '暂无帖子', '');
    html += tv.posts.map(renderPostCard).join('');
    if (tv.loading) html += loadingInline('正在加载更多…');
    else if (tv.error) html += '<div class="error-state"><div>' + esc(tv.error) + '</div><button class="btn" data-action="loadMoreTopics">重试</button></div>';
    else if (tv.hasMore) html += loadMoreRow('loadMoreTopics', '加载更多帖子');
    else html += '<div class="footer-tip">没有更多了</div>';
    return html;
  }

  function renderFavoritesView() {
    var f = state.favourites;
    if (!f.loaded && f.loading) return loadingState('正在加载收藏…');
    if (!f.loaded && f.error) return errorState('加载收藏失败：' + f.error, 'refresh');
    if (f.posts.length === 0) return emptyState('⭐', '暂无云端收藏', '在帖子详情中点击“收藏”即可同步到这里');
    var html = f.posts.map(renderPostCard).join('');
    if (f.loading) html += loadingInline('正在加载更多…');
    else if (f.error) html += '<div class="error-state"><div>' + esc(f.error) + '</div><button class="btn" data-action="loadMoreFavourites">重试</button></div>';
    else if (f.hasMore) html += loadMoreRow('loadMoreFavourites', '加载更多收藏');
    else html += '<div class="footer-tip">没有更多了</div>';
    return html;
  }

  var MESSAGE_SECTIONS = [['comment', '评论与回复'], ['award', '获赞'], ['follow', '关注'], ['mention', '@我'], ['official', '官方消息'], ['discount', '游戏优惠']];

  function renderMessagesView() {
    var current = state.messages.section || 'comment';
    var html = '<div class="msg-tabs">' + MESSAGE_SECTIONS.map(function (s) {
      return '<button class="msg-tab' + (s[0] === current ? ' active' : '') + '" data-action="switchMessageSection" data-section="' + s[0] + '">' + s[1] + '</button>';
    }).join('') + '</div>';
    var page = state.messages.pages[current];
    if (!page || (!page.loaded && page.loading)) return html + loadingState('正在加载消息…');
    if (!page.loaded && page.error) return html + errorState('加载消息失败：' + page.error, 'retryMessages');
    if (page.entries.length === 0) return html + emptyState('✉️', '暂无消息', '');
    html += page.entries.map(renderMessageEntry).join('');
    if (page.loading) html += loadingInline('正在加载更多…');
    else if (page.error) html += '<div class="error-state"><div>' + esc(page.error) + '</div><button class="btn" data-action="loadMoreMessages">重试</button></div>';
    else if (page.hasMore) html += loadMoreRow('loadMoreMessages', '加载更多消息');
    else html += '<div class="footer-tip">没有更多了</div>';
    return html;
  }

  function renderMessageEntry(entry) {
    if (!entry) return '';
    var linkId = entry.linkId || '';
    var cls = 'msg-entry' + (entry.unread ? ' is-unread' : '') + (linkId ? '' : ' static');
    var actionAttr = linkId ? ' data-action="openPost" data-id="' + esc(String(linkId)) + '" role="button" tabindex="0"' : '';
    return '<div class="' + cls + '"' + actionAttr + '>'
      + '<span class="msg-dot' + (entry.unread ? '' : ' read') + '"></span>'
      + '<div class="msg-main"><div class="msg-title">' + esc(entry.title || '') + '</div>'
      + '<div class="msg-meta">' + (entry.detail ? '<span>' + esc(entry.detail) + '</span>' : '') + (linkId ? '<span>查看帖子</span>' : '') + '</div></div>'
      + (linkId ? '<span class="msg-link-hint">›</span>' : '')
      + '</div>';
  }

  // ───────────────────────────── 渲染：详情 ─────────────────────────────

  function renderDetail() {
    var d = state.detail;
    var key = 'detail:' + (d.linkId || 'none');
    var content;
    if (d.loading && !d.post) {
      content = loadingState('加载帖子中…');
    } else if (d.error && !d.post) {
      content = '<div class="error-state"><div>' + esc(d.error) + '</div><div style="display:flex;gap:8px">'
        + '<button class="btn" data-action="retryPost">重试</button>'
        + (d.errorKind === 'authentication' ? '<button class="btn primary" data-action="login">去登录</button>' : '')
        + '</div></div>';
    } else if (!d.post) {
      content = emptyState('📄', '暂无内容', '');
    } else {
      content = renderDetailBody(d);
    }
    return renderHeader() + '<main class="scroll-area detail-scroll" id="mainScroll" data-scroll-key="' + esc(key) + '">' + content + '</main>';
  }

  function renderDetailBody(d) {
    var post = d.post;
    var link = post.link || {};
    var user = link.user || {};
    var level = user.level_info && user.level_info.status === 1 ? 'Lv.' + user.level_info.level : '';
    var tags = Array.isArray(link.topics) ? link.topics.map(function (t) { return t && t.name; }).filter(Boolean) : [];
    var commentCount = num(link.comment_num);
    var contentHtml = renderContent(link.text || link.description || '');
    var commentGroups = Array.isArray(post.comments) ? post.comments : [];
    var commentsHtml = commentGroups.map(renderCommentGroup).join('');
    var foldedTips = d.foldedTips || '';
    var hasMore = post.has_more_floors !== undefined && post.has_more_floors !== null
      && (Number(post.has_more_floors) > 0 || (typeof post.has_more_floors !== 'number' && commentGroups.length < commentCount));
    var fav = d.favState === 'yes';
    var showImg = !!state.settings.showImages;

    var toolbar = '<div class="detail-toolbar">'
      + '<button class="btn' + (fav ? ' on' : '') + '" data-action="toggleFavourite" title="收藏或取消收藏"' + (d.favBusy ? ' disabled' : '') + '>' + (d.favBusy ? '正在同步…' : (fav ? '★ 已收藏' : '☆ 收藏')) + '</button>'
      + '<button class="btn" data-action="copyLink" title="复制帖子链接">⌁ 复制链接</button>'
      + '<button class="btn" data-action="openInBrowser" title="在浏览器中打开原帖">↗ 原帖</button>'
      + '<button class="btn" data-action="jumpComments" title="跳转到评论区">☷ 评论</button>'
      + '<div class="spacer"></div>'
      + '<button class="btn' + (state.readingSettingsOpen ? ' on' : '') + '" data-action="toggleReadingSettings" title="阅读设置">阅读设置</button>'
      + (state.readingSettingsOpen
        ? '<div class="reading-pop"><label>图片缩放 <input type="range" id="imgScale" min="5" max="100" value="' + state.imgScale + '" aria-label="图片缩放比例"><span id="imgScaleLabel">' + state.imgScale + '%</span></label>'
          + '<p class="hint">' + (showImg ? '图片当前直接显示：点击图片打开预览。' : '图片默认隐藏：点击正文图片位置显示，再次点击隐藏；预览中同样点击显示/隐藏。') + '</p></div>'
        : '')
      + '</div>';

    return toolbar
      + '<article class="post">'
      + '<h1 class="post-h1">' + esc(link.title || '无标题') + '</h1>'
      + '<div class="post-byline">' + avatarHtml(user, 24)
      + '<span class="author-name">' + esc(user.username || '匿名') + '</span>'
      + (level ? '<span class="lv">' + esc(level) + '</span>' : '')
      + '<span class="byline-dot">·</span><span>' + esc(formatTs(link.create_at)) + '</span>'
      + (link.ip_location ? '<span class="byline-dot">·</span><span>' + esc(link.ip_location) + '</span>' : '')
      + '</div>'
      + (tags.length ? '<div class="post-tags">' + tags.map(esc).join(' · ') + '</div>' : '')
      + '<div class="body" id="postBody">' + contentHtml + '</div>'
      + '</article>'
      + '<section class="comments" id="commentsSection">'
      + '<h2 class="comments-title">💬 评论 <span class="count">(' + commentCount + ')</span></h2>'
      + (commentsHtml || (foldedTips ? '<p class="folded-tips">评论已被折叠：' + esc(foldedTips) + '</p>' : '<p class="folded-tips">暂无评论</p>'))
      + (hasMore ? '<div class="load-more-row"><button class="btn" data-action="loadMoreComments"' + (d.loadingMore ? ' disabled' : '') + '>' + (d.loadingMore ? '正在加载…' : '加载更多评论') + '</button></div>' : '')
      + '<div class="foot-note' + (d.commentNote ? ' note' : '') + '">' + esc(d.commentNote || (commentCount + ' 条评论' + (foldedTips ? '（已折叠）' : ''))) + '</div>'
      + '</section>';
  }

  function renderCommentGroup(group) {
    var list = group && Array.isArray(group.comment) ? group.comment : [];
    if (!list.length) return '';
    var root = list[0];
    var rootId = String(root.commentid || '');
    var replyCount = root.child_num;
    var loadedReplies = Math.max(list.length - 1, 0);
    var d = state.detail;
    var done = d.repliesDone && d.repliesDone.has(rootId);
    var hasMoreReplies = !done && (replyCount === undefined || replyCount === null || loadedReplies < Number(replyCount));
    var loading = !!(d.loadingReplies && d.loadingReplies[rootId]);
    var label = loading ? '正在加载…' : (replyCount !== undefined && replyCount !== null ? '全部 ' + replyCount + ' 条回复' : '加载回复');
    var more = hasMoreReplies
      ? '<button class="btn load-replies" data-action="loadReplies" data-root="' + esc(rootId) + '"' + (loading ? ' disabled' : '') + '>' + esc(label) + '</button>'
      : '';
    return '<section class="comment-group">' + renderComment(root, false) + list.slice(1).map(function (c) { return renderComment(c, true); }).join('') + more + '</section>';
  }

  // ───────────────────────────── 评论区富文本：帖子引用 / 游戏标签 ─────────────────────────────

  var COMMENT_DISCARD_TAGS = { script: 1, style: 1, iframe: 1, object: 1, embed: 1, form: 1, template: 1 };

  function safeDecodeUri(value) {
    var text = String(value === null || value === undefined ? '' : value);
    for (var i = 0; i < 2; i++) {
      try {
        var next = decodeURIComponent(text);
        if (next === text) break;
        text = next;
      } catch (e) { break; }
    }
    return text;
  }

  /** 解析 heybox:// 协议，兼容未编码 JSON、百分号编码与 open_inapp 跳转链接。 */
  function parseHeyboxProtocol(href) {
    var raw = String(href || '').trim();
    var marker = raw.indexOf('heybox://');
    if (marker < 0) return null;
    var payload = safeDecodeUri(raw.slice(marker + 9));
    try {
      var parsed = JSON.parse(payload);
      if (parsed && typeof parsed === 'object') return parsed;
    } catch (e) { /* 回退到正则提取 */ }
    var fallback = {};
    var type = payload.match(/"protocol_type"\s*:\s*"([^"]+)"/);
    if (type) fallback.protocol_type = type[1];
    var linkId = payload.match(/"linkid"\s*:\s*"?([A-Za-z0-9]+)"?/);
    if (linkId) fallback.link = { linkid: linkId[1] };
    var appId = payload.match(/"app_id"\s*:\s*"?([A-Za-z0-9]+)"?/);
    if (appId) fallback.app_id = appId[1];
    return (fallback.protocol_type || fallback.link) ? fallback : null;
  }

  function commentPostId(href, data) {
    if (data) {
      var type = String(data.protocol_type || '');
      if (type && type !== 'openLink') return '';
      var link = data.link && typeof data.link === 'object' ? data.link : data;
      var id = link && (link.linkid !== undefined ? link.linkid : (link.link_id !== undefined ? link.link_id : link.id));
      var clean = id === undefined || id === null ? '' : String(id).trim();
      if (/^[A-Za-z0-9]+$/.test(clean)) return clean;
    }
    var m = String(href || '').match(/\/bbs\/link\/([A-Za-z0-9]+)/);
    return m ? m[1] : '';
  }

  function isCommentGameLink(node, href, data) {
    if (String(node.getAttribute('data-link-type') || '').toLowerCase() === 'game') return true;
    if (data && String(data.protocol_type || '') === 'openGameDetail') return true;
    return /opengamedetail/i.test(String(href || ''));
  }

  function normalizeLinkIcon(value) {
    var text = String(value || '').trim();
    if (text.indexOf('//') === 0) return 'https:' + text;
    return text;
  }

  function pickGameIcon(node) {
    var light = normalizeLinkIcon(node.getAttribute('icon-url') || node.getAttribute('data-icon-url') || '');
    var dark = normalizeLinkIcon(node.getAttribute('icon-dark-url') || node.getAttribute('data-icon-dark-url') || '');
    var order = effectiveTheme() === 'dark' ? [dark, light] : [light, dark];
    for (var i = 0; i < order.length; i++) {
      if (isImageUrl(order[i])) return order[i];
    }
    return '';
  }

  function renderCommentGame(node) {
    var name = collapseWs(node.textContent || '') || String(node.getAttribute('data-name') || '').trim() || '游戏';
    var icon = pickGameIcon(node);
    var fallback = '<span class="comment-game-icon-fallback" aria-hidden="true">🎮</span>';
    var iconHtml = icon
      ? '<span class="comment-game-icon-wrap has-icon">' + fallback
        + '<img class="comment-game-icon" src="' + esc(icon) + '" alt="" loading="lazy" referrerpolicy="no-referrer"></span>'
      : '<span class="comment-game-icon-wrap">' + fallback + '</span>';
    return '<span class="comment-game" title="游戏：' + esc(name) + '">'
      + iconHtml + '<span class="comment-game-name">' + esc(name) + '</span></span>';
  }

  function renderCommentAnchor(node) {
    var href = String(node.getAttribute('href') || '').trim();
    var label = collapseWs(node.textContent || '');
    var data = parseHeyboxProtocol(href);
    if (isCommentGameLink(node, href, data)) return renderCommentGame(node);
    var postId = commentPostId(href, data);
    if (postId) {
      return '<a class="comment-link" role="button" tabindex="0" data-action="openCommentPost" data-id="' + esc(postId)
        + '" title="在插件中打开帖子">' + esc(label || ('帖子 #' + postId)) + '</a>';
    }
    if (!label && !href) return '';
    if (isHttpUrl(href)) {
      return '<a href="' + esc(href) + '" rel="noopener noreferrer" data-action="open-link" title="在浏览器中打开链接">'
        + esc(label || href) + '</a>';
    }
    return esc(label);
  }

  function renderCommentNodes(nodes) {
    var out = '';
    var list = Array.prototype.slice.call(nodes || []);
    for (var i = 0; i < list.length; i++) {
      var node = list[i];
      if (node.nodeType === 3) { out += esc(node.nodeValue || ''); continue; }
      if (node.nodeType !== 1) continue;
      var tag = String(node.tagName || '').toLowerCase();
      if (tag === 'br') { out += '<br>'; continue; }
      if (tag === 'a') { out += renderCommentAnchor(node); continue; }
      if (COMMENT_DISCARD_TAGS[tag]) continue;
      out += renderCommentNodes(node.childNodes);
    }
    return out;
  }

  /** 评论正文按白名单解析：文本与 <br> 保留，帖子链接可点击跳转，游戏链接显示图标+名称且不可点击。 */
  function renderCommentText(value) {
    if (value === null || value === undefined) return '';
    var text = String(value);
    if (!text) return '';
    if (text.indexOf('<') < 0) return esc(text);
    var doc;
    try { doc = new DOMParser().parseFromString(text, 'text/html'); } catch (e) { return esc(text); }
    var body = doc && doc.body ? doc.body : doc.documentElement;
    if (!body) return esc(text);
    return renderCommentNodes(body.childNodes);
  }

  function renderComment(c, sub) {
    if (!c) return '';
    var user = c.user || {};
    var level = user.level_info && user.level_info.status === 1 ? 'Lv.' + user.level_info.level : '';
    var stealth = !!state.settings.stealthMode;
    var imgs = (Array.isArray(c.imgs) ? c.imgs : []).map(function (i) {
      return i && i.url ? imageWidget(i.url, '评论图片') : '';
    }).join('');
    return '<article class="comment' + (sub ? ' sub' : '') + '">' + avatarHtml(user, 28)
      + '<div class="comment-body">'
      + '<div class="comment-head"><span class="c-user">' + esc(user.username || '匿名') + '</span>'
      + (level ? '<span class="lv">' + esc(level) + '</span>' : '')
      + '<span class="floor">#' + esc(String(c.floor_num === undefined || c.floor_num === null ? '' : c.floor_num)) + '</span>'
      + (c.replyuser ? '<span class="reply-to">' + esc(c.replyuser.username || '') + '</span>' : '')
      + '</div>'
      + '<div class="comment-meta">' + esc(formatTs(c.create_at))
      + (c.ip_location ? ' · ' + esc(c.ip_location) : '')
      + (!stealth ? ' · 👍' + num(c.up) : '')
      + '</div>'
      + '<div class="comment-text">' + renderCommentText(c.text || '') + '</div>'
      + imgs
      + '</div></article>';
  }

  // ───────────────────────────── 渲染：登录弹层 ─────────────────────────────

  function renderOverlay() {
    var root = document.getElementById('overlayRoot');
    if (!root) return;
    if (state.overlay !== 'login') { root.innerHTML = ''; return; }
    var l = state.login;
    if (l.manual) {
      root.innerHTML = '<div class="overlay-backdrop"><div class="login-card" role="dialog" aria-label="粘贴 Cookie 登录">'
        + '<h2>粘贴 Cookie 登录</h2>'
        + '<p class="sub">从浏览器开发者工具复制小黑盒 Cookie（需包含 heybox_id 或 x_xhh_tokenid），粘贴到下方。</p>'
        + '<div class="field-label">Cookie</div>'
        + '<textarea id="cookieInput" class="text-input" placeholder="heybox_id=...; x_xhh_tokenid=..." spellcheck="false">' + esc(l.cookieInput) + '</textarea>'
        + (l.error ? '<div class="login-error">' + esc(l.error) + '</div>' : '')
        + '<div class="login-actions">'
        + '<button class="btn primary" data-action="submitCookie"' + (l.busy ? ' disabled' : '') + '>' + (l.busy ? '正在验证…' : '确认登录') + '</button>'
        + '<button class="btn" data-action="loginBackToQr"' + (l.busy ? ' disabled' : '') + '>返回扫码</button>'
        + '<button class="btn" data-action="loginCancel"' + (l.busy ? ' disabled' : '') + '>取消</button>'
        + '</div>'
        + '<p class="login-security">Cookie 只会保存在本机 IDE 的安全存储中。</p>'
        + '</div></div>';
      return;
    }
    var done = l.phase === 'success' || l.state === 'expired' || l.state === 'failed';
    var statusText = l.message || '';
    if (l.phase === 'qr' && !done && l.remaining > 0) statusText += '（' + l.remaining + ' 秒）';
    var statusClass = 'login-status ' + (l.phase === 'qr' ? (l.state || '') : l.phase);
    var qrHtml = l.phase === 'loading'
      ? '<span class="spinner"></span>'
      : (l.qrDataUrl ? '<img class="qr" src="' + esc(l.qrDataUrl) + '" alt="小黑盒登录二维码">' : '<span class="es-icon">📱</span>');
    root.innerHTML = '<div class="overlay-backdrop"><div class="login-card" role="dialog" aria-label="小黑盒扫码登录">'
      + '<h2>使用小黑盒 App 扫码</h2>'
      + '<p class="sub">打开小黑盒 App，扫描下方二维码并确认登录。</p>'
      + '<div class="qr-wrap">' + qrHtml + '</div>'
      + '<div id="loginStatus" class="' + statusClass + '" role="status">' + esc(statusText) + '</div>'
      + '<div class="login-actions">'
      + '<button class="btn primary" data-action="loginRefresh">刷新二维码</button>'
      + '<button class="btn" data-action="loginManual">粘贴 Cookie</button>'
      + '<button class="btn" data-action="loginCancel">取消</button>'
      + '</div>'
      + '<p class="login-security">二维码及登录凭证只在本地处理；凭证将保存在 IDE 的安全存储中。</p>'
      + '</div></div>';
  }

  function updateLoginStatusDom() {
    var el = document.getElementById('loginStatus');
    if (!el) return;
    var l = state.login;
    var done = l.phase === 'success' || l.state === 'expired' || l.state === 'failed';
    var text = l.message || '';
    if (l.phase === 'qr' && !done && l.remaining > 0) text += '（' + l.remaining + ' 秒）';
    el.textContent = text;
    el.className = 'login-status ' + (l.phase === 'qr' ? (l.state || '') : l.phase);
  }

  // ───────────────────────────── 数据加载：列表 ─────────────────────────────

  function loadMode(mode, force) {
    if (!state.loggedIn) return;
    if (mode === 'recommend') loadFeed(force);
    else if (mode === 'categories') loadTopics(force);
    else if (mode === 'favorites') loadFavourites(force);
    else if (mode === 'messages') loadMessageSection(state.messages.section || 'comment', force);
  }

  function loadFeed(reset) {
    var f = state.feed;
    if (f.loading) return;
    if (reset) { f.posts = []; f.offset = 0; f.hasMore = true; f.error = ''; f.loaded = false; }
    else if (f.loaded && !f.hasMore) return;
    f.loading = true; f.error = '';
    if (!f.loaded) render();
    invoke('feed', { offset: f.offset, pull: '0' }).then(function (res) {
      var page = (res && Array.isArray(res.links) ? res.links : []).filter(function (p) { return p && p.linkid; });
      var known = new Set(f.posts.map(function (p) { return String(p.linkid); }));
      var added = page.filter(function (p) {
        var id = String(p.linkid);
        if (known.has(id)) return false;
        known.add(id);
        return true;
      });
      f.posts = f.posts.concat(added);
      f.offset += page.length;
      f.hasMore = page.length > 0 && added.length > 0;
      f.loaded = true;
      f.loading = false;
      render();
    }).catch(function (e) {
      f.error = e.message || '未知错误';
      f.loading = false;
      render();
    });
  }

  function loadTopics(reset) {
    var t = state.topics;
    if (t.loading) return;
    if (t.loaded && !reset) return;
    if (reset) { t.list = []; t.loaded = false; }
    t.loading = true; t.error = '';
    render();
    invoke('topics').then(function (res) {
      var children = res && res.latest_hot_topics && Array.isArray(res.latest_hot_topics.children) ? res.latest_hot_topics.children : [];
      t.list = children.filter(function (x) { return x && x.topic_id !== undefined && x.name; });
      t.loaded = true;
      t.loading = false;
      render();
    }).catch(function (e) {
      t.error = e.message || '未知错误';
      t.loading = false;
      render();
    });
  }

  function openTopic(topicId, name, hotDesc) {
    state.topicView = { topicId: topicId, name: name, hotDesc: hotDesc || '', posts: [], offset: 0, hasMore: true, loading: false, error: '', loaded: false, done: false };
    state.search.active = false;
    state.scrollCache['list:categories:topic:' + topicId] = 0;
    render();
    loadTopicPosts(false);
  }

  function loadTopicPosts(more) {
    var tv = state.topicView;
    if (!tv) return;
    if (more) {
      if (tv.loading || !tv.hasMore) return;
    } else {
      tv.posts = []; tv.offset = 0; tv.hasMore = true; tv.error = ''; tv.loaded = false; tv.done = false;
    }
    tv.loading = true; tv.error = '';
    render();
    invoke('topicFeeds', { topicId: tv.topicId, offset: tv.offset, limit: 30 }).then(function (res) {
      if (state.topicView !== tv) { tv.loading = false; return; }
      var page = (res && Array.isArray(res.links) ? res.links : []).filter(function (p) { return p && p.linkid; });
      var known = new Set(tv.posts.map(function (p) { return String(p.linkid); }));
      var added = page.filter(function (p) {
        var id = String(p.linkid);
        if (known.has(id)) return false;
        known.add(id);
        return true;
      });
      tv.posts = tv.posts.concat(added);
      tv.offset += page.length;
      tv.hasMore = page.length >= 30 && added.length > 0;
      tv.loaded = true; tv.done = true; tv.loading = false;
      if (state.topicView === tv) render();
    }).catch(function (e) {
      if (state.topicView !== tv) return;
      tv.error = e.message || '未知错误';
      tv.loading = false;
      render();
    });
  }

  function loadFavourites(reset) {
    var f = state.favourites;
    if (f.loading) return;
    if (reset) { f.posts = []; f.offset = 0; f.hasMore = true; f.error = ''; f.loaded = false; }
    else if (f.loaded && !f.hasMore) return;
    f.loading = true; f.error = '';
    if (!f.loaded) render();
    invoke('favourites', { offset: f.offset, limit: 30 }).then(function (res) {
      var page = res && Array.isArray(res.links) ? res.links.filter(function (p) { return p && p.linkid; }) : [];
      var known = new Set(f.posts.map(function (p) { return String(p.linkid); }));
      var added = page.filter(function (p) {
        var id = String(p.linkid);
        if (known.has(id)) return false;
        known.add(id);
        return true;
      });
      f.posts = f.posts.concat(added);
      f.offset += page.length;
      f.hasMore = !!(res && res.hasMore) && added.length > 0;
      f.loaded = true; f.loading = false;
      render();
    }).catch(function (e) {
      f.error = e.message || '未知错误';
      f.loading = false;
      render();
    });
  }

  function loadMessageSection(section, reset) {
    var pages = state.messages.pages;
    var page = pages[section];
    if (reset || !page) {
      page = { entries: [], cursor: '', offset: 0, hasMore: true, loading: false, error: '', loaded: false };
      pages[section] = page;
    }
    if (page.loading) return;
    if (!reset && page.loaded && !page.hasMore) return;
    page.loading = true; page.error = '';
    render();
    invoke('messages', { section: section, offset: page.offset, cursor: page.cursor }).then(function (res) {
      if (state.messages.pages[section] !== page) { page.loading = false; return; }
      var list = res && Array.isArray(res.entries) ? res.entries : [];
      var known = new Set(page.entries.map(function (e) { return e.id; }));
      var added = list.filter(function (e) { return e && !known.has(e.id); });
      page.entries = page.entries.concat(added);
      page.offset += list.length;
      page.cursor = (res && res.cursor) || page.cursor;
      page.hasMore = !!(res && res.hasMore) && added.length > 0;
      page.loaded = true; page.loading = false;
      if (state.messages.pages[section] === page) render();
    }).catch(function (e) {
      if (state.messages.pages[section] !== page) return;
      page.error = e.message || '未知错误';
      page.loading = false;
      page.hasMore = false;
      render();
    });
  }

  // ───────────────────────────── 数据加载：搜索 ─────────────────────────────

  var searchToken = 0;

  function performSearch(query) {
    var q = String(query === undefined ? (state.search.input || '') : (query || '')).trim();
    if (!q) { setToast('请输入搜索关键词'); return; }
    state.search = { active: true, query: q, input: q, items: [], offset: 0, hasMore: true, loading: true, error: '', done: false };
    state.scrollCache['list:search'] = 0;
    render();
    var token = ++searchToken;
    invoke('search', { q: q, offset: 0, limit: 30 }).then(function (res) {
      if (token !== searchToken) return;
      var raw = res && Array.isArray(res.items) ? res.items : [];
      var known = new Set();
      var added = raw.filter(function (i) { return i && i.linkid; }).filter(function (i) {
        var id = String(i.linkid);
        if (known.has(id)) return false;
        known.add(id);
        return true;
      });
      state.search.items = added;
      state.search.offset = 30;
      var rawCount = res && typeof res.rawCount === 'number' ? res.rawCount : raw.length;
      state.search.hasMore = rawCount > 0 && added.length > 0;
      state.search.loading = false;
      state.search.done = true;
      if (state.search.active) render();
    }).catch(function (e) {
      if (token !== searchToken) return;
      state.search.error = e.message || '未知错误';
      state.search.hasMore = false;
      state.search.loading = false;
      state.search.done = true;
      if (state.search.active) render();
    });
  }

  function loadMoreSearch() {
    var s = state.search;
    if (s.loading || !s.hasMore || !s.query) return;
    s.loading = true; s.error = '';
    render();
    var token = searchToken;
    invoke('search', { q: s.query, offset: s.offset, limit: 30 }).then(function (res) {
      if (token !== searchToken) return;
      var raw = res && Array.isArray(res.items) ? res.items : [];
      var known = new Set(s.items.map(function (i) { return String(i.linkid); }));
      var added = raw.filter(function (i) { return i && i.linkid; }).filter(function (i) {
        var id = String(i.linkid);
        if (known.has(id)) return false;
        known.add(id);
        return true;
      });
      s.items = s.items.concat(added);
      s.offset += 30;
      var rawCount = res && typeof res.rawCount === 'number' ? res.rawCount : raw.length;
      s.hasMore = rawCount > 0 && added.length > 0 && s.items.length < 200;
      s.loading = false;
      if (state.search === s && s.active) render();
    }).catch(function (e) {
      if (token !== searchToken) return;
      s.error = e.message || '未知错误';
      s.loading = false;
      if (state.search === s && s.active) render();
    });
  }

  // ───────────────────────────── 导航与帖子详情加载 ─────────────────────────────

  var detailToken = 0;

  function recordNavigation(linkId) {
    var nav = state.nav;
    if (nav.entries[nav.index] === linkId) return;
    nav.entries = nav.entries.slice(0, nav.index + 1);
    nav.entries.push(linkId);
    if (nav.entries.length > 50) nav.entries.shift();
    nav.index = nav.entries.length - 1;
  }

  function goBackPost() {
    if (state.nav.index <= 0) { setToast('没有更早浏览的帖子'); return; }
    state.nav.index--;
    openPost(state.nav.entries[state.nav.index], { recordNav: false });
  }

  function goForwardPost() {
    if (state.nav.index < 0 || state.nav.index >= state.nav.entries.length - 1) { setToast('没有下一篇帖子'); return; }
    state.nav.index++;
    openPost(state.nav.entries[state.nav.index], { recordNav: false });
  }

  function updateHistoryLocal(linkId, title) {
    state.history = state.history.filter(function (h) { return String(h.id) !== String(linkId); });
    state.history.unshift({ id: String(linkId), title: title || '无标题', readAt: Date.now() });
    if (state.history.length > 50) state.history.length = 50;
    var numeric = parseInt(linkId, 10);
    if (isFinite(numeric)) state.lastPostId = numeric;
  }

  function commentStats(post) {
    var total = num(post && post.link && post.link.comment_num);
    var groups = post && Array.isArray(post.comments) ? post.comments : [];
    var shown = groups.reduce(function (sum, g) { return sum + (g && Array.isArray(g.comment) ? g.comment.length : 0); }, 0);
    return { total: total, groups: groups.length, shown: shown };
  }

  function computeCommentNote(post) {
    var stats = commentStats(post);
    return stats.shown >= stats.total ? '' : '共 ' + stats.total + ' 条评论，当前显示 ' + stats.shown + ' 条';
  }

  function openPost(linkId, opts) {
    opts = opts || {};
    linkId = String(linkId || '').trim();
    if (!linkId) return;
    if (!state.loggedIn) { setToast('请先登录后再查看帖子'); openLogin(false); return; }
    state.menuOpen = false; state.menuView = 'main'; state.readingSettingsOpen = false;
    if (opts.recordNav !== false) recordNavigation(linkId);
    state.view = 'detail';
    state.detail = defaultDetail(linkId);
    state.detail.loading = true;
    closeViewer();
    render();
    var token = ++detailToken;
    invoke('postTree', { linkId: linkId, offset: 0, limit: 20, record: true }).then(function (res) {
      if (token !== detailToken) return;
      var tree = res && res.tree;
      if (!tree || !tree.link) {
        state.detail.loading = false; state.detail.error = '未获取到帖子内容';
        render();
        return;
      }
      state.detail.post = tree;
      state.detail.loading = false;
      state.detail.readPosition = num(res.readPosition);
      state.detail.foldedTips = tree.folded_comment_tips || '';
      state.detail.commentNote = computeCommentNote(tree);
      updateHistoryLocal(linkId, tree.link.title || '无标题');
      render();
      if (state.detail.readPosition > 0) {
        var scroller = document.getElementById('mainScroll');
        if (scroller) scroller.scrollTop = state.detail.readPosition;
      }
    }).catch(function (e) {
      if (token !== detailToken) return;
      state.detail.loading = false;
      state.detail.error = e.message || '加载失败';
      state.detail.errorKind = e.kind || '';
      render();
    });
  }

  function refreshCurrentPost() {
    var id = state.detail.linkId;
    if (!id) return;
    openPost(id, { recordNav: false });
  }

  function loadReplies(rootId) {
    var d = state.detail;
    var post = d.post;
    if (!post || d.loadingReplies[rootId]) return;
    var groups = Array.isArray(post.comments) ? post.comments : [];
    var group = groups.find(function (g) { return g && Array.isArray(g.comment) && g.comment[0] && String(g.comment[0].commentid) === String(rootId); });
    if (!group) return;
    d.loadingReplies[rootId] = true;
    render();
    var known = new Set(group.comment.map(function (c) { return String(c.commentid); }));
    var lastval = String(group.comment[group.comment.length - 1].commentid || '');
    var addedTotal = 0;
    var reachedEnd = false;

    function nextPage(pageNo) {
      if (pageNo >= 20) return Promise.resolve();
      return invoke('subComments', { rootId: rootId, lastval: lastval }).then(function (page) {
        if (state.detail !== d) return null;
        var list = page && Array.isArray(page.comments) ? page.comments : [];
        if (!list.length) { reachedEnd = true; return null; }
        var added = 0;
        list.forEach(function (comment) {
          if (!comment) return;
          var id = String(comment.commentid || '');
          if (id && !known.has(id)) { known.add(id); group.comment.push(comment); added++; addedTotal++; }
        });
        var next = page && page.lastval ? String(page.lastval) : '';
        if (!added || !next || next === lastval) {
          if (!added) reachedEnd = true;
          return null;
        }
        lastval = next;
        return nextPage(pageNo + 1);
      });
    }

    nextPage(0).then(function () {
      if (state.detail !== d) return;
      d.repliesDone = d.repliesDone || new Set();
      if (reachedEnd || addedTotal === 0) d.repliesDone.add(String(rootId));
      delete d.loadingReplies[rootId];
      d.commentNote = computeCommentNote(post);
      render();
    }).catch(function (e) {
      if (state.detail !== d) return;
      delete d.loadingReplies[rootId];
      setToast('加载回复失败：' + (e.message || '未知错误'), 2400);
      render();
    });
  }

  function loadMoreComments() {
    var d = state.detail;
    var post = d.post;
    if (!post || d.loadingMore) return;
    if (Number(post.has_more_floors) === 0) return;
    d.loadingMore = true;
    render();
    var offset = Array.isArray(post.comments) ? post.comments.length : 0;
    invoke('postTree', { linkId: d.linkId, offset: offset, limit: 20, record: false }).then(function (res) {
      if (state.detail !== d) return;
      var page = (res && res.tree) || {};
      var known = new Set((post.comments || []).map(function (g) { return String((g && g.comment && g.comment[0] && g.comment[0].commentid) || ''); }));
      var added = (Array.isArray(page.comments) ? page.comments : []).filter(function (g) {
        var id = String((g && g.comment && g.comment[0] && g.comment[0].commentid) || '');
        if (!id || known.has(id)) return false;
        known.add(id);
        return true;
      });
      post.comments = (post.comments || []).concat(added);
      post.has_more_floors = added.length ? page.has_more_floors : 0;
      d.commentNote = computeCommentNote(post);
      d.loadingMore = false;
      render();
    }).catch(function (e) {
      if (state.detail !== d) return;
      d.loadingMore = false;
      d.commentNote = '加载更多评论失败：' + (e.message || '未知错误') + '，请重试';
      setToast('加载更多评论失败：' + (e.message || '未知错误'), 2400);
      render();
    });
  }

  function toggleFavouriteDetail() {
    var d = state.detail;
    if (!d.post || d.favBusy) return;
    d.favBusy = true;
    render();
    invoke('favourite', { linkId: d.linkId }).then(function (res) {
      if (state.detail !== d) return;
      d.favState = res && res.favourited ? 'yes' : 'no';
      d.favBusy = false;
      setToast(res && res.favourited ? '已收藏（服务端已同步）' : '已取消收藏（服务端已同步）');
      // 收藏列表已变化：下次进入收藏页时重新拉取
      state.favourites = defaultFavourites();
      render();
    }).catch(function (e) {
      if (state.detail !== d) return;
      d.favBusy = false;
      setToast('收藏失败：' + (e.message || '未知错误'), 2600);
      render();
    });
  }

  function copyCurrentLink() {
    var d = state.detail;
    if (!d.post) return;
    invoke('copy', { text: postUrl(d.linkId) }).then(function () {
      setToast('小黑盒帖子链接已复制');
    }).catch(function (e) {
      setToast('复制失败：' + (e.message || '未知错误'), 2400);
    });
  }

  function openPostInBrowser() {
    var d = state.detail;
    if (!d.post) return;
    invoke('openBrowser', { url: postUrl(d.linkId) }).catch(function (e) {
      setToast('打开浏览器失败：' + (e.message || '未知错误'), 2400);
    });
  }

  // ───────────────────────────── 设置与刷新 ─────────────────────────────

  function setSetting(key, value) {
    var patch = {};
    patch[key] = value;
    invoke('updateSettings', patch).then(function (data) {
      applyInit(data);
      render();
    }).catch(function (e) {
      setToast('保存设置失败：' + (e.message || '未知错误'), 2400);
    });
  }

  function refreshCurrent() {
    state.menuOpen = false; state.menuView = 'main';
    if (state.view === 'detail') { render(); refreshCurrentPost(); return; }
    if (state.search.active) {
      if (state.search.query) performSearch(state.search.query);
      else render();
      return;
    }
    if (state.mode === 'categories' && state.topicView) { render(); loadTopicPosts(false); return; }
    if (!state.loggedIn) { render(); return; }
    loadMode(state.mode, true);
    render();
  }

  function switchMode(mode) {
    state.mode = mode; state.search.active = false; state.topicView = null; state.view = 'list';
    state.menuOpen = false; state.menuView = 'main'; state.readingSettingsOpen = false;
    searchToken++;
    render();
    loadMode(mode, false);
  }

  async function doLogout() {
    state.menuOpen = false; state.menuView = 'main';
    try {
      await invoke('logout');
    } catch (e) {
      setToast('退出失败：' + (e.message || '未知错误'), 2400);
      return;
    }
    state.loggedIn = false;
    state.feed = defaultFeed(); state.topics = defaultTopics(); state.favourites = defaultFavourites();
    state.messages = { section: 'comment', pages: {} }; state.topicView = null; state.search = defaultSearch();
    state.detail = defaultDetail(''); state.view = 'list'; state.nav = { entries: [], index: -1 };
    detailToken++; searchToken++;
    if (state.overlay === 'login') closeLogin();
    closeViewer();
    render();
    setToast('已退出登录');
  }

  // ───────────────────────────── 登录流程 ─────────────────────────────

  var loginToken = 0;
  var loginPollTimer = null;
  var loginCountdownTimer = null;
  var loginPollBusy = false;

  function stopLoginPoll() { if (loginPollTimer) { clearInterval(loginPollTimer); loginPollTimer = null; } }
  function stopLoginTimers() {
    stopLoginPoll();
    if (loginCountdownTimer) { clearInterval(loginCountdownTimer); loginCountdownTimer = null; }
  }

  function focusEl(id) {
    requestAnimationFrame(function () {
      var el = document.getElementById(id);
      if (el && el.focus) { try { el.focus(); if (el.select && el.tagName === 'INPUT' && el.type === 'text') el.select(); } catch (e) { /* ignore */ } }
    });
  }

  function openLogin(manual) {
    state.menuOpen = false; state.menuView = 'main'; state.readingSettingsOpen = false;
    state.overlay = 'login';
    state.login = defaultLogin(!!manual);
    state.login.phase = manual ? 'manual' : 'loading';
    loginToken++;
    stopLoginTimers();
    loginPollBusy = false;
    renderOverlay();
    if (manual) { focusEl('cookieInput'); return; }
    startQr();
  }

  function closeLogin() {
    loginToken++;
    stopLoginTimers();
    loginPollBusy = false;
    state.overlay = null;
    state.login = defaultLogin(false);
    renderOverlay();
  }

  function startQr() {
    stopLoginTimers();
    loginPollBusy = false;
    var token = ++loginToken;
    var l = state.login;
    l.manual = false;
    l.phase = 'loading'; l.qrDataUrl = ''; l.message = '正在生成二维码…'; l.remaining = 0; l.error = ''; l.busy = false; l.done = false; l.state = '';
    if (state.overlay !== 'login') return;
    renderOverlay();
    invoke('startQrLogin').then(function (res) {
      if (token !== loginToken || state.overlay !== 'login') return;
      l.phase = 'qr';
      l.qrDataUrl = (res && res.qrDataUrl) || '';
      l.remaining = num(res && res.remainingSeconds) || 120;
      l.message = '请使用小黑盒 App 扫码';
      l.state = 'waiting';
      l.done = false;
      renderOverlay();
      pollLoginOnce(token);
      loginPollTimer = setInterval(function () { pollLoginOnce(token); }, 2000);
      loginCountdownTimer = setInterval(function () {
        if (token !== loginToken || state.overlay !== 'login' || state.login !== l) return;
        if (l.phase !== 'qr' || l.done) return;
        if (l.remaining > 0) { l.remaining -= 1; updateLoginStatusDom(); }
      }, 1000);
    }).catch(function (e) {
      if (token !== loginToken || state.overlay !== 'login') return;
      l.phase = 'error';
      l.message = '获取二维码失败：' + (e.message || '未知错误');
      renderOverlay();
    });
  }

  function pollLoginOnce(token) {
    if (loginPollBusy || token !== loginToken || state.overlay !== 'login') return;
    var l = state.login;
    if (l.manual || l.phase !== 'qr' || l.done) return;
    loginPollBusy = true;
    invoke('pollQrLogin').then(function (res) {
      if (token !== loginToken || state.overlay !== 'login' || state.login !== l) return;
      if (res && res.remainingSeconds !== undefined) l.remaining = num(res.remainingSeconds);
      var st = res && res.state;
      if (st === 'success') {
        l.done = true; l.phase = 'success'; l.nickname = (res && res.nickname) || '';
        l.message = l.nickname ? '登录成功，欢迎你，' + l.nickname + '！' : '登录成功！';
        stopLoginTimers();
        updateLoginStatusDom();
        setTimeout(function () {
          if (state.overlay === 'login' && state.login === l && l.done) {
            closeLogin();
            onLoggedIn();
          }
        }, 900);
      } else if (st === 'expired' || st === 'failed') {
        l.done = true; l.state = st;
        l.message = (res && res.message) || (st === 'expired' ? '二维码已过期' : '扫码登录失败');
        stopLoginPoll();
        updateLoginStatusDom();
      } else {
        l.state = st || 'waiting';
        if (res && res.message) l.message = res.message;
        updateLoginStatusDom();
      }
    }).catch(function (e) {
      if (token === loginToken && state.overlay === 'login' && state.login === l) {
        l.message = '状态查询失败，将自动重试：' + (e.message || '未知错误');
        updateLoginStatusDom();
      }
    }).finally(function () {
      loginPollBusy = false;
    });
  }

  function switchLoginManual() {
    stopLoginPoll();
    state.login.manual = true;
    state.login.error = '';
    state.login.busy = false;
    renderOverlay();
    focusEl('cookieInput');
  }

  function loginBackToQr() {
    stopLoginTimers();
    state.login.manual = false;
    state.login.error = '';
    renderOverlay();
    startQr();
  }

  function submitCookieLogin() {
    var l = state.login;
    if (l.busy) return;
    var cookie = String(l.cookieInput || '').trim();
    if (!cookie) { l.error = '请先粘贴 Cookie'; renderOverlay(); focusEl('cookieInput'); return; }
    l.busy = true; l.error = '';
    renderOverlay();
    var token = loginToken;
    invoke('submitCookie', { cookie: cookie }).then(function (res) {
      if (token !== loginToken) return;
      l.busy = false;
      closeLogin();
      if (res && res.warning) setToast(res.warning, 3200); else setToast('登录成功！');
      onLoggedIn();
    }).catch(function (e) {
      if (token !== loginToken) return;
      l.busy = false;
      l.error = e.message || '登录失败';
      renderOverlay();
      focusEl('cookieInput');
    });
  }

  function onLoggedIn() {
    invoke('init').then(function (data) {
      applyInit(data);
    }).catch(function () { /* ignore */ }).then(function () {
      if (state.view === 'detail') { refreshCurrentPost(); return; }
      state.feed = defaultFeed(); state.topics = defaultTopics(); state.favourites = defaultFavourites();
      state.messages = { section: 'comment', pages: {} }; state.topicView = null;
      state.loggedIn = true;
      render();
      loadMode(state.mode, true);
    });
  }

  // ───────────────────────────── 事件委托 ─────────────────────────────

  function closeMenuState() { state.menuOpen = false; state.menuView = 'main'; }

  function openUrlFromInput() {
    var raw = String(state.urlInput || '').trim();
    if (!raw) { setToast('请输入帖子链接或帖子 ID'); return; }
    var id = '';
    var m = raw.match(/\/link\/([a-zA-Z0-9]+)/);
    if (m) id = m[1];
    else if (/^[a-zA-Z0-9]+$/.test(raw)) id = raw;
    if (!id) { setToast('无法解析帖子 ID'); return; }
    closeMenuState();
    state.urlInput = '';
    state.view = 'list';
    render();
    openPost(id);
  }

  function handleSetSetting(el) {
    var key = el.getAttribute('data-key');
    if (key === 'theme') {
      var theme = el.getAttribute('data-value');
      if (theme === 'auto' || theme === 'dark' || theme === 'light') setSetting('theme', theme);
      return;
    }
    if (['showImages', 'stealthMode', 'minimalMode', 'notifyEnabled'].indexOf(key) >= 0) {
      setSetting(key, !state.settings[key]);
    }
  }

  function onClick(e) {
    var target = e.target;
    if (!target || !target.closest) return;
    var actionEl = target.closest('[data-action]');
    if (!actionEl) {
      if (target.closest('.menu-panel') || target.closest('.reading-pop') || target.closest('.login-card')) return;
      if (state.menuOpen) { closeMenuState(); render(); return; }
      if (state.readingSettingsOpen) { state.readingSettingsOpen = false; render(); return; }
      return;
    }
    var action = actionEl.getAttribute('data-action');
    if (actionEl.tagName === 'A') e.preventDefault();

    switch (action) {
      case 'toggleMenu':
        state.menuOpen = !state.menuOpen; state.menuView = 'main'; state.readingSettingsOpen = false; render();
        break;
      case 'closeMenu':
        closeMenuState(); render();
        break;
      case 'menuHistory':
        state.menuView = 'history'; render();
        break;
      case 'menuOpenUrl':
        state.menuView = 'openUrl'; state.urlInput = ''; render(); focusEl('openUrlInput');
        break;
      case 'menuBack':
        state.menuView = 'main'; render();
        break;
      case 'openUrlGo':
        openUrlFromInput();
        break;
      case 'openHistoryPost': {
        var historyId = actionEl.getAttribute('data-id');
        closeMenuState();
        state.view = 'list';
        render();
        openPost(historyId);
        break;
      }
      case 'continueReading':
        closeMenuState();
        if (state.lastPostId) { render(); openPost(String(state.lastPostId)); }
        else { render(); setToast('暂无可继续阅读的帖子'); }
        break;
      case 'setSetting':
        handleSetSetting(actionEl);
        break;
      case 'openSettings':
        closeMenuState(); render();
        invoke('openSettings').catch(function () { /* ignore */ });
        break;
      case 'login':
        openLogin(false);
        break;
      case 'loginManual':
        if (state.overlay === 'login') switchLoginManual(); else openLogin(true);
        break;
      case 'logout':
        doLogout();
        break;
      case 'toggleSearch':
        state.view = 'list'; state.search.active = true; state.search.input = state.search.query || ''; state.topicView = null;
        closeMenuState(); state.readingSettingsOpen = false;
        render();
        focusEl('searchInput');
        break;
      case 'exitSearch':
        searchToken++;
        state.search = defaultSearch();
        render();
        loadMode(state.mode, false);
        break;
      case 'doSearch':
        performSearch();
        break;
      case 'retrySearch':
        performSearch(state.search.query);
        break;
      case 'refresh':
      case 'retryPost':
        refreshCurrent();
        break;
      case 'switchMode':
        switchMode(actionEl.getAttribute('data-mode'));
        break;
      case 'openTopic':
        openTopic(parseInt(actionEl.getAttribute('data-topic-id'), 10) || 0,
          actionEl.getAttribute('data-name') || '', actionEl.getAttribute('data-hot') || '');
        break;
      case 'backToTopics':
        state.topicView = null; render();
        break;
      case 'retryTopic':
        loadTopicPosts(false);
        break;
      case 'loadMoreTopics':
        loadTopicPosts(true);
        break;
      case 'loadMoreFeed':
        loadFeed(false);
        break;
      case 'loadMoreSearch':
        loadMoreSearch();
        break;
      case 'loadMoreFavourites':
        loadFavourites(false);
        break;
      case 'switchMessageSection': {
        var section = actionEl.getAttribute('data-section') || 'comment';
        state.messages.section = section;
        render();
        loadMessageSection(section, false);
        break;
      }
      case 'loadMoreMessages':
        loadMessageSection(state.messages.section || 'comment', false);
        break;
      case 'retryMessages':
        loadMessageSection(state.messages.section || 'comment', true);
        break;
      case 'openPost': {
        var postId = actionEl.getAttribute('data-id');
        openPost(postId);
        break;
      }
      case 'goBack':
        if (state.view === 'detail') goBackPost();
        break;
      case 'goForward':
        if (state.view === 'detail') goForwardPost();
        break;
      case 'toList':
        closeMenuState(); state.readingSettingsOpen = false; state.view = 'list'; searchToken++;
        state.search = defaultSearch();
        render();
        loadMode(state.mode, false);
        break;
      case 'toggleImages':
        setSetting('showImages', !state.settings.showImages);
        break;
      case 'toggleFavourite':
        toggleFavouriteDetail();
        break;
      case 'copyLink':
        copyCurrentLink();
        break;
      case 'openInBrowser':
        openPostInBrowser();
        break;
      case 'jumpComments': {
        var sectionEl = document.getElementById('commentsSection');
        if (sectionEl && sectionEl.scrollIntoView) sectionEl.scrollIntoView({ behavior: 'smooth', block: 'start' });
        break;
      }
      case 'toggleReadingSettings':
        state.readingSettingsOpen = !state.readingSettingsOpen; render();
        break;
      case 'loadReplies':
        loadReplies(actionEl.getAttribute('data-root') || '');
        break;
      case 'loadMoreComments':
        loadMoreComments();
        break;
      /* 图片显示/隐藏（正文与评论内） */
      case 'toggle-image': {
        var slot = actionEl.closest('.img-slot');
        if (slot) showImageSlot(slot);
        break;
      }
      case 'image-click': {
        var shownSlot = actionEl.closest('.img-slot');
        if (!shownSlot) break;
        if (state.settings.showImages) openViewerForSlot(shownSlot);   // 开启“直接显示图片”时，点击图片打开预览（原版行为）
        else hideImageSlot(shownSlot);                                 // 默认模式：点击已显示的图片 → 再次隐藏
        break;
      }
      case 'preview-image': {
        var previewSlot = actionEl.closest('.img-slot');
        if (previewSlot) openViewerForSlot(previewSlot);
        break;
      }
      /* 图片预览（查看器） */
      case 'viewer-close':
        closeViewer();
        break;
      case 'viewer-toggle':
        if (!state.viewer.open) break;
        state.viewer.shown = true; state.viewer.status = ''; renderViewer();
        break;
      case 'viewer-image':
        if (!state.viewer.open) break;
        state.viewer.shown = false; state.viewer.status = ''; renderViewer();
        break;
      case 'viewer-prev':
        viewerStep(-1);
        break;
      case 'viewer-next':
        viewerStep(1);
        break;
      case 'viewer-original':
        viewerLoadOriginal();
        break;
      /* 登录弹层 */
      case 'loginRefresh':
        startQr();
        break;
      case 'loginBackToQr':
        loginBackToQr();
        break;
      case 'loginCancel':
        closeLogin();
        break;
      case 'submitCookie':
        submitCookieLogin();
        break;
      case 'open-link': {
        var href = actionEl.getAttribute('href');
        if (isHttpUrl(href)) invoke('openBrowser', { url: href }).catch(function () { /* ignore */ });
        break;
      }
      case 'openCommentPost': {
        var commentPostIdValue = actionEl.getAttribute('data-id');
        if (commentPostIdValue) openPost(commentPostIdValue);
        break;
      }
      default:
        break;
    }
  }

  function onInput(e) {
    var t = e.target;
    if (!t) return;
    if (t.id === 'searchInput') {
      state.search.input = t.value;
    } else if (t.id === 'cookieInput') {
      state.login.cookieInput = t.value;
    } else if (t.id === 'openUrlInput') {
      state.urlInput = t.value;
    } else if (t.id === 'imgScale') {
      var v = parseInt(t.value, 10);
      if (!isFinite(v)) v = 30;
      v = Math.max(5, Math.min(100, v));
      state.imgScale = v;
      try { localStorage.setItem('hb_img', String(v)); } catch (err) { /* ignore */ }
      document.documentElement.style.setProperty('--img-scale', String(v / 100));
      var label = document.getElementById('imgScaleLabel');
      if (label) label.textContent = v + '%';
    }
  }

  function onKeydown(e) {
    var target = e.target;
    var tag = target && target.tagName ? String(target.tagName).toLowerCase() : '';
    var isTyping = tag === 'input' || tag === 'textarea';

    if (e.key === 'Escape') {
      if (state.viewer.open) { e.preventDefault(); closeViewer(); return; }
      if (state.overlay === 'login') { e.preventDefault(); closeLogin(); return; }
      if (state.menuOpen) { e.preventDefault(); closeMenuState(); render(); return; }
      if (state.readingSettingsOpen) { e.preventDefault(); state.readingSettingsOpen = false; render(); return; }
      return;
    }
    if (state.viewer.open && !isTyping) {
      if (e.key === 'ArrowLeft') { e.preventDefault(); viewerStep(-1); }
      else if (e.key === 'ArrowRight') { e.preventDefault(); viewerStep(1); }
      return;
    }
    if (!isTyping && (e.key === 'Enter' || e.key === ' ') && target && target.getAttribute
        && target.getAttribute('data-action') === 'openCommentPost') {
      e.preventDefault();
      target.click();
      return;
    }
    if (isTyping && e.key === 'Enter') {
      if (target.id === 'searchInput') { e.preventDefault(); performSearch(target.value); }
      else if (target.id === 'openUrlInput') { e.preventDefault(); openUrlFromInput(); }
      else if (target.id === 'cookieInput' && (e.ctrlKey || e.metaKey)) { e.preventDefault(); submitCookieLogin(); }
    }
  }

  // ───────────────────────────── 启动 ─────────────────────────────

  var booted = false;

  async function start() {
    try {
      var saved = parseInt(localStorage.getItem('hb_img') || '30', 10);
      if (isFinite(saved)) state.imgScale = Math.max(5, Math.min(100, saved));
    } catch (e) { /* ignore */ }
    var app = document.getElementById('app');
    if (app) app.innerHTML = '<div class="loading-state" style="padding-top:40px"><span class="spinner"></span><span>正在启动 HeyBox…</span></div>';
    try {
      var data = await invoke('init');
      applyInit(data);
      state.ready = true;
      render();
      if (state.loggedIn) loadMode(state.mode, false);
    } catch (e) {
      if (app) app.innerHTML = '<div class="error-state" style="padding-top:40px"><div>初始化失败：' + esc(e.message || '未知错误') + '</div></div>';
    }
  }

  window.__heyboxReceive = handleIncoming;
  window.__heyboxBoot = function () {
    if (booted) return;
    booted = true;
    start();
  };

  document.addEventListener('click', onClick);
  document.addEventListener('input', onInput);
  document.addEventListener('keydown', onKeydown);
  document.addEventListener('error', function (e) {
    var t = e.target;
    if (t && t.id === 'viewerImage') {
      state.viewer.status = '图片加载失败，可切换图片或重试原图';
      var el = document.getElementById('viewerStatus');
      if (el) el.textContent = state.viewer.status;
    }
    if (t && t.classList && t.classList.contains('comment-game-icon')) {
      var wrap = t.parentElement;
      if (wrap) wrap.classList.add('is-broken');
    }
  }, true);
})();
