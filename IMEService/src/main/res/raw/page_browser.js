/* ============================================================
 * 小盒精灵 Web 控制端 —— 网页视频页（频道视图 / 插件管理）
 * 频道由已安装插件合并提供；插件管理支持仓库源、安装/更新/启停/卸载/排序、
 * 检查更新、本地 zip 上传与清单 URL 安装、清除登录态。
 * ============================================================ */
(function (global) {
  'use strict';
  var Vue = global.Vue;
  var api = global.tvApi;
  var UI = global.tvUi;
  var ref = Vue.ref, computed = Vue.computed, onMounted = Vue.onMounted;

  var AUTO_NEXT_KEY = 'tvBrowserAutoNext';
  var SEARCH_RENDER_LIMIT = 200;

  function loadAutoNext() {
    try {
      var v = window.localStorage.getItem(AUTO_NEXT_KEY);
      return v === null ? true : v === '1';
    } catch (e) { return true; }
  }
  function saveAutoNext(v) {
    try { window.localStorage.setItem(AUTO_NEXT_KEY, v ? '1' : '0'); } catch (e) { }
  }
  function isOk(d) {
    return !!d && (d.code === 'ok' || d.code === 0 || d.code === '0');
  }
  function msgOf(d, fallback) {
    return (d && (d.msg || d.message)) || fallback || '未知错误';
  }
  function confirmBox(message, title) {
    try {
      var EP = global.ElementPlus;
      if (EP && EP.ElMessageBox) {
        return EP.ElMessageBox.confirm(message, title || '请确认', {
          type: 'warning', confirmButtonText: '确定', cancelButtonText: '取消'
        });
      }
    } catch (e) { }
    return Promise.resolve();
  }

  var BrowserPage = Vue.defineComponent({
    name: 'BrowserPage',
    components: { TvPageHead: UI.TvPageHead, TvCard: UI.TvCard, TvIcon: UI.TvIcon, TvEmpty: UI.TvEmpty, TvPill: UI.TvPill, TvActionBtn: UI.TvActionBtn },
    setup: function () {
      var view = ref('channels');           // channels | plugins

      // ---------- 频道视图状态
      var menu = ref({ data: [], categories: [] });
      var menuLoaded = ref(false);
      var menuLoading = ref(false);
      var menuError = ref('');
      var activeTag = ref('');
      var activeCat = ref('');
      var search = ref('');
      var autoNext = ref(loadAutoNext());
      var uaMode = ref('mobile');
      var openBusy = ref(false);
      var groupRefreshing = ref(false);
      var groupRefreshError = ref('');
      var groupSearch = ref('');
      var groupSearchBusy = ref(false);
      var groupSearchError = ref('');
      var groupSearchItems = ref([]);
      var groupSearchKeyword = ref('');

      // ---------- 插件管理状态
      var pluginsData = ref({ installed: [], repos: [], menu: null });
      var pluginsLoaded = ref(false);
      var pluginsLoading = ref(false);
      var pluginsError = ref('');
      var reposList = ref([]);
      var updates = ref([]);
      var updatesChecked = ref(false);
      var updatesBusy = ref(false);
      var pluginBusy = ref('');
      var repoBusy = ref(false);
      var repoBusyId = ref('');
      var repoUrl = ref('');
      var repoName = ref('');
      var uninstallDeleteData = ref(false);
      var localFile = ref(null);
      var localFileName = ref('');
      var localFileSize = ref('');
      var localFileInput = ref(null);
      var localUrl = ref('');
      var localZipBusy = ref(false);
      var localUrlBusy = ref(false);
      var clearCookieUrl = ref('');
      var clearCookieBusy = ref(false);
      var debugLogs = ref([]);
      var debugLoading = ref(false);
      var debugError = ref('');
      var debugTimer = null;
      var forceStopBusy = ref(false);
      var rebuildBusy = ref(false);
      var drmProbeBusy = ref(false);
      var drmProbeText = ref('');
      var drmProbeError = ref('');
      var evalJsCode = ref('');
      var evalJsBusy = ref(false);
      var evalJsError = ref('');
      var evalJsResult = ref('');
      var kernelProbeBusy = ref(false);
      var kernelProbeText = ref('');
      var kernelProbeError = ref('');
      var kernelState = ref(null);
      var kernelCatalog = ref([]);
      var kernelCatalogBusy = ref(false);
      var kernelCatalogError = ref('');
      var kernelBusyId = ref('');
      var kernelUninstallBusy = ref('');
      var kernelLocalFile = ref(null);
      var kernelLocalFileName = ref('');
      var kernelLocalInput = ref(null);
      var kernelLocalBusy = ref(false);
      var kernelDownloadBusy = ref('');
      var kernelDownloadRead = ref(0);
      var kernelDownloadTotal = ref(0);
      var kernelRestartBusy = ref(false);
      var kernelDownloadTimer = null;
      // 刷新页面后恢复下载轮询的标记：结束时用 lastDownload 提示一次
      var kernelDownloadResumed = false;

      var groups = computed(function () {
        return (menu.value && menu.value.data) || [];
      });
      // 分类清单：优先菜单顶层 categories，没有时从分组 category 自动收集
      var categories = computed(function () {
        var out = [];
        var seen = {};
        var add = function (tag, name) {
          if (!tag || seen[tag]) return;
          seen[tag] = true;
          out.push({ tag: tag, name: name || tag });
        };
        var cats = (menu.value && menu.value.categories) || [];
        cats.forEach(function (c) { add(c.tag, c.name); });
        groups.value.forEach(function (g) { if (g.category) add(g.category, g.category); });
        return out;
      });
      var categoryGroups = computed(function () {
        if (!activeCat.value) return groups.value;
        return groups.value.filter(function (g) { return (g.category || '') === activeCat.value; });
      });
      var catGroupCounts = computed(function () {
        var out = {};
        groups.value.forEach(function (g) {
          var c = g.category || '';
          out[c] = (out[c] || 0) + 1;
        });
        return out;
      });
      var activeGroup = computed(function () {
        var list = categoryGroups.value;
        if (!list.length) return null;
        var found = null;
        for (var i = 0; i < list.length; i++) {
          if (list[i].tag === activeTag.value) { found = list[i]; break; }
        }
        return found || list[0];
      });
      var searchHits = computed(function () {
        var kw = (search.value || '').trim().toLowerCase();
        if (!kw) return [];
        var out = [];
        groups.value.forEach(function (g) {
          (g.vods || []).forEach(function (v) {
            var n = (v.name || '').toLowerCase();
            if (n.indexOf(kw) !== -1) out.push({ group: g, vod: v });
          });
        });
        return out;
      });
      var searchTruncated = computed(function () {
        return searchHits.value.length > SEARCH_RENDER_LIMIT;
      });
      var searchShown = computed(function () {
        return searchHits.value.slice(0, SEARCH_RENDER_LIMIT);
      });

      var installedPlugins = computed(function () {
        return (pluginsData.value && pluginsData.value.installed) || [];
      });
      var catalogRepos = computed(function () {
        return (pluginsData.value && pluginsData.value.repos) || [];
      });
      var updateMap = computed(function () {
        var map = {};
        (catalogRepos.value || []).forEach(function (repo) {
          (repo.plugins || []).forEach(function (p) {
            if (p && p.id && p.installed && !p.installedFromOther && p.hasUpdate) {
              map[p.id] = p.version || '';
            }
          });
        });
        (updates.value || []).forEach(function (u) {
          if (u && u.id && u.version) map[u.id] = u.version;
        });
        return map;
      });

      function applyMenu(data) {
        if (!data || !Array.isArray(data.data)) return false;
        menu.value = data;
        menuLoaded.value = true;
        var cats = categories.value;
        var catExists = false;
        for (var i = 0; i < cats.length; i++) {
          if (cats[i].tag === activeCat.value) { catExists = true; break; }
        }
        if (!catExists) {
          activeCat.value = cats.length ? cats[0].tag : '';
          activeTag.value = '';
        }
        var list = categoryGroups.value;
        var tagExists = false;
        for (var j = 0; j < list.length; j++) {
          if (list[j].tag === activeTag.value) { tagExists = true; break; }
        }
        if (!tagExists) activeTag.value = list.length ? list[0].tag : '';
        return true;
      }

      function loadMenu() {
        menuLoading.value = true;
        menuError.value = '';
        api.get(api.urls.browserMenu, null, { timeout: 30000 }).then(function (data) {
          menuLoading.value = false;
          if (!data || !Array.isArray(data.data)) {
            menuError.value = '读取频道菜单失败，请稍后重试';
            return;
          }
          applyMenu(data);
          var ag = activeGroup.value;
          if (ag && shouldRefreshGroup(ag)) refreshGroup(ag, false);
        });
      }

      function selectCategory(tag) {
        activeCat.value = tag;
        activeTag.value = '';
        clearGroupSearch();
        var first = categoryGroups.value[0];
        if (first) activeTag.value = first.tag;
      }
      function categoryName(tag) {
        for (var i = 0; i < categories.value.length; i++) {
          if (categories.value[i].tag === tag) return categories.value[i].name;
        }
        return tag || '未分类';
      }
      function shouldRefreshGroup(g) {
        if (!g || !g.dynamic) return false;
        var fetched = Number(g.fetchedAt || 0);
        if (!fetched || g.stale) return true;
        var ttl = Number(g.ttlSec || 0);
        var expired = ttl <= 0 || (Date.now() - fetched) > ttl * 1000;
        return expired && g.refreshOnOpen !== false;
      }
      var pendingRefresh = null;
      function refreshGroup(g, force) {
        if (!g || !g.dynamic) return;
        if (groupRefreshing.value) { pendingRefresh = { g: g, force: force }; return; }
        groupRefreshing.value = true;
        groupRefreshError.value = '';
        function finish() {
          groupRefreshing.value = false;
          var next = pendingRefresh;
          pendingRefresh = null;
          if (next) refreshGroup(next.g, next.force);
        }
        api.post(api.urls.browserCatalogRefresh, {
          pluginId: g.pluginId || '', groupId: g.groupId || '', force: force ? 'true' : 'false'
        }, { timeout: 40000, silent: true }).then(function (d) {
          if (!d) { groupRefreshError.value = '刷新失败，请重试'; finish(); return; }
          if (d.code === 'ok') {
            g.vods = d.items || [];
            g.fetchedAt = d.fetchedAt || Date.now();
            g.stale = false;
            g.error = '';
            finish();
            return;
          }
          groupRefreshError.value = d.msg || '刷新失败，请重试';
          if (Array.isArray(d.items)) g.vods = d.items;
          loadMenu();
          finish();
        });
      }
      function selectTag(tag) {
        activeTag.value = tag;
        search.value = '';
        clearGroupSearch();
        var g = activeGroup.value;
        if (g && shouldRefreshGroup(g)) refreshGroup(g, false);
      }

      function clearGroupSearch() {
        groupSearch.value = '';
        groupSearchItems.value = [];
        groupSearchKeyword.value = '';
        groupSearchError.value = '';
        groupSearchBusy.value = false;
      }

      function doGroupSearch() {
        var g = activeGroup.value;
        if (!g || !g.searchable) return;
        var kw = (groupSearch.value || '').trim();
        if (!kw) { clearGroupSearch(); return; }
        groupSearchBusy.value = true;
        groupSearchError.value = '';
        api.get(api.urls.browserCatalogSearch, {
          pluginId: g.pluginId || '', groupId: g.groupId || '', wd: kw
        }, { timeout: 40000, silent: true }).then(function (d) {
          groupSearchBusy.value = false;
          if (!d || (d.code !== 'ok' && d.code !== 0 && d.code !== '0')) {
            groupSearchError.value = '搜索失败：' + msgOf(d, '未知错误');
            return;
          }
          groupSearchItems.value = Array.isArray(d.items) ? d.items : [];
          groupSearchKeyword.value = kw;
        });
      }

      function openChannel(vod, group) {
        if (!vod || !vod.url) return;
        var pid = vod.pluginId || (group && group.pluginId) || '';
        openBusy.value = true;
        api.post(api.urls.browserOpen, {
          name: vod.name || '',
          url: vod.url,
          pluginId: pid,
          itemId: vod.id || vod.url || '',
          autoNext: autoNext.value ? 'true' : 'false'
        }).then(function (d) {
          openBusy.value = false;
          if (!d) return;
          if (isOk(d)) api.toast.ok('已发送到电视打开：' + (vod.name || ''));
          else api.toast.err('打开失败：' + msgOf(d, '未知错误'));
        });
      }

      function openLogin(vod, group) {
        if (!vod || !vod.loginUrl) return;
        var pid = vod.pluginId || (group && group.pluginId) || '';
        openBusy.value = true;
        api.post(api.urls.browserOpen, {
          name: (vod.name || '') + ' 登录',
          url: vod.loginUrl,
          pluginId: pid,
          autoNext: 'false'
        }).then(function (d) {
          openBusy.value = false;
          if (!d) return;
          if (isOk(d)) api.toast.ok('已打开登录页，请在电视上扫码登录');
          else api.toast.err('打开登录页失败：' + msgOf(d, '未知错误'));
        });
      }

      function loadSettings() {
        api.get(api.urls.browserSettings, null, { timeout: 10000, silent: true }).then(function (d) {
          if (d && (d.uaMode === 'pc' || d.uaMode === 'mobile')) uaMode.value = d.uaMode;
        });
      }

      function changeUaMode(v) {
        var mode = v === 'pc' ? 'pc' : 'mobile';
        uaMode.value = mode;
        api.post(api.urls.browserSettings, { uaMode: mode }, { timeout: 10000 }).then(function (d) {
          if (!d) return;
          if (isOk(d)) api.toast.ok('已切换为' + (mode === 'pc' ? 'PC版 Chrome UA' : '移动版默认 UA') + '，已立即生效');
          else api.toast.err('保存失败：' + msgOf(d, '未知错误'));
        });
      }

      function toggleAutoNext(v) {
        autoNext.value = !!v;
        saveAutoNext(autoNext.value);
        api.toast.ok(autoNext.value ? '已开启自动连播下一集（下次打开频道生效）' : '已关闭自动连播下一集（下次打开频道生效）');
      }

      function fmtLogTime(ms) {
        try {
          var d = new Date(Number(ms) || 0);
          function p2(n) { return (n < 10 ? '0' : '') + n; }
          function p3(n) { return (n < 10 ? '00' : (n < 100 ? '0' : '')) + n; }
          return p2(d.getHours()) + ':' + p2(d.getMinutes()) + ':' + p2(d.getSeconds()) + '.' + p3(d.getMilliseconds());
        } catch (e) { return ''; }
      }
      function loadDebug() {
        debugLoading.value = true; debugError.value = '';
        api.get(api.urls.browserDebug, { since: 0, limit: 200 }, { timeout: 20000, silent: true }).then(function (d) {
          debugLoading.value = false;
          if (!d || !Array.isArray(d.logs)) { debugError.value = '读取调试日志失败'; return; }
          debugLogs.value = d.logs;
        });
      }
      function clearDebug() {
        api.post(api.urls.browserDebugClear, {}, { timeout: 15000 }).then(function (d) {
          if (d && isOk(d)) { debugLogs.value = []; api.toast.ok('调试日志已清理'); }
        });
      }
      function forceStopWebView() {
        confirmBox('确定强制结束电视端当前网页视频 WebView 吗？正在播放的页面会被关闭。', '强制结束 WebView').then(function () {
          forceStopBusy.value = true;
          api.post(api.urls.browserWebviewForceStop, {}, { timeout: 15000 }).then(function (d) {
            forceStopBusy.value = false;
            if (!d) return;
            if (isOk(d)) api.toast.ok(d.msg || '已强制结束 WebView');
            else api.toast.err('结束失败：' + msgOf(d, '未知错误'));
          });
        }).catch(function () { });
      }
      function rebuildWebView() {
        confirmBox('确定在电视端重建当前网页视频 WebView 吗？当前页面会被销毁并在原频道重新加载，适合渲染进程崩溃后恢复。', '重建 WebView').then(function () {
          rebuildBusy.value = true;
          api.post(api.urls.browserWebviewRebuild, {}, { timeout: 15000 }).then(function (d) {
            rebuildBusy.value = false;
            if (!d) return;
            if (isOk(d)) api.toast.ok(d.msg || '已重建 WebView');
            else api.toast.err('重建失败：' + msgOf(d, '未知错误'));
          });
        }).catch(function () { });
      }
      function probeDrm() {
        drmProbeBusy.value = true;
        drmProbeError.value = '';
        drmProbeText.value = '';
        api.post(api.urls.browserWebviewDrmProbe, {}, { timeout: 20000, silent: true }).then(function (d) {
          drmProbeBusy.value = false;
          if (!d || !isOk(d)) {
            drmProbeError.value = '检测失败：' + msgOf(d, '未知错误');
            return;
          }
          var dev = d.device || {};
          var wv = d.webview || {};
          var lines = [];
          lines.push('设备 Widevine：' + (dev.widevineSupported || dev.available ? '支持' : '不支持'));
          if (dev.securityLevel) lines.push('设备安全等级：' + dev.securityLevel);
          if (dev.vendor) lines.push('Widevine 厂商：' + dev.vendor);
          if (dev.version) lines.push('Widevine 版本：' + dev.version);
          if (dev.description) lines.push('Widevine 描述：' + dev.description);
          if (dev.hdcpLevel) lines.push('HDCP：' + dev.hdcpLevel);
          if (dev.error) lines.push('设备检测错误：' + dev.error);
          if (dev.message) lines.push('设备检测说明：' + dev.message);
          lines.push('');
          lines.push('当前 WebView EME：' + (wv.available === false ? '不可用' : '可用'));
          if (wv.message) lines.push('WebView 说明：' + wv.message);
          if (wv.userAgent) lines.push('WebView UA：' + wv.userAgent);
          if (wv.hasRequestMediaKeySystemAccess !== undefined) lines.push('requestMediaKeySystemAccess：' + (wv.hasRequestMediaKeySystemAccess ? '有' : '无'));
          if (wv.hasMediaKeys !== undefined) lines.push('MediaKeys：' + (wv.hasMediaKeys ? '有' : '无'));
          if (wv.hasMediaSource !== undefined) lines.push('MediaSource：' + (wv.hasMediaSource ? '有' : '无'));
          if (wv.hasSetMediaKeys !== undefined) lines.push('setMediaKeys：' + (wv.hasSetMediaKeys ? '有' : '无'));
          var tests = wv.tests || [];
          if (tests.length) {
            lines.push('');
            lines.push('Widevine EME 探测：');
            tests.forEach(function (t) {
              lines.push('  ' + (t.label || '-') + '：' + (t.ok ? '通过' : '失败' + (t.error ? '（' + t.error + '）' : '')));
            });
          }
          if (wv.error) lines.push('WebView 检测错误：' + wv.error);
          drmProbeText.value = lines.join('\n');
        }).catch(function () {
          drmProbeBusy.value = false;
          drmProbeError.value = '检测请求失败，请确认电视端网页视频页面仍在打开';
        });
      }
      function runEvalJs() {
        var code = (evalJsCode.value || '').trim();
        if (!code) {
          evalJsError.value = '请先输入要执行的 JS 表达式';
          return;
        }
        evalJsBusy.value = true;
        evalJsError.value = '';
        evalJsResult.value = '';
        api.post(api.urls.browserWebviewEval, { js: code }, { timeout: 15000, silent: true }).then(function (d) {
          evalJsBusy.value = false;
          if (!d || !isOk(d)) {
            evalJsError.value = '执行失败：' + msgOf(d, '未知错误');
            return;
          }
          var out = d.result;
          if (out === undefined || out === null) out = '(无返回值)';
          try {
            var parsed = JSON.parse(out);
            out = JSON.stringify(parsed, null, 2);
          } catch (e) { /* 保持原样 */ }
          evalJsResult.value = out;
        }).catch(function (e) {
          evalJsBusy.value = false;
          evalJsError.value = '请求失败：' + ((e && e.message) || '请确认电视端网页视频页面仍在打开');
        });
      }
      function probeKernel() {
        kernelProbeBusy.value = true;
        kernelProbeError.value = '';
        kernelProbeText.value = '';
        api.post(api.urls.browserWebviewKernelProbe, {}, { timeout: 20000, silent: true }).then(function (d) {
          kernelProbeBusy.value = false;
          if (!d || !isOk(d)) {
            kernelProbeError.value = '检测失败：' + msgOf(d, '未知错误');
            return;
          }
          var k = d.kernel || {};
          var lines = [];
          lines.push('Android：' + (k.androidVersion || '-') + '（SDK ' + (k.sdkInt || '-') + '）');
          if (k.abi) lines.push('CPU 架构：' + k.abi + (k.is64Bit ? '（64 位可用）' : '（仅 32 位）'));
          lines.push('当前 WebView：' + (k.webViewPackage || '-') + ' ' + (k.webViewVersion || ''));
          lines.push('默认 UA：' + (k.defaultUserAgent || '-'));
          var cands = k.installedCandidates || [];
          if (cands.length) {
            lines.push('');
            lines.push('设备上已安装的候选内核/浏览器：');
            cands.forEach(function (c) {
              lines.push('  ' + (c.label || c.package) + '：' + (c.version || '-') + (c.isProvider ? '（WebView 内核包）' : '（独立应用）'));
            });
          }
          lines.push('');
          lines.push('当前可页内切换：' + (k.switchable ? '支持' : '不支持'));
          if (k.switchableReason) lines.push('说明：' + k.switchableReason);
          if (k.recommendation) lines.push('建议：' + k.recommendation);
          if (k.error) lines.push('探测错误：' + k.error);
          kernelProbeText.value = lines.join('\n');
        }).catch(function () {
          kernelProbeBusy.value = false;
          kernelProbeError.value = '检测请求失败，请确认电视端服务正常';
        });
      }
      function loadKernel() {
        api.get(api.urls.browserWebviewKernel, null, { timeout: 15000, silent: true }).then(function (d) {
          if (d && isOk(d) && d.kernel) {
            kernelState.value = d.kernel;
            // 刷新页面后恢复正在进行的下载展示与轮询
            if (d.kernel.downloading && !kernelDownloadBusy.value) {
              kernelDownloadBusy.value = d.kernel.downloadingId || d.kernel.downloadingLabel || 'downloading';
              kernelDownloadRead.value = d.kernel.downloadRead || 0;
              kernelDownloadTotal.value = d.kernel.downloadTotal || 0;
              kernelDownloadResumed = true;
              startKernelDownloadPoll();
            }
          }
        });
      }
      function loadKernelCatalog() {
        kernelCatalogBusy.value = true;
        kernelCatalogError.value = '';
        api.get(api.urls.browserWebviewKernelCatalog, null, { timeout: 30000, silent: true }).then(function (d) {
          kernelCatalogBusy.value = false;
          if (!d || !isOk(d)) {
            kernelCatalogError.value = '获取内核列表失败：' + msgOf(d, '未知错误');
            return;
          }
          kernelCatalog.value = d.items || [];
          if (d.kernel) kernelState.value = d.kernel;
        }).catch(function () {
          kernelCatalogBusy.value = false;
          kernelCatalogError.value = '获取内核列表失败，请确认电视端服务正常';
        });
      }
      function uninstallKernel(k) {
        if (!k || !k.id) return;
        if (k.active) {
          api.toast.err('该内核正在使用中，请先切换回系统内核并重启应用后再卸载');
          return;
        }
        var tip = (k.approved ? '该内核已被选为待生效内核，卸载将同时取消选择。' : '')
          + '确定卸载内核 ' + (k.name || '') + ' ' + (k.version || '') + ' 吗？删除后需重新下载或上传。';
        confirmBox(tip, '卸载内核').then(function () {
          kernelUninstallBusy.value = k.id;
          api.post(api.urls.browserWebviewKernelDelete, { id: k.id }, { timeout: 30000 }).then(function (d) {
            kernelUninstallBusy.value = '';
            if (!d) return;
            if (isOk(d)) {
              if (d.kernel) kernelState.value = d.kernel;
              api.toast.ok(d.msg || '内核已卸载');
            } else {
              api.toast.err('卸载失败：' + msgOf(d, '未知错误'));
            }
          }).catch(function (e) {
            kernelUninstallBusy.value = '';
            api.toast.err('卸载请求失败' + (e && e.message ? '：' + e.message : ''));
          });
        }).catch(function () { });
      }
      function activateKernel(id) {
        if (!id) return;
        confirmBox('确定选择该内核吗？选择后需要重启应用才会生效。', '选择内核').then(function () {
          kernelBusyId.value = id;
          api.post(api.urls.browserWebviewKernelActivate, { id: id }, { timeout: 30000 }).then(function (d) {
            kernelBusyId.value = '';
            if (!d) return;
            if (isOk(d)) {
              if (d.kernel) kernelState.value = d.kernel;
              api.toast.ok('已选中内核，请点击“重启应用”使其生效');
            } else {
              api.toast.err('选择失败：' + msgOf(d, '未知错误'));
            }
          });
        }).catch(function () { });
      }
      function clearKernel() {
        confirmBox('确定恢复使用系统 WebView 吗？重启应用后生效。', '恢复系统内核').then(function () {
          api.post(api.urls.browserWebviewKernelClear, {}, { timeout: 15000 }).then(function (d) {
            if (!d) return;
            if (isOk(d)) {
              if (d.kernel) kernelState.value = d.kernel;
              api.toast.ok(d.msg || '已恢复系统 WebView');
            } else {
              api.toast.err('操作失败：' + msgOf(d, '未知错误'));
            }
          });
        }).catch(function () { });
      }
      function kernelActiveName() {
        var k = kernelState.value;
        if (!k) return '';
        var name = '';
        var id = k.activeId || k.approvedId || '';
        var list = k.installed || [];
        for (var i = 0; i < list.length; i++) {
          if (list[i].id === id) { name = list[i].name || ''; break; }
        }
        return name;
      }
      function kernelActiveLabel() {
        var k = kernelState.value;
        if (!k) return '';
        var name = kernelActiveName();
        var ver = k.activeVersion || k.approvedVersion || '';
        var pkg = k.activePackage || k.approvedPackage || '';
        if (pkg || ver) {
          return (name ? name + ' · ' : '') + (pkg || '') + (ver ? ' ' + ver : '');
        }
        if (k.upgradeCompleted && k.upgradePackage) {
          return k.upgradePackage + (k.upgradeVersion ? ' ' + k.upgradeVersion : '');
        }
        return '';
      }
      function kernelCurrentName() {
        var k = kernelState.value;
        if (!k) return '';
        if (k.systemPackage || k.systemVersion) {
          return (k.systemPackage || '-') + (k.systemVersion ? ' ' + k.systemVersion : '');
        }
        if (k.upgradeProcessing) return '系统内核（外部内核准备中…）';
        return '-';
      }
      function kernelCurrentBadge() {
        var k = kernelState.value;
        if (!k) return '';
        if (k.upgradeCompleted) return '外部内核';
        if (k.upgradeFailed) return '系统内核（加载失败已回退）';
        if (k.upgradeProcessing) return '系统内核（准备中）';
        return '系统内核';
      }
      function fmtKernelSize(b) {
        if (!b || b <= 0) return '';
        if (b >= 1024 * 1024) return (b / 1024 / 1024).toFixed(1) + 'MB';
        return Math.round(b / 1024) + 'KB';
      }
      function kernelDownloadText() {
        var read = kernelDownloadRead.value || 0;
        var total = kernelDownloadTotal.value || 0;
        if (total > 0) return Math.floor(read * 100 / total) + '%（' + fmtKernelSize(read) + '/' + fmtKernelSize(total) + '）';
        if (read > 0) return '已下载 ' + fmtKernelSize(read);
        return '连接中…';
      }
      function stopKernelDownloadPoll() {
        if (kernelDownloadTimer) { clearInterval(kernelDownloadTimer); kernelDownloadTimer = null; }
      }
      function startKernelDownloadPoll() {
        stopKernelDownloadPoll();
        kernelDownloadTimer = setInterval(function () {
          api.get(api.urls.browserWebviewKernel, null, { timeout: 10000, silent: true }).then(function (d) {
            if (d && isOk(d) && d.kernel) {
              kernelState.value = d.kernel;
              kernelDownloadRead.value = d.kernel.downloadRead || 0;
              kernelDownloadTotal.value = d.kernel.downloadTotal || 0;
              if (!d.kernel.downloading) {
                // 下载已结束：正常路径由下载请求返回后提示，这里只在刷新恢复场景提示
                stopKernelDownloadPoll();
                kernelDownloadBusy.value = '';
                if (kernelDownloadResumed) {
                  kernelDownloadResumed = false;
                  var last = d.kernel.lastDownload || '';
                  if (/^失败/.test(last)) api.toast.err('内核下载结束：' + last);
                  else api.toast.ok('内核下载结束：' + (last || '已安装'));
                }
              }
            }
          }).catch(function () { });
        }, 800);
      }
      function copyKernelUrl(item) {
        var url = (item && item.url) || '';
        if (!url) return;
        var done = function () { api.toast.ok('下载地址已复制'); };
        var fallback = function () {
          var ta = document.createElement('textarea');
          ta.value = url;
          ta.style.position = 'fixed';
          ta.style.opacity = '0';
          document.body.appendChild(ta);
          ta.select();
          try { document.execCommand('copy'); done(); } catch (e) { api.toast.err('复制失败，请手动复制：' + url); }
          document.body.removeChild(ta);
        };
        if (navigator.clipboard && navigator.clipboard.writeText) {
          navigator.clipboard.writeText(url).then(done).catch(fallback);
        } else {
          fallback();
        }
      }
      function downloadKernel(item) {
        if (!item || !item.url) return;
        if (kernelDownloadBusy.value) return;
        confirmBox('确定下载并安装内核 ' + (item.name || '') + ' ' + (item.version || '') + ' 吗？文件较大，请保持电视联网。', '下载内核').then(function () {
          kernelDownloadBusy.value = item.id || item.version;
          kernelDownloadRead.value = 0;
          kernelDownloadTotal.value = 0;
          startKernelDownloadPoll();
          api.post(api.urls.browserWebviewKernelDownload, { url: item.url, name: (item.name || '') + ' ' + (item.version || ''), id: item.id || '' }, { timeout: 600000 }).then(function (d) {
            stopKernelDownloadPoll();
            kernelDownloadBusy.value = '';
            if (!d) return;
            if (isOk(d)) {
              if (d.kernel) kernelState.value = d.kernel;
              var newId = d.item && d.item.id;
              confirmBox('内核已下载并安装。是否立即选择该内核并重启应用使其生效？', '内核生效').then(function () {
                activateAndRestart(newId);
              }).catch(function () {
                api.toast.ok(d.msg || '内核已下载并安装，可在下方手动选择并重启生效');
              });
            } else {
              api.toast.err('下载失败：' + msgOf(d, '未知错误'));
            }
          }).catch(function (e) {
            stopKernelDownloadPoll();
            kernelDownloadBusy.value = '';
            api.toast.err('下载请求失败' + (e && e.message ? '：' + e.message : '（超时或网络错误）'));
          });
        }).catch(function () { });
      }
      function cancelKernelDownload() {
        if (!kernelDownloadBusy.value) return;
        api.post(api.urls.browserWebviewKernelDownloadCancel, {}, { timeout: 15000 }).then(function (d) {
          if (d && isOk(d)) {
            api.toast.ok(d.msg || '已请求取消下载');
          } else {
            api.toast.err('取消失败：' + msgOf(d, '未知错误'));
          }
        }).catch(function (e) {
          api.toast.err('取消请求失败' + (e && e.message ? '：' + e.message : ''));
        });
      }
      function activateAndRestart(id) {
        if (!id) { api.toast.err('内核 ID 缺失，请手动选择'); return; }
        kernelBusyId.value = id;
        api.post(api.urls.browserWebviewKernelActivate, { id: id }, { timeout: 30000 }).then(function (d) {
          kernelBusyId.value = '';
          if (!d) return;
          if (isOk(d)) {
            if (d.kernel) kernelState.value = d.kernel;
            api.toast.ok('内核已选择，应用即将重启…');
            setTimeout(function () {
              api.post(api.urls.browserWebviewRestart, {}, { timeout: 15000 }).catch(function () { });
            }, 500);
          } else {
            api.toast.err('选择失败：' + msgOf(d, '未知错误'));
          }
        }).catch(function () {
          kernelBusyId.value = '';
        });
      }
      function pickKernelFile() {
        if (kernelLocalInput.value) {
          kernelLocalInput.value.value = '';
          kernelLocalInput.value.click();
        }
      }
      function onKernelFileChange(ev) {
        var f = (ev && ev.target && ev.target.files && ev.target.files[0]) || null;
        if (!f) return;
        kernelLocalFile.value = f;
        kernelLocalFileName.value = f.name || 'kernel.apk';
      }
      function uploadKernel() {
        if (!kernelLocalFile.value) {
          api.toast.warn('请先选择内核 APK 文件');
          return;
        }
        var fd = new FormData();
        fd.append('file', kernelLocalFile.value, kernelLocalFile.value.name || 'kernel.apk');
        kernelLocalBusy.value = true;
        api.postForm(api.urls.browserWebviewKernelInstallLocal, fd, { timeout: 300000 }).then(function (d) {
          kernelLocalBusy.value = false;
          if (!d) return;
          if (isOk(d)) {
            if (d.kernel) kernelState.value = d.kernel;
            api.toast.ok(d.msg || '内核已安装');
            kernelLocalFile.value = null;
            kernelLocalFileName.value = '';
            if (kernelLocalInput.value) kernelLocalInput.value.value = '';
          } else {
            api.toast.err('内核安装失败：' + msgOf(d, '未知错误'));
          }
        }).catch(function (e) {
          kernelLocalBusy.value = false;
          api.toast.err('上传安装失败' + (e && e.message ? '：' + e.message : '（超时或网络错误）'));
        });
      }
      function restartApp() {
        confirmBox('确定重启应用吗？重启后新的 WebView 内核生效（重启期间电视端网页视频会中断）。', '重启应用').then(function () {
          kernelRestartBusy.value = true;
          api.post(api.urls.browserWebviewRestart, {}, { timeout: 15000 }).then(function (d) {
            kernelRestartBusy.value = false;
            if (!d) return;
            if (isOk(d)) api.toast.ok(d.msg || '应用正在重启');
            else api.toast.err('重启失败：' + msgOf(d, '未知错误'));
          });
        }).catch(function () { });
      }
      function switchView(v) {
        view.value = v;
        if (debugTimer) { clearInterval(debugTimer); debugTimer = null; }
        if (v === 'plugins') loadPlugins();
        else if (v === 'debug') { loadDebug(); loadKernel(); debugTimer = setInterval(function () { if (view.value === 'debug') loadDebug(); }, 3000); }
        else loadMenu();
      }

      // ---------- 插件管理：加载与辅助
      function pruneUpdates() {
        if (!updates.value.length) return;
        var installedIds = {};
        (pluginsData.value.installed || []).forEach(function (p) {
          if (p && p.id) installedIds[p.id] = true;
        });
        var hasNewer = {};
        (pluginsData.value.repos || []).forEach(function (repo) {
          (repo.plugins || []).forEach(function (p) {
            if (p && p.id && p.installed && !p.installedFromOther && p.hasUpdate) {
              hasNewer[p.id] = p.version || '';
            }
          });
        });
        updates.value = updates.value.filter(function (u) {
          if (!u || !u.id || !installedIds[u.id] || !hasNewer[u.id]) return false;
          u.version = hasNewer[u.id];
          return true;
        });
      }

      function loadPlugins() {
        pluginsLoading.value = true;
        pluginsError.value = '';
        var p1 = api.get(api.urls.browserPlugins, null, { timeout: 30000, silent: true });
        var p2 = api.get(api.urls.browserRepos, null, { timeout: 30000, silent: true });
        Promise.all([p1, p2]).then(function (res) {
          pluginsLoading.value = false;
          var d = res[0];
          var r = res[1];
          if (!d || typeof d !== 'object' || !Array.isArray(d.installed)) {
            pluginsError.value = '读取插件信息失败，请稍后重试';
            return;
          }
          pluginsData.value = {
            installed: d.installed || [],
            repos: Array.isArray(d.repos) ? d.repos : [],
            menu: d.menu || null
          };
          pluginsLoaded.value = true;
          if (r && Array.isArray(r.list)) {
            reposList.value = r.list;
          } else {
            // 兜底：从仓库目录中提取来源列表
            reposList.value = (pluginsData.value.repos || []).map(function (repo) {
              return {
                id: repo.id, name: repo.name, url: repo.url,
                lastFetchedAt: repo.lastFetchedAt, lastError: repo.lastError
              };
            });
          }
          if (d.menu && Array.isArray(d.menu.data)) applyMenu(d.menu);
          pruneUpdates();
        });
      }

      function repoNameOf(id) {
        if (!id) return '';
        if (id === 'local') return '本地安装';
        var i;
        var list = reposList.value || [];
        for (i = 0; i < list.length; i++) {
          if (list[i].id === id) return list[i].name || id;
        }
        var cats = catalogRepos.value || [];
        for (i = 0; i < cats.length; i++) {
          if (cats[i].id === id) return cats[i].name || id;
        }
        return id;
      }
      function updateVersionOf(p) {
        if (!p || !p.id) return '';
        if (p.repositoryId === 'local') return '';
        return updateMap.value[p.id] || '';
      }
      function formatTime(ts) {
        return api.formatTime(ts);
      }

      // ---------- 插件操作
      function doInstall(repo, p, switchSource) {
        if (!repo || !p) return;
        pluginBusy.value = 'install:' + p.id;
        api.post(api.urls.browserPlugins, {
          action: 'install',
          repoId: repo.id,
          id: p.id,
          switchSource: switchSource ? 'true' : 'false'
        }, { timeout: 120000 }).then(function (d) {
          pluginBusy.value = '';
          if (!d) return;
          if (isOk(d)) {
            api.toast.ok(d.msg || '插件已安装');
            loadPlugins();
            return;
          }
          var m = msgOf(d, '安装失败');
          if (!switchSource && /来源/.test(m)) {
            confirmBox('该插件已由其他来源安装。是否切换来源并覆盖安装记录？', '切换来源').then(function () {
              doInstall(repo, p, true);
            }).catch(function () { });
            return;
          }
          api.toast.err('安装失败：' + m);
        });
      }
      function switchSource(repo, p) {
        if (!repo || !p) return;
        confirmBox('该插件已从其他来源安装（v' + (p.installedVersion || '?') + '）。切换来源将覆盖安装记录，之后由当前仓库更新，是否继续？', '切换来源')
          .then(function () { doInstall(repo, p, true); })
          .catch(function () { });
      }
      function installFromCatalog(repo, p) {
        if (!p) return;
        if (!p.installed) { doInstall(repo, p, false); return; }
        if (p.installedFromOther) { switchSource(repo, p); return; }
        if (p.hasUpdate) { doUpdate(p.id); }
      }
      function doUpdate(id) {
        if (!id) return;
        pluginBusy.value = 'update:' + id;
        api.post(api.urls.browserPlugins, { action: 'update', id: id }, { timeout: 120000 }).then(function (d) {
          pluginBusy.value = '';
          if (!d) return;
          if (isOk(d)) {
            api.toast.ok(d.msg || '插件已更新');
            updates.value = updates.value.filter(function (u) { return u.id !== id; });
            loadPlugins();
          } else {
            api.toast.err('更新失败：' + msgOf(d, '未知错误'));
          }
        });
      }
      function updateById(u) {
        if (u && u.id) doUpdate(u.id);
      }
      function togglePlugin(p, val) {
        if (!p || !p.id) return;
        var enable = !!val;
        pluginBusy.value = 'toggle:' + p.id;
        api.post(api.urls.browserPlugins, {
          action: 'toggle', id: p.id, enable: enable ? 'true' : 'false'
        }).then(function (d) {
          pluginBusy.value = '';
          if (!d) return;
          if (isOk(d)) {
            api.toast.ok(d.msg || (enable ? '已启用' : '已停用'));
            loadPlugins();
          } else {
            api.toast.err('操作失败：' + msgOf(d, '未知错误'));
          }
        });
      }
      function uninstallPlugin(p) {
        if (!p || !p.id) return;
        var del = !!uninstallDeleteData.value;
        var tip = '确定卸载插件「' + (p.name || p.id) + '」？' +
          (del ? '将同时删除该插件的用户数据（登录态/配置）。' : '默认保留该插件的用户数据（登录态/配置）。');
        confirmBox(tip, '卸载插件').then(function () {
          pluginBusy.value = 'uninstall:' + p.id;
          api.post(api.urls.browserPlugins, {
            action: 'uninstall', id: p.id, deleteData: del ? 'true' : 'false'
          }, { timeout: 60000 }).then(function (d) {
            pluginBusy.value = '';
            if (!d) return;
            if (isOk(d)) {
              api.toast.ok(d.msg || '插件已卸载');
              updates.value = updates.value.filter(function (u) { return u.id !== p.id; });
              loadPlugins();
            } else {
              api.toast.err('卸载失败：' + msgOf(d, '未知错误'));
            }
          });
        }).catch(function () { });
      }
      function clearPluginData(p) {
        if (!p || !p.id) return;
        confirmBox('确定清除插件「' + (p.name || p.id) + '」的用户数据（登录态/配置）？此操作不可恢复。', '清除插件数据')
          .then(function () {
            pluginBusy.value = 'clear:' + p.id;
            api.post(api.urls.browserPlugins, { action: 'clearData', id: p.id }).then(function (d) {
              pluginBusy.value = '';
              if (!d) return;
              if (isOk(d)) api.toast.ok(d.msg || '插件数据已清除');
              else api.toast.err('清除数据失败：' + msgOf(d, '未知错误'));
            });
          }).catch(function () { });
      }
      function reorderPlugin(p, dir) {
        var list = installedPlugins.value || [];
        var idx = -1;
        for (var i = 0; i < list.length; i++) {
          if (list[i].id === p.id) { idx = i; break; }
        }
        var target = idx + dir;
        if (idx < 0 || target < 0 || target >= list.length) return;
        var ids = list.map(function (x) { return x.id; });
        var tmp = ids[idx];
        ids[idx] = ids[target];
        ids[target] = tmp;
        pluginBusy.value = 'reorder';
        api.post(api.urls.browserPlugins, { action: 'reorder', ids: ids.join(',') }).then(function (d) {
          pluginBusy.value = '';
          if (!d) return;
          if (isOk(d)) {
            api.toast.ok(d.msg || '顺序已保存');
            loadPlugins();
          } else {
            api.toast.err('排序失败：' + msgOf(d, '未知错误'));
          }
        });
      }
      function checkUpdates() {
        updatesBusy.value = true;
        api.post(api.urls.browserPlugins, { action: 'checkUpdates' }, { timeout: 60000 }).then(function (d) {
          updatesBusy.value = false;
          if (!d) return;
          if (isOk(d)) {
            updates.value = Array.isArray(d.updates) ? d.updates : [];
            updatesChecked.value = true;
            api.toast.ok(d.msg || (updates.value.length ? ('发现 ' + updates.value.length + ' 个可更新插件') : '所有插件已是最新'));
          } else {
            api.toast.err('检查更新失败：' + msgOf(d, '未知错误'));
          }
        });
      }

      // ---------- 仓库源操作
      function addRepo() {
        var u = (repoUrl.value || '').trim();
        if (!/^https?:\/\//i.test(u)) {
          api.toast.warn('请输入以 http:// 或 https:// 开头的仓库清单 URL');
          return;
        }
        repoBusy.value = true;
        api.post(api.urls.browserRepos, {
          action: 'add', url: u, name: (repoName.value || '').trim()
        }, { timeout: 60000 }).then(function (d) {
          repoBusy.value = false;
          if (!d) return;
          if (isOk(d)) {
            api.toast.ok(d.msg || '仓库已添加');
            repoUrl.value = '';
            repoName.value = '';
            loadPlugins();
          } else {
            api.toast.err('添加仓库失败：' + msgOf(d, '未知错误'));
          }
        });
      }
      function refreshRepo(repo) {
        if (!repo || !repo.id) return;
        repoBusyId.value = 'refresh:' + repo.id;
        api.post(api.urls.browserRepos, { action: 'refresh', id: repo.id }, { timeout: 60000 }).then(function (d) {
          repoBusyId.value = '';
          if (d && isOk(d)) api.toast.ok(d.msg || '仓库已刷新');
          else if (d) api.toast.err('刷新失败：' + msgOf(d, '未知错误'));
          loadPlugins();
        });
      }
      function removeRepo(repo) {
        if (!repo || !repo.id) return;
        confirmBox('确定移除仓库「' + (repo.name || repo.id) + '」？已安装的插件不会被卸载。', '移除仓库').then(function () {
          repoBusyId.value = 'remove:' + repo.id;
          api.post(api.urls.browserRepos, { action: 'remove', id: repo.id }).then(function (d) {
            repoBusyId.value = '';
            if (!d) return;
            if (isOk(d)) {
              api.toast.ok(d.msg || '仓库已移除');
              loadPlugins();
            } else {
              api.toast.err('移除失败：' + msgOf(d, '未知错误'));
            }
          });
        }).catch(function () { });
      }

      // ---------- 本地安装
      function pickLocalZip() {
        if (localFileInput.value) {
          localFileInput.value.value = '';
          localFileInput.value.click();
        }
      }
      function onLocalFileChange(ev) {
        var f = ev && ev.target && ev.target.files && ev.target.files[0];
        if (!f) {
          localFile.value = null;
          localFileName.value = '';
          localFileSize.value = '';
          return;
        }
        localFile.value = f;
        localFileName.value = f.name || 'plugin.zip';
        localFileSize.value = api.formatSize ? api.formatSize(f.size) : (f.size + ' B');
      }
      function installLocalZip() {
        if (!localFile.value) {
          api.toast.warn('请先选择插件 zip 文件');
          return;
        }
        var fd = new FormData();
        fd.append('file', localFile.value, localFile.value.name || 'plugin.zip');
        localZipBusy.value = true;
        api.postForm(api.urls.browserInstallLocal, fd, { timeout: 180000 }).then(function (d) {
          localZipBusy.value = false;
          if (!d) return;
          if (isOk(d)) {
            var sha = d.plugin && d.plugin.sha256 ? d.plugin.sha256 : '';
            if (sha) {
              ElementPlus.ElMessageBox.alert('已安装：' + ((d.plugin && d.plugin.id) || '') + '\n\nSHA-256 摘要（供核对）：\n' + sha, '插件已安装', { confirmButtonText: '知道了' }).catch(function () {});
            } else {
              api.toast.ok(d.msg || '插件已安装');
            }
            localFile.value = null;
            localFileName.value = '';
            localFileSize.value = '';
            if (localFileInput.value) localFileInput.value.value = '';
            loadPlugins();
          } else {
            api.toast.err('本地安装失败：' + msgOf(d, '未知错误'));
          }
        });
      }
      function installLocalUrl() {
        var u = (localUrl.value || '').trim();
        if (!/^https?:\/\//i.test(u)) {
          api.toast.warn('请输入以 http:// 或 https:// 开头的清单 URL');
          return;
        }
        localUrlBusy.value = true;
        api.post(api.urls.browserInstallLocal, { url: u }, { timeout: 120000 }).then(function (d) {
          localUrlBusy.value = false;
          if (!d) return;
          if (isOk(d)) {
            api.toast.ok(d.msg || '插件已安装');
            localUrl.value = '';
            loadPlugins();
          } else {
            api.toast.err('本地安装失败：' + msgOf(d, '未知错误'));
          }
        });
      }

      // ---------- 清除登录态
      function clearLogin() {
        var u = (clearCookieUrl.value || '').trim();
        clearCookieBusy.value = true;
        api.post(api.urls.browserCookieClear, u ? { url: u } : {}).then(function (d) {
          clearCookieBusy.value = false;
          if (!d) return;
          if (isOk(d)) api.toast.ok(d.msg || '已清除登录态');
          else api.toast.err('清除失败：' + msgOf(d, '未知错误'));
        });
      }

      onMounted(function () { loadMenu(); loadSettings(); });

      return {
        view: view, switchView: switchView,
        // 频道
        menu: menu, menuLoaded: menuLoaded, menuLoading: menuLoading, menuError: menuError,
        groups: groups, categories: categories, categoryGroups: categoryGroups, catGroupCounts: catGroupCounts,
        activeCat: activeCat, activeTag: activeTag, activeGroup: activeGroup,
        selectCategory: selectCategory, categoryName: categoryName, selectTag: selectTag,
        search: search, searchHits: searchHits, searchShown: searchShown, searchTruncated: searchTruncated,
        autoNext: autoNext, toggleAutoNext: toggleAutoNext, uaMode: uaMode, changeUaMode: changeUaMode,
        openBusy: openBusy, groupRefreshing: groupRefreshing, groupRefreshError: groupRefreshError, refreshGroup: refreshGroup, openChannel: openChannel, openLogin: openLogin, loadMenu: loadMenu, groupSearch: groupSearch, groupSearchBusy: groupSearchBusy, groupSearchError: groupSearchError, groupSearchItems: groupSearchItems, groupSearchKeyword: groupSearchKeyword, doGroupSearch: doGroupSearch, clearGroupSearch: clearGroupSearch,
        // 插件管理
        pluginsData: pluginsData, pluginsLoaded: pluginsLoaded, pluginsLoading: pluginsLoading, pluginsError: pluginsError,
        loadPlugins: loadPlugins, installedPlugins: installedPlugins, catalogRepos: catalogRepos,
        updates: updates, updatesChecked: updatesChecked, updatesBusy: updatesBusy, checkUpdates: checkUpdates,
        updateById: updateById, updateVersionOf: updateVersionOf,
        pluginBusy: pluginBusy, doUpdate: doUpdate, togglePlugin: togglePlugin,
        uninstallPlugin: uninstallPlugin, clearPluginData: clearPluginData, reorderPlugin: reorderPlugin,
        uninstallDeleteData: uninstallDeleteData, repoNameOf: repoNameOf, formatTime: formatTime,
        installFromCatalog: installFromCatalog, switchSource: switchSource,
        // 仓库源
        reposList: reposList, repoBusy: repoBusy, repoBusyId: repoBusyId,
        repoUrl: repoUrl, repoName: repoName, addRepo: addRepo, refreshRepo: refreshRepo, removeRepo: removeRepo,
        // 本地安装
        localFile: localFile, localFileName: localFileName, localFileSize: localFileSize,
        localFileInput: localFileInput, localZipBusy: localZipBusy, localUrl: localUrl, localUrlBusy: localUrlBusy,
        pickLocalZip: pickLocalZip, onLocalFileChange: onLocalFileChange,
        installLocalZip: installLocalZip, installLocalUrl: installLocalUrl,
        // 清除登录态
        clearCookieUrl: clearCookieUrl, clearCookieBusy: clearCookieBusy, clearLogin: clearLogin,
        debugLogs: debugLogs, debugLoading: debugLoading, debugError: debugError, loadDebug: loadDebug, clearDebug: clearDebug, fmtLogTime: fmtLogTime,
        forceStopBusy: forceStopBusy, forceStopWebView: forceStopWebView, rebuildBusy: rebuildBusy, rebuildWebView: rebuildWebView,
        drmProbeBusy: drmProbeBusy, drmProbeText: drmProbeText, drmProbeError: drmProbeError, probeDrm: probeDrm,
        evalJsCode: evalJsCode, evalJsBusy: evalJsBusy, evalJsError: evalJsError, evalJsResult: evalJsResult, runEvalJs: runEvalJs,
        kernelProbeBusy: kernelProbeBusy, kernelProbeText: kernelProbeText, kernelProbeError: kernelProbeError, probeKernel: probeKernel,
        kernelState: kernelState, kernelCatalog: kernelCatalog, kernelCatalogBusy: kernelCatalogBusy, kernelCatalogError: kernelCatalogError,
        loadKernelCatalog: loadKernelCatalog, activateKernel: activateKernel, clearKernel: clearKernel, downloadKernel: downloadKernel,
        kernelBusyId: kernelBusyId, kernelDownloadBusy: kernelDownloadBusy, kernelLocalFile: kernelLocalFile, kernelLocalFileName: kernelLocalFileName,
        kernelLocalInput: kernelLocalInput, kernelLocalBusy: kernelLocalBusy, pickKernelFile: pickKernelFile, onKernelFileChange: onKernelFileChange,
        uploadKernel: uploadKernel, restartApp: restartApp, kernelRestartBusy: kernelRestartBusy, cancelKernelDownload: cancelKernelDownload, copyKernelUrl: copyKernelUrl, uninstallKernel: uninstallKernel, kernelUninstallBusy: kernelUninstallBusy,
        kernelDownloadText: kernelDownloadText, kernelCurrentName: kernelCurrentName, kernelCurrentBadge: kernelCurrentBadge, kernelActiveLabel: kernelActiveLabel
      };
    },
    template:
      '<div class="tv-page">' +
      '  <tv-page-head title="网页视频" subtitle="频道由已安装插件提供；点击频道在电视上打开网页版并自动全屏播放，播放中按电视遥控的 MENU 键可侧边切台">' +
      '    <template #right>' +
      '      <div class="tv-row tv-row-gap tv-browser-top">' +
      '        <span class="tv-sub">浏览器 UA</span>' +
      '        <el-select :model-value="uaMode" @change="changeUaMode" size="small" style="width:160px">' +
      '          <el-option label="移动版（默认）" value="mobile"/>' +
      '          <el-option label="PC版（Chrome）" value="pc"/>' +
      '        </el-select>' +
      '        <el-checkbox :model-value="autoNext" @change="toggleAutoNext">自动连播下一集</el-checkbox>' +
      '      </div>' +
      '    </template>' +
      '  </tv-page-head>' +

      '  <div class="tv-seg tv-browser-seg">' +
      '    <button type="button" class="tv-seg-btn" :class="{ active: view === \'channels\' }" @click="switchView(\'channels\')"><tv-icon name="Menu" :size="18"/> 频道</button>' +
      '    <button type="button" class="tv-seg-btn" :class="{ active: view === \'plugins\' }" @click="switchView(\'plugins\')"><tv-icon name="Setting" :size="18"/> 插件管理</button>' +
      '    <button type="button" class="tv-seg-btn" :class="{ active: view === \'debug\' }" @click="switchView(\'debug\')"><tv-icon name="Warning" :size="18"/> 调试</button>' +
      '  </div>' +

      // ---------- 频道视图
      '  <template v-if="view === \'channels\'">' +
      '    <tv-card title="频道" icon="VideoCamera">' +
      '      <div class="tv-row tv-row-gap tv-browser-search-row">' +
      '        <el-input v-model="search" size="large" clearable placeholder="搜索频道名，例如：CCTV-1 或 湖南卫视" aria-label="搜索频道"/>' +
      '      </div>' +

      '      <div v-if="menuLoading && !menuLoaded" class="tv-loading">正在加载频道菜单…</div>' +
      '      <tv-empty v-else-if="menuError" icon="WarningFilled" :text="menuError" hint="请检查电视连接后重试"><el-button size="large" @click="loadMenu">重新加载</el-button></tv-empty>' +

      '      <template v-else-if="search.trim()">' +
      '        <div class="tv-hint-text tv-mt">共找到 {{ searchHits.length }} 个频道<span v-if="searchTruncated">（仅显示前 {{ searchShown.length }} 个，请继续输入缩小范围）</span></div>' +
      '        <div v-if="!searchShown.length" class="tv-hint-text tv-mt">没有找到匹配的频道</div>' +
      '        <div v-else class="tv-browser-grid tv-mt">' +
      '          <div v-for="(hit, i) in searchShown" :key="hit.group.tag + \'-\' + i" class="tv-browser-chip">' +
      '            <button type="button" class="tv-browser-btn" :title="hit.vod.url" :disabled="openBusy" @click="openChannel(hit.vod, hit.group)">' +
      '              <span class="tv-browser-name">{{ hit.vod.name }}</span>' +
      '              <span class="tv-browser-group">{{ hit.group.name }}</span>' +
      '            </button>' +
      '            <button v-if="hit.vod.loginUrl" type="button" class="tv-browser-login" title="在电视上打开登录页扫码登录" @click="openLogin(hit.vod, hit.group)"><tv-icon name="Key" :size="16"/> 登录</button>' +
      '          </div>' +
      '        </div>' +
      '      </template>' +

      '      <template v-else>' +
      '        <div v-if="categories.length" class="tv-row tv-row-wrap tv-row-gap tv-mt" role="tablist" aria-label="频道分类">' +
      '          <button type="button" v-for="c in categories" :key="c.tag" class="tv-browser-cat-btn" :class="{ active: activeCat === c.tag }" @click="selectCategory(c.tag)">{{ c.name }}<span class="tv-browser-group-count">{{ catGroupCounts[c.tag] || 0 }}</span></button>' +
      '        </div>' +
      '        <div v-if="groups.length" class="tv-browser-layout tv-mt">' +
      '          <div class="tv-browser-groups" role="tablist" aria-label="频道分组">' +
      '            <button type="button" v-for="(g, gi) in categoryGroups" :key="g.tag + \'-\' + gi" class="tv-browser-group-btn" :class="{ active: activeGroup && activeGroup.tag === g.tag }" @click="selectTag(g.tag)">' +
      '              <span class="tv-browser-group-name">{{ g.name }}</span>' +
      '              <span class="tv-browser-group-count">{{ (g.vods || []).length }}</span>' +
      '            </button>' +
      '          </div>' +
      '          <div class="tv-browser-channels">' +
      '            <template v-if="activeGroup">' +
      '              <div class="tv-browser-channels-head">{{ activeGroup.name }}<span class="tv-hint-text"> · {{ (activeGroup.vods || []).length }} 个频道</span><button v-if="activeGroup.dynamic" type="button" class="tv-browser-refresh" :disabled="groupRefreshing" @click="refreshGroup(activeGroup, true)">{{ groupRefreshing ? "刷新中…" : "刷新" }}</button></div>' +
              '              <div v-if="groupRefreshError" class="tv-browser-group-error">{{ groupRefreshError }}</div>' +
      '              <div v-if="activeGroup.searchable" class="tv-row tv-row-gap tv-browser-group-search">' +
      '                <el-input v-model="groupSearch" size="large" clearable placeholder="在本分组内搜索（插件向站点发起搜索）" @keyup.enter="doGroupSearch"/>' +
      '                <el-button size="large" :loading="groupSearchBusy" @click="doGroupSearch">搜索</el-button>' +
      '                <el-button v-if="groupSearchKeyword" size="large" @click="clearGroupSearch">返回分组</el-button>' +
      '              </div>' +
      '              <div v-if="groupSearchError" class="tv-browser-group-error">{{ groupSearchError }}</div>' +
      '              <div v-if="groupSearchKeyword" class="tv-hint-text">搜索“{{ groupSearchKeyword }}”：{{ groupSearchItems.length }} 条结果</div>' +
      '              <div v-if="(groupSearchKeyword ? groupSearchItems : (activeGroup.vods || [])).length" class="tv-browser-grid">' +
      '                <div v-for="(v, i) in (groupSearchKeyword ? groupSearchItems : (activeGroup.vods || []))" :key="activeGroup.tag + \'-\' + i" class="tv-browser-chip">' +
      '                  <button type="button" class="tv-browser-btn" :title="v.url" :disabled="openBusy" @click="openChannel(v, activeGroup)">' +
      '                    <span class="tv-browser-name">{{ v.name }}</span>' +
      '                  </button>' +
      '                  <button v-if="v.loginUrl" type="button" class="tv-browser-login" title="在电视上打开登录页扫码登录" @click="openLogin(v, activeGroup)"><tv-icon name="Key" :size="16"/> 登录</button>' +
      '                </div>' +
      '              </div>' +
      '              <div v-else class="tv-hint-text">{{ groupSearchKeyword ? "没有搜索到匹配的影片" : "该分组暂无频道" }}</div>' +
      '            </template>' +
      '          </div>' +
      '        </div>' +
      '        <tv-empty v-else icon="VideoCamera" text="暂无频道" hint="请先在「插件管理」安装插件（可从仓库安装或本地上传插件包）"><el-button size="large" type="primary" @click="switchView(\'plugins\')">前往插件管理</el-button></tv-empty>' +
      '      </template>' +
      '    </tv-card>' +
      '  </template>' +

      // ---------- 插件管理视图
      '  <template v-else-if="view === \'plugins\'">' +
      '    <tv-card title="已安装插件" icon="Grid">' +
      '      <template #extra>' +
      '        <div class="tv-row tv-row-wrap tv-row-gap">' +
      '          <el-button size="large" :loading="updatesBusy" @click="checkUpdates"><tv-icon name="Refresh" :size="18"/> 检查更新</el-button>' +
      '          <el-button size="large" :loading="pluginsLoading" @click="loadPlugins"><tv-icon name="Refresh" :size="18"/> 刷新</el-button>' +
      '        </div>' +
      '      </template>' +
      '      <div v-if="pluginsLoading && !pluginsLoaded" class="tv-loading">正在读取插件信息…</div>' +
      '      <tv-empty v-else-if="pluginsError" icon="WarningFilled" :text="pluginsError" hint="请检查电视连接后重试"><el-button size="large" @click="loadPlugins">重新加载</el-button></tv-empty>' +
      '      <template v-else>' +
      '        <p class="tv-hint-text">插件提供频道与适配能力；启用/停用与排序会立即影响频道菜单。卸载默认保留用户数据。</p>' +
      '        <div class="tv-browser-plugin-bar tv-mt">' +
      '          <el-checkbox v-model="uninstallDeleteData">卸载时同时删除用户数据（默认保留）</el-checkbox>' +
      '        </div>' +
      '        <div v-if="updatesChecked" class="tv-browser-plugin-updates tv-mt">' +
      '          <el-alert :type="updates.length ? \'warning\' : \'success\'" :closable="false" show-icon :title="updates.length ? (\'发现 \' + updates.length + \' 个可更新插件\') : \'所有插件已是最新\'"/>' +
      '          <div v-if="updates.length" class="tv-browser-plugin-update-list">' +
      '            <div v-for="u in updates" :key="u.id" class="tv-browser-plugin-update-item">' +
      '              <span>{{ u.name || u.id }}：v{{ u.installedVersion }} → v{{ u.version }}</span>' +
      '              <el-button size="large" type="primary" plain :loading="pluginBusy === \'update:\' + u.id" @click="updateById(u)">更新</el-button>' +
      '            </div>' +
      '          </div>' +
      '        </div>' +
      '        <div v-if="installedPlugins.length" class="tv-browser-plugin-list tv-mt">' +
      '          <div v-for="(p, idx) in installedPlugins" :key="p.id" class="tv-browser-plugin-item">' +
      '            <div class="tv-browser-plugin-main">' +
      '              <div class="tv-browser-plugin-head">' +
      '                <span class="tv-browser-plugin-name">{{ p.name || p.id }}</span>' +
      '                <tv-pill :tone="p.enabled ? \'good\' : \'neutral\'">{{ p.enabled ? \'已启用\' : \'已停用\' }}</tv-pill>' +
      '                <tv-pill>v{{ p.version || \'?\' }}</tv-pill>' +
      '                <tv-pill v-if="updateVersionOf(p)" tone="warn">可更新 v{{ updateVersionOf(p) }}</tv-pill>' +
      '                <tv-pill v-if="p.kernelCompatible === false" tone="bad">内核 API 不兼容，已回退默认</tv-pill>' +
      '              </div>' +
      '              <el-alert v-if="p.kernelCompatible === false" type="warning" :closable="false" show-icon class="tv-mt" title="该插件需内核 API 适配，已回退内核默认播放"/>' +
      '              <el-alert v-if="p.userDataOutdated" type="warning" :closable="false" show-icon class="tv-mt" title="插件结构已变化，请清除该插件数据后重新配置"/>' +
      '              <div class="tv-browser-plugin-id">{{ p.id }}</div>' +
      '              <div v-if="p.desc" class="tv-browser-plugin-desc">{{ p.desc }}</div>' +
      '              <div class="tv-browser-plugin-meta">来源：{{ repoNameOf(p.repositoryId) }} · 频道 {{ p.channelCount || 0 }} 个 · 分类 {{ p.categoryCount || 0 }} 个 · 更新于 {{ formatTime(p.updatedAt) }}</div>' +
      '            </div>' +
      '            <div class="tv-browser-plugin-actions">' +
      '              <span class="tv-browser-plugin-switch">' +
      '                <el-switch :model-value="!!p.enabled" :disabled="pluginBusy === \'toggle:\' + p.id" aria-label="启用插件" @change="togglePlugin(p, $event)"/>' +
      '                <span>{{ p.enabled ? \'启用\' : \'停用\' }}</span>' +
      '              </span>' +
      '              <el-button size="large" type="primary" plain :disabled="!updateVersionOf(p)" :loading="pluginBusy === \'update:\' + p.id" :title="p.repositoryId === \'local\' ? \'本地安装的插件请重新安装更新\' : (updateVersionOf(p) ? \'更新到 v\' + updateVersionOf(p) : \'当前已是最新版本\')" @click="doUpdate(p.id)"><tv-icon name="Refresh" :size="18"/> 更新</el-button>' +
      '              <el-button size="large" plain :loading="pluginBusy === \'clear:\' + p.id" @click="clearPluginData(p)"><tv-icon name="Delete" :size="18"/> 清除数据</el-button>' +
      '              <el-button size="large" type="danger" plain :loading="pluginBusy === \'uninstall:\' + p.id" @click="uninstallPlugin(p)"><tv-icon name="Delete" :size="18"/> 卸载</el-button>' +
      '              <el-button size="large" plain :disabled="idx === 0 || pluginBusy === \'reorder\'" title="上移" @click="reorderPlugin(p, -1)"><tv-icon name="ArrowUp" :size="18"/></el-button>' +
      '              <el-button size="large" plain :disabled="idx === installedPlugins.length - 1 || pluginBusy === \'reorder\'" title="下移" @click="reorderPlugin(p, 1)"><tv-icon name="ArrowDown" :size="18"/></el-button>' +
      '            </div>' +
      '          </div>' +
      '        </div>' +
      '        <tv-empty v-else icon="Grid" text="尚未安装插件" hint="从下方仓库目录安装，或使用「本地安装」上传插件包"/>' +
      '      </template>' +
      '    </tv-card>' +

      '    <template v-if="pluginsLoaded">' +
      '      <tv-card title="仓库源" icon="Connection">' +
      '        <p class="tv-hint-text">添加插件仓库清单 URL（JSON），刷新后可在此查看并安装其中的插件；程序不内置任何官方仓库。</p>' +
      '        <div class="tv-browser-plugin-form tv-mt">' +
      '          <el-input v-model="repoName" size="large" clearable placeholder="仓库名称（可选）" aria-label="仓库名称"/>' +
      '          <el-input v-model="repoUrl" size="large" clearable placeholder="仓库清单 URL（https://.../browser_plugins.json）" aria-label="仓库清单 URL" @keyup.enter="addRepo"/>' +
      '          <el-button size="large" type="primary" :loading="repoBusy" @click="addRepo"><tv-icon name="Plus" :size="18"/> 添加仓库</el-button>' +
      '        </div>' +
      '        <div v-if="reposList.length" class="tv-browser-plugin-list tv-mt">' +
      '          <div v-for="repo in reposList" :key="repo.id" class="tv-browser-plugin-item">' +
      '            <div class="tv-browser-plugin-main">' +
      '              <div class="tv-browser-plugin-head">' +
      '                <span class="tv-browser-plugin-name">{{ repo.name || repo.id }}</span>' +
      '                <tv-pill v-if="repo.lastError" tone="bad">刷新异常</tv-pill>' +
      '              </div>' +
      '              <div class="tv-browser-plugin-repo-url">{{ repo.url }}</div>' +
      '              <div class="tv-browser-plugin-meta">最近刷新：{{ formatTime(repo.lastFetchedAt) }}</div>' +
      '              <div v-if="repo.lastError" class="tv-browser-plugin-repo-err">上次刷新失败：{{ repo.lastError }}</div>' +
      '            </div>' +
      '            <div class="tv-browser-plugin-actions">' +
      '              <el-button size="large" :loading="repoBusyId === \'refresh:\' + repo.id" @click="refreshRepo(repo)"><tv-icon name="Refresh" :size="18"/> 刷新</el-button>' +
      '              <el-button size="large" type="danger" plain :loading="repoBusyId === \'remove:\' + repo.id" @click="removeRepo(repo)"><tv-icon name="Delete" :size="18"/> 删除</el-button>' +
      '            </div>' +
      '          </div>' +
      '        </div>' +
      '        <div v-else class="tv-hint-text tv-mt">尚未添加仓库源</div>' +
      '      </tv-card>' +

      '      <tv-card title="仓库目录" icon="List">' +
      '        <p class="tv-hint-text">从已添加的仓库清单中安装或更新插件；同 id 插件来自不同仓库时不会静默覆盖，可点「切换来源」。</p>' +
      '        <div v-if="catalogRepos.length">' +
      '          <div v-for="repo in catalogRepos" :key="repo.id" class="tv-browser-plugin-repo">' +
      '            <div class="tv-browser-plugin-repo-head">' +
      '              <div>' +
      '                <div class="tv-browser-plugin-repo-name">{{ repo.name || repo.id }}</div>' +
      '                <div class="tv-browser-plugin-repo-url">{{ repo.url }}</div>' +
      '              </div>' +
      '              <div class="tv-browser-plugin-meta">最近刷新：{{ formatTime(repo.lastFetchedAt) }}</div>' +
      '            </div>' +
      '            <div v-if="repo.lastError" class="tv-browser-plugin-repo-err">上次刷新失败：{{ repo.lastError }}</div>' +
      '            <div v-if="(repo.plugins || []).length" class="tv-browser-plugin-catalog tv-mt">' +
      '              <div v-for="cp in (repo.plugins || [])" :key="repo.id + \'-\' + cp.id" class="tv-browser-plugin-item">' +
      '                <img v-if="cp.icon" class="tv-browser-plugin-icon" :src="cp.icon" alt="插件图标"/>' +
      '                <div class="tv-browser-plugin-main">' +
      '                  <div class="tv-browser-plugin-head">' +
      '                    <span class="tv-browser-plugin-name">{{ cp.name || cp.id }}</span>' +
      '                    <tv-pill>v{{ cp.version || \'?\' }}</tv-pill>' +
      '                    <tv-pill v-if="cp.installed && !cp.installedFromOther" tone="good">已安装 v{{ cp.installedVersion }}</tv-pill>' +
      '                    <tv-pill v-if="cp.installed && !cp.installedFromOther && cp.hasUpdate" tone="warn">可更新 v{{ cp.version }}</tv-pill>' +
      '                    <tv-pill v-if="cp.installedFromOther" tone="warn">来源冲突：已由其他来源安装 v{{ cp.installedVersion }}</tv-pill>' +
      '                    <tv-pill v-if="!cp.installed">未安装</tv-pill>' +
      '                  </div>' +
      '                  <div class="tv-browser-plugin-id">{{ cp.id }}</div>' +
      '                  <div v-if="cp.desc" class="tv-browser-plugin-desc">{{ cp.desc }}</div>' +
      '                </div>' +
      '                <div class="tv-browser-plugin-actions">' +
      '                  <el-button v-if="!cp.installed" size="large" type="primary" :loading="pluginBusy === \'install:\' + cp.id" @click="installFromCatalog(repo, cp)"><tv-icon name="Download" :size="18"/> 安装</el-button>' +
      '                  <el-button v-else-if="cp.installedFromOther" size="large" type="warning" plain :loading="pluginBusy === \'install:\' + cp.id" @click="switchSource(repo, cp)"><tv-icon name="Refresh" :size="18"/> 切换来源</el-button>' +
      '                  <el-button v-else-if="cp.hasUpdate" size="large" type="primary" plain :loading="pluginBusy === \'update:\' + cp.id" @click="doUpdate(cp.id)"><tv-icon name="Refresh" :size="18"/> 更新</el-button>' +
      '                </div>' +
      '              </div>' +
      '            </div>' +
      '            <div v-else class="tv-hint-text tv-mt">该仓库暂无可用插件</div>' +
      '          </div>' +
      '        </div>' +
      '        <tv-empty v-else icon="List" text="仓库目录为空" hint="请先在上方添加仓库源，或使用本地安装"/>' +
      '      </tv-card>' +

      '      <tv-card title="本地安装" icon="Upload">' +
      '        <p class="tv-hint-text">上传插件包 zip（根目录需包含 plugin.json，可含 main.js 与 assets/）或填写单插件清单 URL 直接安装；安装/更新不会覆盖已有用户数据。</p>' +
      '        <div class="tv-browser-plugin-local tv-mt">' +
      '          <div class="tv-browser-plugin-local-row">' +
      '            <div class="tv-browser-plugin-file">' +
      '              <el-button size="large" @click="pickLocalZip"><tv-icon name="Folder" :size="18"/> 选择 zip 文件</el-button>' +
      '              <span v-if="localFileName">{{ localFileName }}<span v-if="localFileSize">（{{ localFileSize }}）</span></span>' +
      '              <span v-else>尚未选择文件</span>' +
      '              <input ref="localFileInput" type="file" accept=".zip,application/zip" class="tv-hidden-input" @change="onLocalFileChange">' +
      '            </div>' +
      '            <el-button size="large" type="primary" :loading="localZipBusy" :disabled="!localFile" @click="installLocalZip"><tv-icon name="Upload" :size="18"/> 上传并安装</el-button>' +
      '          </div>' +
      '          <div class="tv-browser-plugin-local-row">' +
      '            <el-input v-model="localUrl" size="large" clearable placeholder="单插件清单 URL（https://.../plugin.json）" aria-label="单插件清单 URL" @keyup.enter="installLocalUrl"/>' +
      '            <el-button size="large" type="primary" plain :loading="localUrlBusy" @click="installLocalUrl"><tv-icon name="Download" :size="18"/> 从 URL 安装</el-button>' +
      '          </div>' +
      '        </div>' +
      '      </tv-card>' +

      '      <tv-card title="登录态清理" icon="Key">' +
      '        <p class="tv-hint-text">网页视频登录态由电视 WebView 自动保存（扫码登录后天然保留）。如需清除某个平台的登录态，输入平台网址后点击「清除登录态」。</p>' +
      '        <div class="tv-browser-plugin-clear tv-mt">' +
      '          <el-input v-model="clearCookieUrl" size="large" clearable placeholder="平台网址（如 https://www.bilibili.com）" aria-label="要清除登录态的网址" @keyup.enter="clearLogin"/>' +
      '          <el-button size="large" type="danger" plain :loading="clearCookieBusy" @click="clearLogin"><tv-icon name="Delete" :size="18"/> 清除登录态</el-button>' +
      '        </div>' +
      '      </tv-card>' +
      '    </template>' +
      '  </template>' +

      '  <template v-else-if="view === \'debug\'">' +
      '    <tv-card title="WebView 控制" icon="Warning">' +
      '      <p class="tv-hint-text">当电视端网页视频卡死、渲染进程崩溃或无响应时，可重建当前 WebView 实例并重新加载原频道，或强制关闭当前页面。</p>' +
      '      <div class="tv-row tv-row-gap tv-mt">' +
      '        <el-button size="large" type="primary" :loading="rebuildBusy" @click="rebuildWebView"><tv-icon name="Refresh" :size="18"/> 重建 WebView</el-button>' +
      '        <el-button size="large" type="danger" :loading="forceStopBusy" @click="forceStopWebView"><tv-icon name="Delete" :size="18"/> 强制结束 WebView</el-button>' +
      '      </div>' +
      '    </tv-card>' +
      '    <tv-card title="内核管理" icon="Monitor">' +
      '      <p class="tv-hint-text">下载或上传新版 WebView 内核 APK，选中后重启应用即可在应用内使用新内核（仅影响本应用，不改系统）。未选择时使用系统 WebView。下载直连失败会自动切换内置加速源。</p>' +
      '      <div class="tv-browser-debug-list tv-mt" v-if="kernelState">' +
      '        <div class="tv-browser-debug-row"><div class="tv-browser-debug-msg"><b>当前使用的内核：</b>{{ kernelCurrentName() }}' +
      '          <span class="tv-kernel-badge">{{ kernelCurrentBadge() }}</span>' +
      '          <template v-if="kernelState.upgradeFailed">（{{ kernelState.lastApplyError || \'未知原因\' }}）</template>' +
      '        </div></div>' +
      '        <div class="tv-browser-debug-row" v-if="kernelState.downloading"><div class="tv-browser-debug-msg"><b>正在下载：</b>{{ kernelState.downloadingLabel || \'-\' }} · {{ kernelDownloadText() }}' +
      '            <el-button size="small" type="danger" plain class="tv-ml" @click="cancelKernelDownload">取消下载</el-button></div></div>' +
      '        <div class="tv-browser-debug-row" v-if="kernelState.lastDownload"><div class="tv-browser-debug-msg">最近一次下载：{{ kernelState.lastDownload }}</div></div>' +
      '        <div class="tv-browser-debug-row" v-if="kernelState.approvedId"><div class="tv-browser-debug-msg">已选内核：{{ kernelActiveLabel() }}' +
      '          <template v-if="kernelState.restartRequired">（需重启应用生效）</template><template v-else>（已生效）</template>' +
      '        </div></div>' +
      '      </div>' +
      '      <div class="tv-row tv-row-gap tv-mt">' +
      '        <el-button size="large" type="danger" :loading="kernelRestartBusy" @click="restartApp"><tv-icon name="Refresh" :size="18"/> 重启应用</el-button>' +
      '        <el-button size="large" @click="loadKernelCatalog" :loading="kernelCatalogBusy">获取可用内核列表</el-button>' +
      '        <el-button size="large" plain @click="clearKernel">恢复系统内核</el-button>' +
      '      </div>' +
      '      <div class="tv-row tv-row-gap tv-mt">' +
      '        <el-button size="large" @click="pickKernelFile">选择本地 APK</el-button>' +
      '        <span class="tv-hint-text">{{ kernelLocalFileName || \'未选择文件\' }}</span>' +
      '        <el-button size="large" type="primary" :loading="kernelLocalBusy" :disabled="!kernelLocalFile" @click="uploadKernel">上传并安装</el-button>' +
      '        <input ref="kernelLocalInput" type="file" accept=".apk,application/vnd.android.package-archive" class="tv-hidden-input" @change="onKernelFileChange">' +
      '      </div>' +
      '      <div v-if="kernelCatalogError" class="tv-browser-group-error">{{ kernelCatalogError }}</div>' +
      '      <div v-if="kernelState && kernelState.installed && kernelState.installed.length" class="tv-browser-debug-list tv-mt">' +
      '        <div class="tv-browser-debug-row" v-for="k in kernelState.installed" :key="k.id">' +
      '          <div class="tv-browser-debug-meta">{{ k.name }} · {{ k.package || \'-\' }} {{ k.version || \'\' }} · {{ k.arch || \'\' }}' +
      '            <template v-if="k.active">【已生效】</template><template v-else-if="k.approved">【已选，待重启】</template></div>' +
      '          <div class="tv-row tv-row-gap">' +
      '            <el-button size="small" type="primary" :loading="kernelBusyId === k.id" :disabled="k.approved && k.active" @click="activateKernel(k.id)">选择此内核</el-button>' +
      '            <el-button size="small" type="danger" plain :loading="kernelUninstallBusy === k.id" :disabled="k.active" @click="uninstallKernel(k)">卸载</el-button>' +
      '          </div>' +
      '        </div>' +
      '      </div>' +
      '      <div v-if="kernelCatalog && kernelCatalog.length" class="tv-browser-debug-list tv-mt">' +
      '        <div class="tv-browser-debug-row" v-for="c in kernelCatalog" :key="c.id">' +
      '          <div class="tv-browser-debug-meta">{{ c.name }} · {{ c.package }} {{ c.version }} · {{ c.arch }} · min API {{ c.minApi }}</div>' +
      '          <div class="tv-hint-text tv-kernel-url">{{ c.url }}</div>' +
      '          <div class="tv-row tv-row-gap">' +
      '            <el-button size="small" :loading="kernelDownloadBusy === c.id" :disabled="!!kernelDownloadBusy && kernelDownloadBusy !== c.id" @click="downloadKernel(c)">下载并安装</el-button>' +
      '            <el-button size="small" @click="copyKernelUrl(c)">复制地址</el-button>' +
      '          </div>' +
      '        </div>' +
      '      </div>' +
      '    </tv-card>' +
      '    <tv-card title="内核探测" icon="Monitor">' +
      '      <p class="tv-hint-text">检测电视 Android 版本、CPU 架构、当前 WebView 版本以及设备上可用的候选内核，用于判断能否切换或升级内核。</p>' +
      '      <div class="tv-row tv-row-gap tv-mt">' +
      '        <el-button size="large" :loading="kernelProbeBusy" @click="probeKernel">探测内核</el-button>' +
      '      </div>' +
      '      <div v-if="kernelProbeError" class="tv-browser-group-error">{{ kernelProbeError }}</div>' +
      '      <div v-if="kernelProbeText" class="tv-browser-debug-list tv-mt">' +
      '        <div class="tv-browser-debug-row"><div class="tv-browser-debug-msg">{{ kernelProbeText }}</div></div>' +
      '      </div>' +
      '    </tv-card>' +
      '    <tv-card title="DRM 能力检测" icon="Key">' +
      '      <p class="tv-hint-text">检测电视设备 Widevine 等级与当前 WebView 的 EME 支持情况。需先在电视打开任意网页视频页面。</p>' +
      '      <div class="tv-row tv-row-gap tv-mt">' +
      '        <el-button size="large" :loading="drmProbeBusy" @click="probeDrm">检测 DRM</el-button>' +
      '      </div>' +
      '      <div v-if="drmProbeError" class="tv-browser-group-error">{{ drmProbeError }}</div>' +
      '      <div v-if="drmProbeText" class="tv-browser-debug-list tv-mt">' +
      '        <div class="tv-browser-debug-row"><div class="tv-browser-debug-msg">{{ drmProbeText }}</div></div>' +
      '      </div>' +
      '    </tv-card>' +
      '    <tv-card title="JS 执行" icon="MagicStick">' +
      '      <p class="tv-hint-text">在当前打开的网页视频页面里执行一段 JS 表达式并返回结果（最长 4000 字符，5 秒超时）。示例：document.title、location.href。</p>' +
      '      <div class="tv-mt">' +
      '        <el-input v-model="evalJsCode" type="textarea" :rows="4" placeholder="输入 JS 表达式，例如 document.title 或 1+1" />' +
      '      </div>' +
      '      <div class="tv-row tv-row-gap tv-mt">' +
      '        <el-button size="large" type="primary" :loading="evalJsBusy" @click="runEvalJs">执行</el-button>' +
      '      </div>' +
      '      <div v-if="evalJsError" class="tv-browser-group-error">{{ evalJsError }}</div>' +
      '      <div v-if="evalJsResult" class="tv-browser-debug-list tv-mt">' +
      '        <div class="tv-browser-debug-row"><div class="tv-browser-debug-msg" style="white-space:pre-wrap;word-break:break-all;">{{ evalJsResult }}</div></div>' +
      '      </div>' +
      '    </tv-card>' +
      '    <tv-card title="调试日志" icon="Warning">' +
      '      <div class="tv-row tv-row-gap tv-mb">' +
      '        <el-button size="large" :loading="debugLoading" @click="loadDebug">刷新</el-button>' +
      '        <el-button size="large" type="danger" plain @click="clearDebug">清空日志</el-button>' +
      '      </div>' +
      '      <div v-if="debugError" class="tv-hint-text">{{ debugError }}</div>' +
      '      <div v-if="!debugLogs.length" class="tv-hint-text">暂无调试日志</div>' +
      '      <div v-else class="tv-browser-debug-list">' +
      '        <div v-for="l in debugLogs" :key="l.seq" class="tv-browser-debug-row">' +
      '          <div class="tv-browser-debug-meta">{{ fmtLogTime(l.time) }} · {{ l.pluginId || \'-\' }} · {{ l.mode }} · {{ l.phase }} · {{ l.event }} · {{ l.code || \'ok\' }}</div>' +
      '          <div class="tv-browser-debug-msg">{{ l.message }}</div>' +
      '          <div v-if="l.stack" class="tv-browser-debug-stack">{{ l.stack }}</div>' +
      '        </div>' +
      '      </div>' +
      '    </tv-card>' +
      '  </template>' +
      '</div>'
  });

  global.tvPages = global.tvPages || {};
  global.tvPages.BrowserPage = BrowserPage;
})(window);
