/* ============================================================
 * 小盒精灵 Web 控制端 —— 影视仓页（搜索 / 详情选集 / 源管理）
 * ============================================================ */
(function (global) {
  'use strict';
  var Vue = global.Vue;
  var api = global.tvApi;
  var UI = global.tvUi;
  var store = api.store;
  var ref = Vue.ref, computed = Vue.computed, onMounted = Vue.onMounted, onUnmounted = Vue.onUnmounted;

  function httpUrl(u) { return /^https?:\/\//i.test(String(u || '')) ? String(u) : ''; }
  function statusLabel(s) {
    return ({ recommended: '推荐', verified: '已验证', pending: '待验证', caution: '需注意', temporarily_unavailable: '暂不可用', removed: '已移除' })[s] || s || '未知';
  }
  function statusTone(s) {
    if (s === 'caution') return 'warn';
    if (s === 'removed' || s === 'temporarily_unavailable') return 'bad';
    return 'good';
  }

  var MoviePage = Vue.defineComponent({
    name: 'MoviePage',
    components: { TvPageHead: UI.TvPageHead, TvCard: UI.TvCard, TvIcon: UI.TvIcon, TvEmpty: UI.TvEmpty, TvPill: UI.TvPill, TvActionBtn: UI.TvActionBtn },
    setup: function () {
      var subview = ref('search');

      // 搜索与详情
      var wd = ref('');
      var searching = ref(false);
      var results = ref([]);
      var total = ref(0);
      var searched = ref(false);
      var detail = ref(null);
      var detailLoading = ref(false);
      var playingEp = ref('');
      var playingEpLine = ref(-1);
      var playingEpIndex = ref(-1);
      var systemBusy = ref(false);

      // 源管理
      var sources = ref([]);
      var sourcesLoaded = ref(false);
      var sourcesLoadBusy = ref(false);
      var sourcesStatus = ref('');
      var lastUpdated = ref(0);
      var updating = ref(false);
      var addName = ref('');
      var addApi = ref('');
      var addBusy = ref(false);
      var toggleBusyKey = ref('');
      var removeBusyKey = ref('');
      var reseedBusy = ref(false);
      var updateTimers = [];

      // 搜索时可选要搜索的源（多选）
      var searchSourceKeys = ref([]);
      var searchSourceInited = false;
      var enabledSources = computed(function () {
        return (sources.value || []).filter(function (s) { return s.enable; });
      });
      var invalidCount = computed(function () {
        return (sources.value || []).filter(function (s) { return !!(s.lastProbeError || '').trim(); }).length;
      });

      // 订阅源（多仓/单仓）
      var subs = ref([]);
      var subsLoaded = ref(false);
      var subUrl = ref('');
      var subName = ref('');
      var subBusy = ref(false);
      var subsStatus = ref('');
      var invalidBusy = ref(false);

      function movieSearch() {
        var q = (wd.value || '').trim();
        if (!q) { api.toast.warn('请先输入要搜索的影视名称'); return; }
        searching.value = true; searched.value = true;
        detail.value = null;
        if (searchSourceKeys.value.length === 0) { searching.value = false; api.toast.warn('请至少选择一个要搜索的源'); return; }
        api.get('/movie/search', { wd: q, sources: searchSourceKeys.value.join(',') }, { timeout: 45000 }).then(function (data) {
          searching.value = false;
          if (!data || data.code !== 0) { results.value = []; total.value = 0; api.toast.err('搜索失败，请稍后重试'); return; }
          results.value = data.list || [];
          total.value = data.total || results.value.length;
        });
      }

      function openDetail(item) {
        if (!item) return;
        detailLoading.value = true;
        detail.value = null;
        api.get('/movie/detail', { source: item.source, id: item.id }, { timeout: 45000 }).then(function (data) {
          detailLoading.value = false;
          if (!data || data.code !== 0 || !data.detail) { api.toast.err('详情加载失败'); return; }
          detail.value = data.detail;
          if (data.detail.name) detail.value._key = data.detail.name + '|' + item.id;
          // 小屏时滚动到详情
          Vue.nextTick(function () {
            var el = document.querySelector('.tv-movie-detail');
            if (el && window.innerWidth <= 980 && el.scrollIntoView) el.scrollIntoView({ behavior: 'smooth', block: 'start' });
          });
        });
      }

      function playEpisode(li, ei, ep) {
        if (!detail.value || !ep || !ep.url) { api.toast.warn('这一集没有播放地址'); return; }
        var line = (detail.value.lines || [])[li];
        var eps = (line && line.eps) || [];
        var urls = [], names = [];
        eps.forEach(function (e) { urls.push(e.url || ''); names.push(e.name || ''); });
        var title = (detail.value.name || '') + ' ' + (ep.name || '');
        playingEp.value = li + '-' + ei;
        playingEpLine.value = li;
        playingEpIndex.value = ei;
        var payload = {
          playUrl: ep.url,
          forceVod: 'true',
          title: title,
          episodeUrls: JSON.stringify(urls),
          episodeNames: JSON.stringify(names),
          episodeIndex: ei
        };
        api.post('/play', payload).then(function (d) {
          playingEp.value = '';
          if (d !== null) api.toast.ok('正在电视上播放：' + title);
        });
      }

      function playSystem() {
        if (!detail.value) return;
        var lines = detail.value.lines || [];
        var li = playingEpLine.value;
        var line = (li >= 0 && lines[li]) ? lines[li] : lines[0];
        var eps = (line && line.eps) || [];
        var ei = (li >= 0 && playingEpIndex.value >= 0 && eps[playingEpIndex.value]) ? playingEpIndex.value : 0;
        var first = eps[ei] || null;
        if (!first) { api.toast.warn('没有可播放的地址'); return; }
        systemBusy.value = true;
        api.post('/play', { playUrl: first.url, forceVod: 'true', useSystem: 'true', title: (detail.value.name || '') + ' ' + (first.name || '') }).then(function (d) {
          systemBusy.value = false;
          if (d !== null) api.toast.ok('已用系统播放器打开');
        });
      }

      function loadSources() {
        sourcesLoadBusy.value = true;
        api.get('/movie/sources').then(function (data) {
          sourcesLoadBusy.value = false;
          sourcesLoaded.value = true;
          if (!data || data.code !== 0 || !data.list) { sourcesStatus.value = '源列表加载失败'; return; }
          sources.value = data.list || [];
          lastUpdated.value = data.lastUpdated || 0;
          var enabledKeys = (sources.value || []).filter(function (s) { return s.enable; }).map(function (s) { return s.key; });
          if (!searchSourceInited) {
            searchSourceKeys.value = enabledKeys.slice();
            searchSourceInited = true;
          } else {
            searchSourceKeys.value = searchSourceKeys.value.filter(function (k) { return enabledKeys.indexOf(k) >= 0; });
          }
        });
      }
      function selectAllSources() { searchSourceKeys.value = enabledSources.value.map(function (s) { return s.key; }); }
      function clearSearchSources() { searchSourceKeys.value = []; }

      function loadSubscriptions() {
        api.get('/movie/subscriptions').then(function (data) {
          if (data && data.code === 0 && data.list) {
            subsLoaded.value = true;
            subs.value = data.list;
          } else if (data) {
            subsLoaded.value = true;
            subs.value = [];
          }
          // 请求失败(data===null)时保持 subsLoaded=false，下次进入源管理会重试
        });
      }
      function addSubscription() {
        var u = (subUrl.value || '').trim();
        if (!u) { api.toast.warn('请填写订阅地址（GitHub 仓库或单仓/多仓 JSON 地址）'); return; }
        if (!/^https?:\/\//i.test(u)) { api.toast.warn('订阅地址需以 http:// 或 https:// 开头'); return; }
        subBusy.value = true; subsStatus.value = '正在解析订阅源…';
        api.post('/movie/addSubscription', { url: u, name: (subName.value || '').trim() }, { timeout: 60000 }).then(function (data) {
          subBusy.value = false;
          if (!data) { subsStatus.value = '请求失败'; return; }
          if (data.code === 'ok') {
            subsStatus.value = data.msg || '已添加';
            api.toast.ok(data.msg || '已添加');
            subUrl.value = ''; subName.value = '';
            loadSubscriptions();
          } else {
            subsStatus.value = data.msg || '添加失败';
            api.toast.err(data.msg || '添加失败');
          }
        });
      }
      function removeSubscription(item) {
        if (!item) return;
        ElementPlus.ElMessageBox.confirm('确定删除订阅「' + (item.name || item.url) + '」吗？', '删除订阅', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
          .then(function () { return api.post('/movie/removeSubscription', { key: item.key }); })
          .then(function (data) {
            if (!data) return;
            if (data.code === 'ok') { api.toast.ok(data.msg || '已删除'); loadSubscriptions(); }
            else api.toast.err(data.msg || '删除失败');
          }).catch(function () {});
      }
      function handleInvalid(mode) {
        var cnt = invalidCount.value;
        if (!cnt) { api.toast.info('当前没有探测失败的无效源'); return; }
        var label = mode === 'delete' ? '删除' : '停用';
        ElementPlus.ElMessageBox.confirm((mode === 'delete' ? '删除后不会再被自动更新恢复。' : '停用后可在列表中随时重新开启。')
          + '确定要' + label + '全部 ' + cnt + ' 个无效源吗？', label + '无效源', { type: 'warning', confirmButtonText: label, cancelButtonText: '取消' })
          .then(function () {
            invalidBusy.value = true;
            return api.post('/movie/disableInvalid', { mode: mode });
          }).then(function (data) {
            invalidBusy.value = false;
            if (!data) return;
            if (data.code === 'ok') { api.toast.ok(data.msg || '已处理'); loadSources(); }
            else api.toast.err(data.msg || '操作失败');
          }).catch(function () { invalidBusy.value = false; });
      }
      function toggleSource(item) {
        if (!item) return;
        toggleBusyKey.value = item.key;
        api.post('/movie/toggleSource', { key: item.key, enable: item.enable ? 'false' : 'true' }).then(function () {
          toggleBusyKey.value = '';
          loadSources();
        });
      }
      function removeSource(item) {
        if (!item) return;
        ElementPlus.ElMessageBox.confirm('确定删除该源「' + (item.name || '') + '」吗？删除后不会被自动更新恢复（可重新添加或点「恢复内置源」）。', '删除源', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
          .then(function () {
            removeBusyKey.value = item.key;
            return api.post('/movie/removeSource', { key: item.key });
          }).then(function (data) {
            removeBusyKey.value = '';
            if (!data) return;
            if (data.code === 'ok') { api.toast.ok(data.msg || '已删除'); loadSources(); }
            else api.toast.err(data.msg || '删除失败');
          }).catch(function () { removeBusyKey.value = ''; });
      }
      function addSource() {
        var n = (addName.value || '').trim();
        var a = (addApi.value || '').trim();
        if (!n || !a) { api.toast.warn('请填写源名称和接口地址'); return; }
        if (!/^https?:\/\//i.test(a)) { api.toast.warn('接口地址需以 http:// 或 https:// 开头'); return; }
        addBusy.value = true;
        sourcesStatus.value = '添加中（正在探测接口）…';
        api.post('/movie/addSource', { name: n, api: a }, { timeout: 60000 }).then(function (data) {
          addBusy.value = false;
          if (!data) { sourcesStatus.value = '添加请求失败'; return; }
          if (data.code === 'ok') {
            sourcesStatus.value = data.msg || '已添加';
            addName.value = ''; addApi.value = '';
            api.toast.ok(data.msg || '已添加');
            loadSources();
          } else {
            sourcesStatus.value = data.msg || '添加失败';
            api.toast.err(data.msg || '添加失败');
          }
        });
      }
      function updateSources() {
        if (updating.value) return;
        updating.value = true;
        sourcesStatus.value = '已开始检查更新，正在后台处理，请稍候…';
        api.post('/movie/updateSources', null, { timeout: 60000 }).then(function (d) {
          if (!d) {
            updating.value = false;
            sourcesStatus.value = '启动更新失败';
            return;
          }
          updateTimers.push(setTimeout(function () { loadSources(); }, 3000));
          updateTimers.push(setTimeout(function () {
            loadSources();
            updating.value = false;
            sourcesStatus.value = '更新完成';
          }, 8000));
        });
      }
      function reseedSources() {
        ElementPlus.ElMessageBox.confirm('恢复内置源（豪华资源、爱坤资源）？已存在或已启用的会保留。', '恢复内置源', { type: 'warning', confirmButtonText: '恢复', cancelButtonText: '取消' })
          .then(function () {
            reseedBusy.value = true;
            return api.post('/movie/reseed');
          }).then(function (data) {
            reseedBusy.value = false;
            if (!data) return;
            if (data.code === 'ok') { api.toast.ok(data.msg || '已恢复'); loadSources(); }
            else api.toast.err(data.msg || '恢复失败');
          }).catch(function () { reseedBusy.value = false; });
      }

      function switchView(v) {
        subview.value = v;
        if (v === 'source') { loadSources(); if (!subsLoaded.value) loadSubscriptions(); }
      }
      function goSearch() { subview.value = 'search'; }

      var playStateText = computed(function () {
        var ps = store.playState || {};
        if (ps.isPlaying) return '电视正在播放：' + (ps.lastPlayUrl || '');
        if (ps.lastPlayError) return '播放出错：' + ps.lastPlayError;
        return '';
      });

      onMounted(function () { loadSources(); });

      onUnmounted(function () {
        updateTimers.forEach(function (t) { clearTimeout(t); });
        updateTimers = [];
      });

      return {
        store: store, subview: subview, playStateText: playStateText,
        wd: wd, searching: searching, results: results, total: total, searched: searched,
        detail: detail, detailLoading: detailLoading, playingEp: playingEp, systemBusy: systemBusy,
        sources: sources, sourcesLoaded: sourcesLoaded, sourcesLoadBusy: sourcesLoadBusy, sourcesStatus: sourcesStatus,
        lastUpdated: lastUpdated, updating: updating, addName: addName, addApi: addApi, addBusy: addBusy,
        toggleBusyKey: toggleBusyKey, removeBusyKey: removeBusyKey, reseedBusy: reseedBusy,
        movieSearch: movieSearch, openDetail: openDetail, playEpisode: playEpisode, playSystem: playSystem,
        loadSources: loadSources, toggleSource: toggleSource, removeSource: removeSource, addSource: addSource,
        updateSources: updateSources, reseedSources: reseedSources, switchView: switchView, goSearch: goSearch,
        searchSourceKeys: searchSourceKeys, enabledSources: enabledSources, invalidCount: invalidCount,
        selectAllSources: selectAllSources, clearSearchSources: clearSearchSources,
        subs: subs, subsLoaded: subsLoaded, subUrl: subUrl, subName: subName, subBusy: subBusy, subsStatus: subsStatus,
        invalidBusy: invalidBusy, addSubscription: addSubscription, removeSubscription: removeSubscription, handleInvalid: handleInvalid,
        safePic: httpUrl, statusLabel: statusLabel, statusTone: statusTone
      };
    },
    template:
      '<div class="tv-page">' +
      '  <tv-page-head title="影视仓" subtitle="搜索影视资源，选一集就能在电视上播放（同一线路会自动连播下一集）"/>' +

      '  <div class="tv-seg">' +
      '    <button type="button" class="tv-seg-btn" :class="{ active: subview === \'search\' }" @click="switchView(\'search\')"><tv-icon name="Search" :size="20"/><span>搜索影视</span></button>' +
      '    <button type="button" class="tv-seg-btn" :class="{ active: subview === \'source\' }" @click="switchView(\'source\')"><tv-icon name="Tools" :size="20"/><span>源管理</span></button>' +
      '  </div>' +

      '  <div v-if="subview === \'search\'" class="tv-movie-search">' +
      '    <tv-card>' +
      '      <div class="tv-row tv-row-gap tv-video-url-row">' +
      '        <el-input v-model="wd" size="large" clearable placeholder="输入影视名称，例如：庆余年" aria-label="搜索影视" @keyup.enter="movieSearch"/>' +
      '        <tv-action-btn label="搜索" icon="Search" type="primary" :loading="searching" @click="movieSearch"/>' +
      '      </div>' +
      '      <div class="tv-movie-src-picker">' +
      '        <div class="tv-movie-src-head">' +
      '          <span class="tv-movie-src-label">搜索范围：</span>' +
      '          <span class="tv-hint-text">已选 {{ searchSourceKeys.length }} / 共 {{ enabledSources.length }} 个启用源（只搜索勾选的源，可控制结果数量）</span>' +
      '          <el-button size="small" @click="selectAllSources">全选</el-button>' +
      '          <el-button size="small" @click="clearSearchSources">清空</el-button>' +
      '        </div>' +
      '        <el-select v-model="searchSourceKeys" multiple collapse-tags collapse-tags-tooltip :max-collapse-tags="4" size="large" style="width:100%" placeholder="选择要搜索的源（可多选）" aria-label="选择搜索源">' +
      '          <el-option v-for="s in enabledSources" :key="s.key" :label="s.name" :value="s.key"/>' +
      '        </el-select>' +
      '      </div>' +
      '      <div v-if="searched" class="tv-hint-text tv-mt">共找到 {{ total }} 个结果，点一个查看可播放的剧集。</div>' +
      '    </tv-card>' +

      '    <div class="tv-movie-split" :class="{ \'has-detail\': detail || detailLoading }">' +
      '      <div class="tv-movie-results">' +
      '        <div v-if="searching" class="tv-loading">正在搜索，请稍候…</div>' +
      '        <tv-empty v-else-if="!searched" icon="Search" text="输入影视名称开始搜索" hint="例如：庆余年、西游记、流浪地球"/>' +
      '        <tv-empty v-else-if="!results.length" icon="Film" text="没有找到相关影视" hint="换个名字再试试，或在「源管理」里检查源是否启用"/>' +
      '        <div v-else class="tv-movie-grid">' +
      '          <button type="button" v-for="(v, i) in results" :key="v.source + \'-\' + v.id + \'-\' + i" class="tv-movie-card" :class="{ active: detail && detail._key === (v.name + \'|\' + v.id) }" @click="openDetail(v)">' +
      '            <div class="tv-movie-pic"><img v-if="safePic(v.pic)" :src="safePic(v.pic)" alt="" loading="lazy" @error="$event.target.style.display=\'none\'"/><tv-icon v-else name="Film" :size="40"/></div>' +
      '            <div class="tv-movie-info">' +
      '              <div class="tv-movie-name">{{ v.name }}<span v-if="v.year" class="tv-movie-year">（{{ v.year }}）</span></div>' +
      '              <div class="tv-movie-source-tag">来源：{{ v.sourceName || v.source || \'未知来源\' }}</div>' +
      '              <div v-if="v.sub" class="tv-movie-sub">{{ v.sub }}</div>' +
      '              <div class="tv-movie-meta"><span v-if="v.actor">{{ v.actor }}</span></div>' +
      '            </div>' +
      '          </button>' +
      '        </div>' +
      '      </div>' +

      '      <div v-if="detail || detailLoading" class="tv-movie-detail">' +
      '        <tv-card>' +
      '          <div v-if="detailLoading" class="tv-loading">正在加载详情…</div>' +
      '          <template v-else-if="detail">' +
      '            <div class="tv-detail-head">' +
      '              <div class="tv-detail-pic"><img v-if="safePic(detail.pic)" :src="safePic(detail.pic)" alt="" @error="$event.target.style.display=\'none\'"/><tv-icon v-else name="Film" :size="44"/></div>' +
      '              <div class="tv-detail-meta">' +
      '                <div class="tv-detail-title">{{ detail.name }}<span v-if="detail.year">（{{ detail.year }}）</span></div>' +
      '                <div v-if="detail.sourceName" class="tv-hint-text">来源：{{ detail.sourceName }}</div>' +
      '                <div v-if="detail.director" class="tv-hint-text">导演：{{ detail.director }}</div>' +
      '                <div v-if="detail.actor" class="tv-hint-text">主演：{{ detail.actor }}</div>' +
      '                <div v-if="detail.blurb" class="tv-detail-blurb">{{ detail.blurb }}</div>' +
      '              </div>' +
      '            </div>' +
      '            <div class="tv-ep-lines">' +
      '              <div v-for="(line, li) in (detail.lines || [])" :key="li" class="tv-ep-line">' +
      '                <div class="tv-ep-flag">线路 {{ li + 1 }}<span v-if="line.flag">：{{ line.flag }}</span></div>' +
      '                <div class="tv-ep-list">' +
      '                  <button type="button" v-for="(ep, ei) in (line.eps || [])" :key="ei" class="tv-ep-btn" :class="{ playing: playingEp === (li + \'-\' + ei) }" :disabled="!ep.url" @click="playEpisode(li, ei, ep)">{{ ep.name || (\'第\' + (ei + 1) + \'集\') }}</button>' +
      '                </div>' +
      '              </div>' +
      '            </div>' +
      '            <div class="tv-row tv-row-gap tv-mt">' +
      '              <el-button size="large" :loading="systemBusy" @click="playSystem"><tv-icon name="VideoPlay" :size="18"/> 用系统播放器播放</el-button>' +
      '              <span class="tv-hint-text">点任意一集即在电视上播放，播完自动连播下一集。</span>' +
      '            </div>' +
      '          </template>' +
      '        </tv-card>' +
      '      </div>' +
      '    </div>' +
      '  </div>' +

      '  <div v-else class="tv-movie-sources">' +
      '    <tv-card title="影视源" icon="Tools">' +
      '      <template #extra>' +
      '        <div class="tv-row tv-row-gap">' +
      '          <el-button size="large" :loading="sourcesLoadBusy" @click="loadSources"><tv-icon name="Refresh" :size="18"/> 刷新列表</el-button>' +
      '          <el-button size="large" type="primary" :loading="updating" @click="updateSources"><tv-icon name="Download" :size="18"/> 检查更新源</el-button>' +
      '          <el-button size="large" :loading="reseedBusy" @click="reseedSources"><tv-icon name="Refresh" :size="18"/> 恢复内置源</el-button>' +
      '        </div>' +
      '      </template>' +
      '      <div class="tv-hint-text">{{ sourcesStatus }}</div>' +
      '      <div class="tv-hint-text">上次更新：{{ lastUpdated ? apiFormatTime(lastUpdated) : \'尚未更新\' }}　共 {{ sources.length }} 个源　无效源 {{ invalidCount }} 个</div>' +
      '      <div class="tv-row tv-row-gap tv-mt">' +
      '        <el-button size="large" type="warning" plain :loading="invalidBusy" :disabled="!invalidCount" @click="handleInvalid(\'disable\')"><tv-icon name="SwitchButton" :size="18"/> 一键停用无效源（{{ invalidCount }}）</el-button>' +
      '        <el-button size="large" type="danger" plain :loading="invalidBusy" :disabled="!invalidCount" @click="handleInvalid(\'delete\')"><tv-icon name="Delete" :size="18"/> 一键删除无效源（{{ invalidCount }}）</el-button>' +
      '      </div>' +
      '      <div class="tv-live-add tv-mt">' +
      '        <el-input v-model="addName" size="large" placeholder="源名称，例如：豪华资源" aria-label="源名称"/>' +
      '        <el-input v-model="addApi" size="large" placeholder="接口地址，例如 https://xxx/api.php/provide/vod/" aria-label="接口地址"/>' +
      '        <el-button size="large" type="primary" :loading="addBusy" @click="addSource"><tv-icon name="Plus" :size="18"/> 添加</el-button>' +
      '      </div>' +
      '      <div v-if="sourcesLoadBusy && !sources.length" class="tv-loading">正在加载源列表…</div>' +
      '      <tv-empty v-else-if="!sources.length" icon="Tools" text="暂无影视源" hint="点「检查更新源」从网络获取，或在上方手动添加"/>' +
      '      <div v-else class="tv-source-list">' +
      '        <div v-for="s in sources" :key="s.key" class="tv-source-item" :class="{ off: !s.enable }">' +
      '          <el-switch :model-value="s.enable" :loading="toggleBusyKey === s.key" @change="toggleSource(s)" aria-label="启用该源"/>' +
      '          <div class="tv-source-info">' +
      '            <div class="tv-source-name">{{ s.name }}<span v-if="s.builtin" class="tv-source-builtin">内置</span></div>' +
      '            <div class="tv-source-api">{{ s.api }}</div>' +
      '            <div v-if="s.lastProbeError" class="tv-source-err">探测错误：{{ s.lastProbeError }}</div>' +
      '          </div>' +
      '          <tv-pill :tone="statusTone(s.status)" :text="statusLabel(s.status)"/>' +
      '          <el-button size="large" type="danger" plain :loading="removeBusyKey === s.key" @click="removeSource(s)">删除</el-button>' +
      '        </div>' +
      '      </div>' +
      '    </tv-card>' +

      '    <tv-card title="订阅源（多仓 / 单仓）" icon="Link">' +
      '      <div class="tv-hint-text">填入 GitHub 仓库地址（如 https://github.com/Lightconer/tvbox-ysc-config 或 https://github.com/Zhou-Li-Bin/Tvbox-QingNing）会自动解析其中多仓和单仓订阅；也可直接填单个单仓/多仓 JSON 或 tvbox 配置地址（含 sites / lives）。</div>' +
      '      <div class="tv-live-add tv-mt">' +
      '        <el-input v-model="subName" size="large" placeholder="备注名称（可选）" aria-label="订阅名称"/>' +
      '        <el-input v-model="subUrl" size="large" placeholder="GitHub 仓库地址 或 单仓/多仓/tvbox JSON 地址" aria-label="订阅地址"/>' +
      '        <el-button size="large" type="primary" :loading="subBusy" @click="addSubscription"><tv-icon name="Plus" :size="18"/> 添加订阅</el-button>' +
      '      </div>' +
      '      <div class="tv-hint-text">{{ subsStatus }}</div>' +
      '      <div v-if="subsLoaded && !subs.length" class="tv-hint-text tv-mt">还没有订阅源。添加后点影视源区的「检查更新源」即可扫描这些订阅里的站点。</div>' +
      '      <div v-else class="tv-source-list tv-mt">' +
      '        <div v-for="sub in subs" :key="sub.key" class="tv-source-item">' +
      '          <div class="tv-source-info">' +
      '            <div class="tv-source-name">{{ sub.name }}<span class="tv-source-kind">{{ sub.kind === \'multi\' ? \'多仓\' : (sub.kind === \'tvbox\' ? \'tvbox 配置\' : \'单仓\') }}</span></div>' +
      '            <div class="tv-source-api">{{ sub.url }}</div>' +
      '            <div v-if="sub.repo" class="tv-hint-text">来源仓库：{{ sub.repo }}</div>' +
      '          </div>' +
      '          <el-button size="large" type="danger" plain @click="removeSubscription(sub)">删除</el-button>' +
      '        </div>' +
      '      </div>' +
      '    </tv-card>' +
      '  </div>' +
      '</div>',
    methods: {
      apiFormatTime: function (ts) { return api.formatTime(ts); }
    }
  });

  global.tvPages = global.tvPages || {};
  global.tvPages.MoviePage = MoviePage;
})(window);
