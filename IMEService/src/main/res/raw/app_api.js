/* ============================================================
 * 小盒精灵 Web 控制端 —— 接口层（services）
 * 统一：请求超时、错误提示、响应解析；所有页面通过本文件访问后端，
 * 组件不直接拼 URL。全局挂载 window.tvApi 与 window.tvApiMixin。
 * ============================================================ */
(function (global) {
  'use strict';

  var TIMEOUT = 30000; // 普通请求 30 秒
  var NET_MSG = '无法连接电视，请确认已连接同一 Wi-Fi 且电视上的小盒精灵正在运行';

  /** 轻量提示（UI 层可覆盖，默认用 Element Plus） */
  var toast = {
    ok: function (m) { try { ElementPlus.ElMessage.success(m); } catch (e) { console.log(m); } },
    warn: function (m) { try { ElementPlus.ElMessage.warning(m); } catch (e) { console.log(m); } },
    err: function (m) { try { ElementPlus.ElMessage.error(m); } catch (e) { console.log(m); } }
  };

  function buildQuery(params) {
    if (!params) return '';
    var parts = [];
    Object.keys(params).forEach(function (k) {
      var v = params[k];
      if (v === undefined || v === null) return;
      parts.push(encodeURIComponent(k) + '=' + encodeURIComponent(v));
    });
    return parts.length ? ('?' + parts.join('&')) : '';
  }

  /** 请求：options = {method, params, form, timeout, raw} */
  function request(url, options) {
    options = options || {};
    var method = (options.method || 'GET').toUpperCase();
    var timeout = options.timeout || TIMEOUT;
    var controller = null;
    var timer = null;
    var fetchOpts = { method: method, credentials: 'same-origin' };

    if (method === 'GET') {
      url = url + buildQuery(options.params);
    } else if (options.form) {
      // FormData（文件上传）：浏览器自动设置 Content-Type
      fetchOpts.body = options.form;
    } else {
      var usp = new URLSearchParams();
      Object.keys(options.params || {}).forEach(function (k) {
        var v = options.params[k];
        if (v !== undefined && v !== null) usp.append(k, String(v));
      });
      fetchOpts.body = usp.toString();
      fetchOpts.headers = { 'Content-Type': 'application/x-www-form-urlencoded; charset=UTF-8' };
    }

    if (typeof AbortController !== 'undefined') {
      controller = new AbortController();
      fetchOpts.signal = controller.signal;
    }
    timer = setTimeout(function () {
      if (controller) { try { controller.abort(); } catch (e) {} }
    }, timeout);

    return fetch(url, fetchOpts).then(function (resp) {
      clearTimeout(timer);
      if (!resp.ok) {
        throw new Error('服务器返回错误（' + resp.status + '）');
      }
      return resp.text();
    }, function (err) {
      clearTimeout(timer);
      if (err && err.name === 'AbortError') {
        throw new Error('请求超时，请稍后重试');
      }
      throw new Error(NET_MSG);
    }).then(function (text) {
      return options.raw ? text : parseSmart(text);
    });
  }

  /** 先按 JSON 解析，失败则返回原文本 */
  function parseSmart(text) {
    if (text === undefined || text === null) return null;
    var t = String(text).trim();
    if (t === '') return '';
    if (t.charAt(0) === '{' || t.charAt(0) === '[') {
      try { return JSON.parse(t); } catch (e) { return t; }
    }
    return t;
  }

  /** 统一“请求 + 失败提示”，返回 Promise（失败时 resolve(null)，不抛未捕获异常） */
  function call(url, options, silent) {
    return request(url, options).then(function (data) {
      return data;
    }, function (err) {
      if (!silent) toast.err(err.message || NET_MSG);
      return null;
    });
  }

  /** 便捷：GET/POST 返回已解析数据（失败不抛） */
  function get(url, params, options) {
    var o = Object.assign({ method: 'GET', params: params }, options || {});
    return call(url, o, o.silent);
  }
  function post(url, params, options) {
    var o = Object.assign({ method: 'POST', params: params }, options || {});
    return call(url, o, o.silent);
  }
  function postForm(url, formData, options) {
    var o = Object.assign({ method: 'POST', form: formData }, options || {});
    return call(url, o, o.silent);
  }

  /** 下载/流式文件地址 */
  function fileDownloadUrl(path) {
    // 路径需按 '/' 分段 encodeURIComponent（整串编码会把 '/' 变成 %2F 导致后端匹配失败）
    var segs = String(path == null ? '' : path).split('/');
    for (var i = 0; i < segs.length; i++) { segs[i] = encodeURIComponent(segs[i]); }
    return '/file/download/' + segs.join('/');
  }
  function fileDirUrl(path) {
    return '/file/dir/' + encodeURIComponent(path || '');
  }

  /** 通用工具 */
  function formatSize(size) {
    size = Number(size) || 0;
    if (size < 1024) return size + ' B';
    if (size < 1024 * 1024) return (size / 1024).toFixed(1) + ' KB';
    if (size < 1024 * 1024 * 1024) return (size / (1024 * 1024)).toFixed(1) + ' MB';
    return (size / (1024 * 1024 * 1024)).toFixed(2) + ' GB';
  }
  function formatTime(ts) {
    if (!ts) return '尚未更新';
    try { return new Date(ts).toLocaleString(); } catch (e) { return String(ts); }
  }
  function formatClock(ts) {
    if (!ts) return '';
    try { return new Date(ts).toLocaleTimeString(); } catch (e) { return ''; }
  }

  /** 全局状态（跨 Tab 共享：是否使用系统播放器、版本等） */
  var store = Vue.reactive({
    version: '',
    hasNewVersion: '',
    newVersionUrl: '',
    useSystem: false,
    playState: { isPlaying: false, lastPlayUrl: '', lastPlayError: '', lastPlayErrorTime: 0 },
    activeTab: 'controls',
    mouseServiceEnabled: false
  });

  /** 通用 Vue 混入：组件内可用 this.$toast / this.$api */
  var mixin = {
    methods: {
      $toast(type, msg) { (toast[type] || toast.ok)(msg); },
      $apiGet: get,
      $apiPost: post,
      $apiPostForm: postForm,
      $formatSize: formatSize,
      $formatTime: formatTime,
      $formatClock: formatClock
    }
  };

  // 播放器偏好持久化（与旧版 cookie 兼容）
  (function restorePrefs() {
    try {
      store.useSystem = document.cookie.indexOf('playUseSystem=1') !== -1;
    } catch (e) { store.useSystem = false; }
  })();

  global.tvApi = {
    request: request, call: call, get: get, post: post, postForm: postForm,
    fileDownloadUrl: fileDownloadUrl, fileDirUrl: fileDirUrl,
    formatSize: formatSize, formatTime: formatTime, formatClock: formatClock,
    toast: toast, store: store, mixin: mixin, NET_MSG: NET_MSG,
    // 后端地址常量
    urls: {
      version: '/version', sdcardStat: '/sdcard_stat', clearCache: '/clearCache',
      apps: '/apps', run: '/run', uninstall: '/uninstall', runSystem: '/runSystem',
      upload: '/upload', fileUpload: '/file/upload', fileInstall: '/file/install',
      key: '/key', keydown: '/keydown', keyup: '/keyup', text: '/text',
      play: '/play', playStop: '/playStop', changePlayFFI: '/changePlayFFI',
      tv: '/tv.txt', torrentData: '/torrent/data', torrentUpload: '/torrent/upload', torrentPlay: '/torrent/play',
      movieSources: '/movie/sources', movieSearch: '/movie/search', movieDetail: '/movie/detail',
      moviePlayState: '/movie/playState', movieToggle: '/movie/toggleSource',
      movieRemove: '/movie/removeSource', movieAdd: '/movie/addSource',
      movieUpdate: '/movie/updateSources', movieReseed: '/movie/reseed',
      liveSources: '/live/sources', liveBackups: '/live/backups', liveApply: '/live/apply',
      liveRestore: '/live/restore', liveAdd: '/live/addSource', liveRemove: '/live/removeSource',
      liveMerge: '/live/merge',
      browserMenu: '/browser/menu', browserOpen: '/browser/open', browserCookieClear: '/browser/cookieClear',
      browserPlugins: '/browser/plugins', browserRepos: '/browser/repos', browserInstallLocal: '/browser/installLocal',
      browserCatalogRefresh: '/browser/catalog/refresh', browserCatalogStatus: '/browser/catalog/status', browserCatalogSearch: '/browser/catalog/search',
      browserDebug: '/browser/debug', browserDebugSource: '/browser/debug/source', browserDebugClear: '/browser/debug/clear', browserWebviewForceStop: '/browser/webview/forceStop', browserWebviewRebuild: '/browser/webview/rebuild', browserWebviewDrmProbe: '/browser/webview/drmProbe', browserWebviewEval: '/browser/webview/eval', browserWebviewKernelProbe: '/browser/webview/kernelProbe', browserWebviewKernel: '/browser/webview/kernel', browserWebviewKernelCatalog: '/browser/webview/kernel/catalog', browserWebviewKernelInstallLocal: '/browser/webview/kernel/installLocal', browserWebviewKernelDownload: '/browser/webview/kernel/download', browserWebviewKernelDownloadCancel: '/browser/webview/kernel/downloadCancel', browserWebviewKernelDelete: '/browser/webview/kernel/delete', browserWebviewKernelActivate: '/browser/webview/kernel/activate', browserWebviewKernelClear: '/browser/webview/kernel/clear', browserWebviewRestart: '/browser/webview/restart', browserSettings: '/browser/settings', browserResolve: '/browser/resolve',
      mouseStatus: '/mouse/status', mouseMove: '/mouse/move', mouseClick: '/mouse/click',
      mouseScroll: '/mouse/scroll', mouseSwipeUp: '/mouse/swipeup', mouseSwipeDown: '/mouse/swipedown',
      mouseLongClick: '/mouse/longclick', mouseOpenAccessibility: '/mouse/openAccessibility'
    }
  };
})(window);
