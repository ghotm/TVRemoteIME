/* ============================================================
 * 小盒精灵 Web 控制端 —— 网页视频页（频道菜单 / 自定义配置 / Cookie 同步）
 * ============================================================ */
(function (global) {
  'use strict';
  var Vue = global.Vue;
  var api = global.tvApi;
  var UI = global.tvUi;
  var store = api.store;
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

  var BrowserPage = Vue.defineComponent({
    name: 'BrowserPage',
    components: { TvPageHead: UI.TvPageHead, TvCard: UI.TvCard, TvIcon: UI.TvIcon, TvEmpty: UI.TvEmpty, TvPill: UI.TvPill, TvActionBtn: UI.TvActionBtn },
    setup: function () {
      var view = ref('channels');           // channels | config | cookie
      var menu = ref({ data: [] });
      var menuLoaded = ref(false);
      var menuLoading = ref(false);
      var menuError = ref('');

      var activeTag = ref('');
      var activeCat = ref('');
      var search = ref('');
      var autoNext = ref(loadAutoNext());

      var openUrl = ref('');
      var openBusy = ref(false);

      var cookieUrl = ref('');
      var cookieText = ref('');
      var cookieBusy = ref(false);
      var cookieStatus = ref('');

      var configDraft = ref({ data: [] });
      var saveBusy = ref(false);
      // 配置视图：表单编辑 / JSON 文本编辑 两种模式；支持本地上传 JSON 配置文件
      var cfgMode = ref('form');          // form | json
      var cfgJson = ref('');
      var cfgJsonErr = ref('');
      var cfgFileInput = ref(null);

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
      function selectCategory(tag) {
        activeCat.value = tag;
        activeTag.value = '';
        var first = categoryGroups.value[0];
        if (first) activeTag.value = first.tag;
      }
      function categoryName(tag) {
        for (var i = 0; i < categories.value.length; i++) {
          if (categories.value[i].tag === tag) return categories.value[i].name;
        }
        return tag || '未分类';
      }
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

      function loadMenu() {
        menuLoading.value = true;
        menuError.value = '';
        api.get(api.urls.browserMenu, null, { timeout: 30000 }).then(function (data) {
          menuLoading.value = false;
          if (!data || !data.data) {
            menuError.value = '读取频道菜单失败，请稍后重试';
            return;
          }
          menu.value = data;
          menuLoaded.value = true;
          if (!activeTag.value && data.data.length) activeTag.value = data.data[0].tag;
        });
      }

      function selectTag(tag) {
        activeTag.value = tag;
        search.value = '';
      }

      function openChannel(vod) {
        if (!vod || !vod.url) return;
        openBusy.value = true;
        api.post(api.urls.browserOpen, {
          name: vod.name || '',
          url: vod.url,
          autoNext: autoNext.value ? 'true' : 'false'
        }).then(function (d) {
          openBusy.value = false;
          if (!d) return;
          if (d.code === 'ok') api.toast.ok('已发送到电视打开：' + (vod.name || ''));
          else api.toast.err('打开失败：' + (d.msg || '未知错误'));
        });
      }

      function openLogin(vod) {
        if (!vod || !vod.loginUrl) return;
        openBusy.value = true;
        api.post(api.urls.browserOpen, {
          name: (vod.name || '') + ' 登录',
          url: vod.loginUrl,
          autoNext: 'false'
        }).then(function (d) {
          openBusy.value = false;
          if (!d) return;
          if (d.code === 'ok') api.toast.ok('已打开登录页，请在电视上扫码登录');
          else api.toast.err('打开登录页失败：' + (d.msg || '未知错误'));
        });
      }

      function openAnyUrl() {
        var u = (openUrl.value || '').trim();
        if (!/^https?:\/\//i.test(u)) { api.toast.warn('请输入以 http:// 或 https:// 开头的网址'); return; }
        openBusy.value = true;
        api.post(api.urls.browserOpen, { name: '', url: u, autoNext: autoNext.value ? 'true' : 'false' }).then(function (d) {
          openBusy.value = false;
          if (!d) return;
          if (d.code === 'ok') api.toast.ok('已发送到电视打开');
          else api.toast.err('打开失败：' + (d.msg || '未知错误'));
        });
      }

      function toggleAutoNext(v) {
        autoNext.value = !!v;
        saveAutoNext(autoNext.value);
        api.toast.ok(autoNext.value ? '已开启自动连播下一集（下次打开频道生效）' : '已关闭自动连播下一集（下次打开频道生效）');
      }

      // ---------- 配置视图
      function cloneMenu() {
        try { return JSON.parse(JSON.stringify(menu.value && menu.value.data ? { data: menu.value.data } : { data: [] })); }
        catch (e) { return { data: [] }; }
      }
      function ensureCategoriesForDraft() {
        var cats = [];
        var seen = {};
        var addCat = function (tag, name) {
          if (!tag || seen[tag]) return;
          seen[tag] = true;
          cats.push({ tag: tag, name: name || tag });
        };
        (menu.value && menu.value.categories || []).forEach(function (c) { addCat(c.tag, c.name); });
        configDraft.value.data.forEach(function (g) { if (g.category) addCat(g.category, categoryName(g.category)); });
        return cats;
      }
      function enterConfig() {
        // 菜单未加载完成时禁止进入配置，避免把未加载的空菜单保存回去清空内置频道
        if (!menuLoaded.value) {
          api.toast.warn('频道菜单尚未加载完成，请稍候再进入配置');
          loadMenu();
          return;
        }
        configDraft.value = cloneMenu();
        cfgMode.value = 'form';
        cfgJsonErr.value = '';
        view.value = 'config';
      }
      // 切换到 JSON 文本模式：把当前表单草稿序列化为 JSON 文本
      function setCfgMode(mode) {
        if (mode === 'json') {
          cfgJson.value = JSON.stringify({ categories: ensureCategoriesForDraft(), data: configDraft.value.data }, null, 2);
          cfgJsonErr.value = '';
        } else {
          // 切回表单：先校验 JSON 是否可解析，解析成功则同步回草稿
          if (!applyCfgJson()) return;
        }
        cfgMode.value = mode;
      }
      // 把 cfgJson 解析并校验后同步进 configDraft；失败时设置 cfgJsonErr 并返回 false
      function applyCfgJson() {
        var raw = (cfgJson.value || '').trim();
        if (!raw) { cfgJsonErr.value = '配置内容为空'; return false; }
        var obj;
        try { obj = JSON.parse(raw); } catch (e) { cfgJsonErr.value = 'JSON 格式错误：' + e.message; return false; }
        if (!obj || !Array.isArray(obj.data)) { cfgJsonErr.value = '缺少 data 数组（格式：{"categories":[...],"data":[{"tag":"...","name":"...","vods":[...]}]}）'; return false; }
        for (var i = 0; i < obj.data.length; i++) {
          var g = obj.data[i];
          if (!g || typeof g !== 'object' || Array.isArray(g)) { cfgJsonErr.value = '第 ' + (i + 1) + ' 个分组格式不正确'; return false; }
          if (g.vods !== undefined && !Array.isArray(g.vods)) { cfgJsonErr.value = '第 ' + (i + 1) + ' 个分组的 vods 应为数组'; return false; }
        }
        configDraft.value = { data: obj.data };
        if (Array.isArray(obj.categories)) {
          // 把 JSON 里的分类清单合并进 menu.categories 以便保存时带上
          var merged = [];
          var seen = {};
          obj.categories.forEach(function (c) { if (c && c.tag && !seen[c.tag]) { seen[c.tag] = true; merged.push({ tag: c.tag, name: c.name || c.tag }); } });
          (menu.value && menu.value.categories || []).forEach(function (c) { if (c && c.tag && !seen[c.tag]) { seen[c.tag] = true; merged.push({ tag: c.tag, name: c.name || c.tag }); } });
          if (menu.value) menu.value.categories = merged;
        }
        cfgJsonErr.value = '';
        return true;
      }
      // 导出当前配置为 JSON 下载
      function exportConfig() {
        if (cfgMode.value === 'json' && !applyCfgJson()) return;
        var text = JSON.stringify({ categories: ensureCategoriesForDraft(), data: configDraft.value.data }, null, 2);
        try {
          var blob = new Blob([text], { type: 'application/json' });
          var a = document.createElement('a');
          a.href = URL.createObjectURL(blob);
          a.download = 'browser_channels.json';
          document.body.appendChild(a);
          a.click();
          setTimeout(function () { URL.revokeObjectURL(a.href); a.remove(); }, 500);
          api.toast.ok('已导出配置文件 browser_channels.json');
        } catch (e) {
          api.toast.err('导出失败：' + e.message);
        }
      }
      // 本地上传 JSON 配置文件：读取并校验后载入 JSON 文本模式
      function pickConfigFile() {
        if (cfgFileInput.value) cfgFileInput.value.value = '';
        if (cfgFileInput.value) cfgFileInput.value.click();
      }
      function onConfigFileChange(ev) {
        var f = ev && ev.target && ev.target.files && ev.target.files[0];
        if (!f) return;
        var reader = new FileReader();
        reader.onload = function () {
          cfgJson.value = String(reader.result || '');
          cfgJsonErr.value = '';
          if (applyCfgJson()) {
            cfgMode.value = 'json';
            cfgJson.value = JSON.stringify({ categories: ensureCategoriesForDraft(), data: configDraft.value.data }, null, 2);
            api.toast.ok('已读取配置文件：' + f.name + '（请检查内容后点「保存配置」生效）');
          } else {
            api.toast.err('导入失败：' + (cfgJsonErr.value || '格式不正确'));
          }
        };
        reader.onerror = function () { api.toast.err('读取文件失败'); };
        reader.readAsText(f, 'utf-8');
      }
      function addGroup() {
        var list = configDraft.value.data;
        var idx = list.length + 1;
        list.push({ tag: 'group' + idx, name: '新分组' + idx, category: activeCat.value || '', vods: [] });
      }
      function removeGroup(gi) {
        ElementPlus.ElMessageBox.confirm('确定删除这个分组及其全部频道吗？', '删除分组', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
          .then(function () { configDraft.value.data.splice(gi, 1); }).catch(function () { });
      }
      function addVod(gi) {
        var g = configDraft.value.data[gi];
        if (!g) return;
        if (!g.vods) g.vods = [];
        g.vods.push({ name: '', url: '', js: '', loginUrl: '', autoNextSelector: '' });
      }
      function removeVod(gi, vi) {
        var g = configDraft.value.data[gi];
        if (g && g.vods) g.vods.splice(vi, 1);
      }
      function saveConfig() {
        if (!menuLoaded.value) {
          api.toast.warn('频道菜单尚未加载完成，已取消保存（避免清空内置频道）');
          return;
        }
        if (cfgMode.value === 'json') {
          if (!applyCfgJson()) { api.toast.err('配置 JSON 有误：' + (cfgJsonErr.value || '格式不正确')); return; }
        }
        // 保留已有分类清单 + 配置中出现的新分类标识
        var cats = ensureCategoriesForDraft();
        saveBusy.value = true;
        api.post(api.urls.browserMenu, { menu: JSON.stringify({ data: configDraft.value.data, categories: cats }) }, { timeout: 60000 }).then(function (d) {
          saveBusy.value = false;
          if (!d) return;
          if (d.code === 'ok') {
            api.toast.ok(d.msg || '已保存');
            loadMenu();
            view.value = 'channels';
          } else {
            api.toast.err('保存失败：' + (d.msg || '未知错误'));
          }
        });
      }

      // ---------- Cookie 视图
      function submitCookie() {
        var u = (cookieUrl.value || '').trim();
        var c = (cookieText.value || '').trim();
        if (!/^https?:\/\//i.test(u)) { api.toast.warn('请输入以 http:// 或 https:// 开头的网址'); return; }
        if (!c) { api.toast.warn('请输入 Cookie 内容'); return; }
        cookieBusy.value = true;
        cookieStatus.value = '';
        api.post(api.urls.browserCookie, { url: u, cookie: c }).then(function (d) {
          cookieBusy.value = false;
          if (!d) return;
          if (d.code === 'ok') { cookieStatus.value = d.msg || '已写入 Cookie'; api.toast.ok(cookieStatus.value); }
          else { cookieStatus.value = d.msg || '写入失败'; api.toast.err('写入失败：' + cookieStatus.value); }
        });
      }
      function clearCookie() {
        var u = (cookieUrl.value || '').trim();
        if (!/^https?:\/\//i.test(u)) { api.toast.warn('请输入要清除登录态的网址'); return; }
        api.post(api.urls.browserCookieClear, { url: u }).then(function (d) {
          if (!d) return;
          if (d.code === 'ok') { cookieStatus.value = d.msg || '已清除登录态'; api.toast.ok(cookieStatus.value); }
          else api.toast.err('清除失败：' + (d.msg || '未知错误'));
        });
      }

      onMounted(function () { loadMenu(); });

      return {
        view: view, menu: menu, menuLoaded: menuLoaded, menuLoading: menuLoading, menuError: menuError,
        activeTag: activeTag, search: search, autoNext: autoNext, openUrl: openUrl, openBusy: openBusy,
        cookieUrl: cookieUrl, cookieText: cookieText, cookieBusy: cookieBusy, cookieStatus: cookieStatus,
        configDraft: configDraft, saveBusy: saveBusy,
        cfgMode: cfgMode, cfgJson: cfgJson, cfgJsonErr: cfgJsonErr, cfgFileInput: cfgFileInput,
        setCfgMode: setCfgMode, applyCfgJson: applyCfgJson, exportConfig: exportConfig, pickConfigFile: pickConfigFile, onConfigFileChange: onConfigFileChange,
        groups: groups, categories: categories, categoryGroups: categoryGroups, catGroupCounts: catGroupCounts,
        activeCat: activeCat, selectCategory: selectCategory, categoryName: categoryName, activeGroup: activeGroup, searchHits: searchHits, searchShown: searchShown, searchTruncated: searchTruncated,
        loadMenu: loadMenu, selectTag: selectTag, openChannel: openChannel, openLogin: openLogin, openAnyUrl: openAnyUrl,
        toggleAutoNext: toggleAutoNext, enterConfig: enterConfig, addGroup: addGroup, removeGroup: removeGroup,
        addVod: addVod, removeVod: removeVod, saveConfig: saveConfig, submitCookie: submitCookie, clearCookie: clearCookie
      };
    },
    template:
      '<div class="tv-page">' +
      '  <tv-page-head title="网页视频" subtitle="点击频道在电视上打开网页版并自动全屏播放；播放中按电视遥控的 MENU 键可侧边切台">' +
      '    <template #right>' +
      '      <div class="tv-row tv-row-gap tv-browser-top">' +
      '        <el-checkbox :model-value="autoNext" @change="toggleAutoNext">自动连播下一集</el-checkbox>' +
      '      </div>' +
      '    </template>' +
      '  </tv-page-head>' +

      '  <div class="tv-seg tv-browser-seg">' +
      '    <button type="button" class="tv-seg-btn" :class="{ active: view === \'channels\' }" @click="view = \'channels\'"><tv-icon name="Menu" :size="18"/> 频道</button>' +
      '    <button type="button" class="tv-seg-btn" :class="{ active: view === \'config\' }" @click="enterConfig"><tv-icon name="Setting" :size="18"/> 自定义配置</button>' +
      '    <button type="button" class="tv-seg-btn" :class="{ active: view === \'cookie\' }" @click="view = \'cookie\'"><tv-icon name="Key" :size="18"/> Cookie 同步</button>' +
      '  </div>' +

      // ---------- 频道视图
      '  <template v-if="view === \'channels\'">' +
      '    <tv-card title="打开网址" icon="Link">' +
      '      <div class="tv-row tv-row-gap tv-browser-url-row">' +
      '        <el-input v-model="openUrl" size="large" clearable placeholder="输入任意网页地址（http:// 或 https://）" aria-label="网页地址" @keyup.enter="openAnyUrl"/>' +
      '        <tv-action-btn label="在电视打开" icon="VideoPlay" type="primary" :loading="openBusy" @click="openAnyUrl"/>' +
      '      </div>' +
      '    </tv-card>' +

      '    <tv-card title="频道" icon="VideoCamera">' +
      '      <div class="tv-row tv-row-gap tv-browser-search-row">' +
      '        <el-input v-model="search" size="large" clearable placeholder="搜索频道名，例如：CCTV-1 或 湖南卫视" aria-label="搜索频道"/>' +
      '      </div>' +

      '      <div v-if="menuLoading" class="tv-loading">正在加载频道菜单…</div>' +
      '      <tv-empty v-else-if="menuError" icon="WarningFilled" :text="menuError" hint="请检查电视连接后重试"><el-button size="large" @click="loadMenu">重新加载</el-button></tv-empty>' +

      '      <template v-else-if="search.trim()">' +
      '        <div class="tv-hint-text tv-mt">共找到 {{ searchHits.length }} 个频道' + '<span v-if="searchTruncated">（仅显示前 {{ searchShown.length }} 个，请继续输入缩小范围）</span>' + '</div>' +
      '        <div v-if="!searchShown.length" class="tv-hint-text tv-mt">没有找到匹配的频道</div>' +
      '        <div v-else class="tv-browser-grid tv-mt">' +
      '          <div v-for="(hit, i) in searchShown" :key="hit.group.tag + \'-\' + i" class="tv-browser-chip">' +
      '            <button type="button" class="tv-browser-btn" :title="hit.vod.url" @click="openChannel(hit.vod)">' +
      '              <span class="tv-browser-name">{{ hit.vod.name }}</span>' +
      '              <span class="tv-browser-group">{{ hit.group.name }}</span>' +
      '            </button>' +
      '            <button v-if="hit.vod.loginUrl" type="button" class="tv-browser-login" title="在电视上打开登录页扫码登录" @click="openLogin(hit.vod)"><tv-icon name="Key" :size="16"/> 登录</button>' +
      '          </div>' +
      '        </div>' +
      '      </template>' +

      '      <template v-else>' +
      '        <div class="tv-row tv-row-wrap tv-row-gap tv-mt" v-if="categories.length" role="tablist" aria-label="频道分类">' +
      '          <button type="button" v-for="c in categories" :key="c.tag" class="tv-browser-cat-btn" :class="{ active: activeCat === c.tag }" @click="selectCategory(c.tag)">{{ c.name }}<span class="tv-browser-group-count">{{ catGroupCounts[c.tag] || 0 }}</span></button>' +
      '        </div>' +
      '        <div class="tv-browser-layout tv-mt">' +
      '          <div class="tv-browser-groups" role="tablist" aria-label="频道分组">' +
      '            <button type="button" v-for="(g, gi) in categoryGroups" :key="g.tag + \'-\' + gi" class="tv-browser-group-btn" :class="{ active: activeGroup && activeGroup.tag === g.tag }" @click="selectTag(g.tag)">' +
      '              <span class="tv-browser-group-name">{{ g.name }}</span>' +
      '              <span class="tv-browser-group-count">{{ (g.vods || []).length }}</span>' +
      '            </button>' +
      '          </div>' +
      '          <div class="tv-browser-channels">' +
      '            <template v-if="activeGroup">' +
      '              <div class="tv-browser-channels-head">{{ activeGroup.name }}<span class="tv-hint-text"> · {{ (activeGroup.vods || []).length }} 个频道</span></div>' +
      '              <div class="tv-browser-grid">' +
      '                <div v-for="(v, i) in (activeGroup.vods || [])" :key="activeGroup.tag + \'-\' + i" class="tv-browser-chip">' +
      '                  <button type="button" class="tv-browser-btn" :title="v.url" @click="openChannel(v)">' +
      '                    <span class="tv-browser-name">{{ v.name }}</span>' +
      '                  </button>' +
      '                  <button v-if="v.loginUrl" type="button" class="tv-browser-login" title="在电视上打开登录页扫码登录" @click="openLogin(v)"><tv-icon name="Key" :size="16"/> 登录</button>' +
      '                </div>' +
      '              </div>' +
      '            </template>' +
      '            <tv-empty v-else icon="VideoCamera" text="暂无频道" hint="可在「自定义配置」里添加分组和频道"/>' +
      '          </div>' +
      '        </div>' +
      '      </template>' +
      '    </tv-card>' +
      '  </template>' +

      // ---------- 配置视图
      '  <template v-else-if="view === \'config\'">' +
      '    <tv-card title="自定义频道配置" icon="Setting">' +
      '      <template #extra>' +
      '        <div class="tv-row tv-row-wrap tv-row-gap">' +
      '          <span class="tv-seg tv-row-gap">' +
      '            <button type="button" class="tv-seg-btn" :class="{ active: cfgMode === \'form\' }" @click="setCfgMode(\'form\')">表单编辑</button>' +
      '            <button type="button" class="tv-seg-btn" :class="{ active: cfgMode === \'json\' }" @click="setCfgMode(\'json\')">配置文件（JSON）</button>' +
      '          </span>' +
      '          <el-button v-if="cfgMode === \'form\'" size="large" @click="addGroup"><tv-icon name="Plus" :size="18"/> 新增分组</el-button>' +
      '          <el-button size="large" @click="pickConfigFile"><tv-icon name="Upload" :size="18"/> 上传配置文件</el-button>' +
      '          <el-button size="large" @click="exportConfig"><tv-icon name="Download" :size="18"/> 导出配置</el-button>' +
      '          <el-button size="large" type="primary" :loading="saveBusy" @click="saveConfig"><tv-icon name="Check" :size="18"/> 保存配置</el-button>' +
      '          <input ref="cfgFileInput" type="file" accept=".json,application/json" class="tv-hidden-input" @change="onConfigFileChange">' +
      '        </div>' +
      '      </template>' +
      '      <template v-if="cfgMode === \'json\'">' +
      '        <p class="tv-hint-text">直接编辑配置文件内容（JSON）：<code>{"categories":[{"tag":"cctv","name":"央视"}],"data":[{"tag":"cctv","name":"央视","category":"cctv","vods":[{"name":"频道名","url":"https://..."}]}]}</code>。可点「上传配置文件」选择本地 JSON 文件载入，改完点「保存配置」生效。</p>' +
      '        <el-input v-model="cfgJson" type="textarea" :rows="22" class="tv-mt tv-browser-cfg-json" placeholder="在此粘贴或编辑 JSON 配置" aria-label="配置 JSON" @input="cfgJsonErr = \'\'" />' +
      '        <el-alert v-if="cfgJsonErr" class="tv-mt" type="error" :closable="false" show-icon :title="cfgJsonErr" />' +
      '      </template>' +
      '      <template v-else>' +
      '      <p class="tv-hint-text">每个频道可填：名称、网址；可选「登录页地址」（点「登录」时电视打开它扫码）、「自定义自动播放 JS」（不填用内置自动播放）、「下一集选择器」（可选 CSS 选择器，用于自动连播定位下一集按钮）。</p>' +
      '      <div v-for="(g, gi) in configDraft.data" :key="gi" class="tv-browser-cfg-group">' +
      '        <div class="tv-row tv-row-gap tv-browser-cfg-head">' +
      '          <el-input v-model="g.tag" size="large" placeholder="分组标识（英文）" style="max-width: 200px" aria-label="分组标识"/>' +
      '          <el-input v-model="g.name" size="large" placeholder="分组名称" style="max-width: 260px" aria-label="分组名称"/>' +
      '          <el-input v-model="g.category" size="large" placeholder="分类标识（如 live/kids/movie）" style="max-width: 200px" aria-label="分类标识"/>' +
      '          <el-button size="large" type="primary" plain @click="addVod(gi)"><tv-icon name="Plus" :size="18"/> 新增频道</el-button>' +
      '          <el-button size="large" type="danger" plain @click="removeGroup(gi)"><tv-icon name="Delete" :size="18"/> 删除分组</el-button>' +
      '        </div>' +
      '        <div v-for="(v, vi) in (g.vods || [])" :key="vi" class="tv-browser-cfg-item">' +
      '          <div class="tv-row tv-row-gap tv-browser-cfg-row">' +
      '            <el-input v-model="v.name" size="large" placeholder="频道名称" style="max-width: 220px" aria-label="频道名称"/>' +
      '            <el-input v-model="v.url" size="large" placeholder="频道网址（https://...）" aria-label="频道网址"/>' +
      '            <el-button size="large" type="danger" plain @click="removeVod(gi, vi)"><tv-icon name="Delete" :size="18"/></el-button>' +
      '          </div>' +
      '          <div class="tv-row tv-row-gap tv-browser-cfg-row">' +
      '            <el-input v-model="v.loginUrl" size="large" placeholder="登录页地址（可选，用于扫码登录）" aria-label="登录页地址"/>' +
      '            <el-input v-model="v.autoNextSelector" size="large" placeholder="下一集按钮选择器（可选，如 .next-btn）" aria-label="下一集选择器"/>' +
      '          </div>' +
      '          <el-input v-model="v.js" type="textarea" :rows="2" class="tv-mt" placeholder="自定义自动播放 JS（可选，不填用内置自动播放）" aria-label="自定义自动播放 JS"/>' +
      '        </div>' +
      '        <div v-if="!(g.vods || []).length" class="tv-hint-text">该分组暂无频道，点「新增频道」添加</div>' +
      '      </div>' +
      '      <tv-empty v-if="!configDraft.data.length" icon="Setting" text="暂无配置" hint="点「新增分组」开始配置，或点「上传配置文件」导入 JSON"/>' +
      '      </template>' +
      '    </tv-card>' +
      '  </template>' +

      // ---------- Cookie 视图
      '  <template v-else>' +
      '    <tv-card title="Cookie 同步（登录态）" icon="Key">' +
      '      <p class="tv-hint-text">在电脑浏览器登录视频平台后，按 F12 打开开发者工具 → Network 里任意请求的 Request Headers → 复制 Cookie 整行（形如 <code>k=v; k2=v2</code>），粘贴到这里即可让电视带上登录态。扫码登录（频道上的「登录」按钮）更简单，优先推荐。</p>' +
      '      <div class="tv-row tv-row-gap tv-browser-url-row tv-mt">' +
      '        <el-input v-model="cookieUrl" size="large" clearable placeholder="平台网址（如 https://www.iqiyi.com）" aria-label="平台网址"/>' +
      '      </div>' +
      '      <el-input v-model="cookieText" type="textarea" :rows="4" class="tv-mt" placeholder="粘贴 Cookie：k=v; k2=v2" aria-label="Cookie 内容"/>' +
      '      <div class="tv-row tv-row-gap tv-mt">' +
      '        <tv-action-btn label="写入 Cookie" icon="Check" type="primary" :loading="cookieBusy" @click="submitCookie"/>' +
      '        <tv-action-btn label="清除该域登录态" icon="Delete" type="danger" plain @click="clearCookie"/>' +
      '      </div>' +
      '      <p v-if="cookieStatus" class="tv-hint-text tv-mt">{{ cookieStatus }}</p>' +
      '    </tv-card>' +
      '  </template>' +
      '</div>'
  });

  global.tvPages = global.tvPages || {};
  global.tvPages.BrowserPage = BrowserPage;
})(window);
