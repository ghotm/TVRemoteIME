/* ============================================================
 * 小盒精灵 Web 控制端 —— 根组件、导航壳、全局轮询与挂载
 * ============================================================ */
(function (global) {
  'use strict';
  var Vue = global.Vue;
  var api = global.tvApi;
  var UI = global.tvUi;
  var store = api.store;
  var ref = Vue.ref, computed = Vue.computed, onMounted = Vue.onMounted, onUnmounted = Vue.onUnmounted;

  var NAV_GROUPS = [
    { name: '遥控', items: [
      { tab: 'controls', label: '输入遥控', icon: 'Microphone' },
      { tab: 'touchpad', label: '触摸板', icon: 'Mouse' }
    ] },
    { name: '看视频', items: [
      { tab: 'video', label: '视频直播', icon: 'VideoCamera' },
      { tab: 'movie', label: '影视仓', icon: 'Film' },
      { tab: 'browser', label: '网页视频', icon: 'Link' }
    ] },
    { name: '管理', items: [
      { tab: 'app', label: '应用管理', icon: 'Grid' },
      { tab: 'file', label: '文件管理', icon: 'Folder' }
    ] }
  ];
  var VALID_TABS = ['controls', 'touchpad', 'video', 'movie', 'browser', 'app', 'file'];

  var AppRoot = Vue.defineComponent({
    name: 'TvAppRoot',
    template:
      '<div class="tv-shell">' +
      '  <aside class="tv-side">' +
      '    <div class="tv-brand">' +
      '      <span class="tv-brand-logo" aria-hidden="true">📺</span>' +
      '      <div class="tv-brand-text">' +
      '        <div class="tv-brand-name">小盒精灵</div>' +
      '        <div class="tv-brand-sub">电视助手<span v-if="store.version"> · v{{ store.version }}</span></div>' +
      '      </div>' +
      '    </div>' +
      '    <nav class="tv-nav" aria-label="主导航">' +
      '      <div v-for="g in groups" :key="g.name" class="tv-nav-group">' +
      '        <div class="tv-nav-group-title">{{ g.name }}</div>' +
      '        <div class="tv-nav-items">' +
      '          <button type="button" v-for="it in g.items" :key="it.tab" class="tv-nav-btn" :class="{ active: store.activeTab === it.tab }" @click="go(it.tab)">' +
      '            <tv-icon :name="it.icon" :size="24"/><span class="tv-nav-label">{{ it.label }}</span>' +
      '          </button>' +
      '        </div>' +
      '      </div>' +
      '    </nav>' +
      '    <div class="tv-side-foot">同一 Wi-Fi 下访问本页面即可控制电视</div>' +
      '  </aside>' +
      '  <main class="tv-main">' +
      '    <tv-play-bar/>' +
      '    <component :is="currentPage"/>' +
      '  </main>' +
      '</div>',
    setup: function () {
      var groups = NAV_GROUPS;
      var currentPage = computed(function () { return 'page-' + store.activeTab; });

      function go(tab) {
        if (VALID_TABS.indexOf(tab) === -1) tab = 'controls';
        store.activeTab = tab;
        try { if (global.location.hash !== '#' + tab) global.location.hash = tab; } catch (e) {}
        try { global.scrollTo(0, 0); } catch (e) {}
      }
      function syncFromHash() {
        var h = (global.location.hash || '').replace(/^#\/?/, '');
        if (VALID_TABS.indexOf(h) !== -1) store.activeTab = h;
      }

      var mouseTimer = null, stateTimer = null;

      function pollMouse() {
        if (document.hidden) return;
        api.get('/mouse/status', null, { silent: true }).then(function (d) {
          if (d && typeof d === 'object') store.mouseServiceEnabled = !!d.serviceEnabled;
        });
      }
      function pollPlayState() {
        if (document.hidden) return;
        api.get('/movie/playState', null, { silent: true }).then(function (d) {
          if (d && typeof d === 'object') {
            store.playState = {
              isPlaying: !!d.isPlaying,
              lastPlayUrl: d.lastPlayUrl || '',
              lastPlayError: d.lastPlayError || '',
              lastPlayErrorTime: d.lastPlayErrorTime || 0
            };
          }
        });
      }

      store.stopPlay = function () {
        api.post('/playStop', null).then(function (d) {
          if (d !== null) api.toast.ok('已发送停止播放指令');
          setTimeout(pollPlayState, 800);
        });
      };

      onMounted(function () {
        syncFromHash();
        global.addEventListener('hashchange', syncFromHash);
        api.get('/version', null, { raw: true, silent: true }).then(function (v) {
          if (v !== null && v !== undefined) store.version = String(v).trim();
        });
        pollMouse();
        pollPlayState();
        mouseTimer = setInterval(pollMouse, 10000);
        stateTimer = setInterval(pollPlayState, 5000);
      });
      onUnmounted(function () {
        global.removeEventListener('hashchange', syncFromHash);
        if (mouseTimer) clearInterval(mouseTimer);
        if (stateTimer) clearInterval(stateTimer);
      });

      return { store: store, groups: groups, currentPage: currentPage, go: go };
    }
  });

  function mount() {
    var app = Vue.createApp(AppRoot);
    try {
      app.use(ElementPlus, { locale: global.ElementPlusLocaleZhCn });
    } catch (e) {
      console.error('Element Plus 加载失败', e);
    }
    var icons = global.ElementPlusIconsVue || {};
    Object.keys(icons).forEach(function (k) { app.component(k, icons[k]); });
    UI.register(app);

    var pages = global.tvPages || {};
    var map = {
      'page-controls': 'ControlsPage', 'page-touchpad': 'TouchpadPage', 'page-app': 'AppPage',
      'page-file': 'FilePage', 'page-video': 'VideoPage', 'page-movie': 'MoviePage', 'page-browser': 'BrowserPage'
    };
    Object.keys(map).forEach(function (tag) {
      var comp = pages[map[tag]];
      if (comp) app.component(tag, comp);
    });
    app.config.errorHandler = function (err) { console.error('页面错误：', err); };
    app.mount('#app');
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', mount);
  } else {
    mount();
  }
})(window);
