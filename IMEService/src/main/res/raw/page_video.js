/* ============================================================
 * 小盒精灵 Web 控制端 —— 视频直播页（网络视频 / 电视频道 / 直播源管理）
 * ============================================================ */
(function (global) {
  'use strict';
  var Vue = global.Vue;
  var api = global.tvApi;
  var UI = global.tvUi;
  var store = api.store;
  var ref = Vue.ref, computed = Vue.computed, onMounted = Vue.onMounted, onUnmounted = Vue.onUnmounted, nextTick = Vue.nextTick;

  var URL_RE = /^(https?|rtmps?|mms|ftp|thunder|ed2k):\/\//i;

  function parseTVData(text) {
    var tv = [];
    var lines = String(text || '').split(/\r?\n/);
    var offset = 0;
    while (offset < lines.length) {
      var line = String(lines[offset] || '').trim();
      if (line.length > 2 && line.charAt(0) === '[' && line.charAt(line.length - 1) === ']') {
        var name = line.substring(1, line.length - 1);
        var urls = [];
        offset++;
        while (offset < lines.length) {
          line = String(lines[offset] || '').trim();
          if (line.length > 1) {
            var c = line.charAt(0);
            if (c === '[') break;
            if (c !== '#') {
              var p = line.indexOf('=');
              if (p > 0) {
                var nm = line.substring(0, p).trim();
                var u = line.substring(p + 1).trim();
                if (nm.length && u.length) urls.push({ name: nm, url: u });
              }
            }
          }
          offset++;
        }
        if (urls.length) tv.push({ name: name, urls: urls });
      } else {
        offset++;
      }
    }
    return tv;
  }

  var VideoPage = Vue.defineComponent({
    name: 'VideoPage',
    components: { TvPageHead: UI.TvPageHead, TvCard: UI.TvCard, TvIcon: UI.TvIcon, TvEmpty: UI.TvEmpty, TvPill: UI.TvPill, TvActionBtn: UI.TvActionBtn },
    setup: function () {
      var playUrl = ref('');
      var speedInterval = ref(5);
      var tvGroups = ref([]);
      var tvRaw = ref('');
      var tvLoading = ref(false);
      var tvLoadFailed = ref(false);
      var tvEditing = ref(false);
      var tvDraft = ref('');
      var tvSaving = ref(false);
      var tvFilter = ref('');

      var tvTotal = computed(function () {
        var n = 0;
        tvGroups.value.forEach(function (g) { n += (g.urls || []).length; });
        return n;
      });
      var filteredGroups = computed(function () {
        var kw = (tvFilter.value || '').trim().toLowerCase();
        if (!kw) return tvGroups.value;
        return tvGroups.value.filter(function (g) {
          if ((g.name || '').toLowerCase().indexOf(kw) !== -1) return true;
          return (g.urls || []).some(function (s) { return (s.name || '').toLowerCase().indexOf(kw) !== -1; });
        });
      });

      // 直播源管理面板状态
      var liveOpen = ref(false);
      var liveBusy = ref(false);
      var liveStatus = ref('点击「刷新」获取直播源列表');
      var liveList = ref([]);
      var liveRefreshing = ref(false);
      var liveChecked = ref([]);
      var liveBackups = ref([]);
      var liveBackupsOpen = ref(false);
      var addName = ref('');
      var addUrl = ref('');
      var addBusy = ref(false);
      var applyBusyKey = ref('');
      var mergeBusy = ref(false);
      var restoreBusyFile = ref('');
      var livePollTimer = null;
      var subs = ref([]);
      var subName = ref('');
      var subUrl = ref('');
      var subBusy = ref(false);
      var subsLoaded = ref(false);

      function playUrlNow() {
        var url = (playUrl.value || '').trim();
        if (!URL_RE.test(url)) {
          api.toast.warn('请输入正确的视频地址（http/https/rtmp/mms/ftp/thunder/ed2k）');
          return;
        }
        api.post('/play', { playUrl: url, useSystem: store.useSystem ? 'true' : 'false' }).then(function (d) {
          if (d !== null) api.toast.ok('已发送到电视播放');
        });
      }
      function stopPlay() {
        api.post('/playStop', null).then(function (d) { if (d !== null) api.toast.ok('已发送停止播放指令'); });
      }
      function speedChanged() {
        var v = parseInt(speedInterval.value, 10);
        if (isNaN(v) || v <= 0) { speedInterval.value = 5; v = 5; }
        api.post('/changePlayFFI', { speedInterval: v }, { silent: true });
      }
      function toggleUseSystem(v) {
        store.useSystem = !!v;
        var time = v ? new Date(9998, 1, 1) : new Date(1900, 1, 1);
        document.cookie = 'playUseSystem=' + (v ? '1' : '0') + '; expires=' + time.toUTCString() + '; path=/';
      }
      function loadTV() {
        tvLoading.value = true;
        tvLoadFailed.value = false;
        api.get('/tv.txt', null, { raw: true, silent: true }).then(function (text) {
          tvLoading.value = false;
          if (text === null) {
            // 失败时不显示“没有电视频道”误导，改为明确提示并可重试
            tvLoadFailed.value = true;
            tvRaw.value = '';
            tvGroups.value = [];
            return;
          }
          tvRaw.value = String(text);
          tvGroups.value = parseTVData(tvRaw.value);
        });
      }
      function playTV(s) {
        if (!s || !s.url) return;
        api.post('/play', { playUrl: s.url, useSystem: store.useSystem ? 'true' : 'false' }).then(function (d) {
          if (d !== null) api.toast.ok('正在电视上播放：' + s.name);
        });
      }
      function startEdit() {
        tvDraft.value = tvRaw.value;
        tvEditing.value = true;
      }
      function cancelEdit() { tvEditing.value = false; }
      function saveTV() {
        tvSaving.value = true;
        api.post('/tv.txt', { text: tvDraft.value }).then(function (d) {
          tvSaving.value = false;
          if (String(d).trim() === 'ok') {
            api.toast.ok('直播源已保存');
            tvEditing.value = false;
            loadTV();
          } else {
            api.toast.err('保存失败，请检查内容后重试');
          }
        });
      }

      function liveStatusMsg(msg) { liveStatus.value = msg; }
      function loadLive(force) {
        if (livePollTimer) { clearTimeout(livePollTimer); livePollTimer = null; }
        liveBusy.value = true;
        liveStatusMsg(force ? '正在刷新配置…' : '正在获取直播源…');
        api.get('/live/sources', force ? { refresh: 1 } : null, { timeout: force ? 60000 : 30000 }).then(function (data) {
          liveBusy.value = false;
          if (!data || typeof data !== 'object' || !data.list) { liveStatusMsg('获取失败，请重试'); return; }
          liveList.value = data.list;
          // 勾选集合与最新列表求交，丢弃已不存在的 key
          var keySet = {};
          data.list.forEach(function (it) { if (it && it.key) keySet[it.key] = true; });
          liveChecked.value = liveChecked.value.filter(function (k) { return !!keySet[k]; });
          liveRefreshing.value = !!data.refreshing;
          if (data.refreshing) {
            liveStatusMsg(data.list.length === 0 ? '正在获取配置，请稍候…' : ('已列出 ' + data.list.length + ' 个源，正在后台更新…'));
            livePollTimer = setTimeout(function () { loadLive(false); }, 3000);
          } else {
            liveStatusMsg('共 ' + data.list.length + ' 个直播源' + (data.lastUpdated ? '（更新于 ' + api.formatTime(data.lastUpdated) + '）' : ''));
          }
        });
      }
      function openLive() {
        liveOpen.value = !liveOpen.value;
        if (liveOpen.value) {
          loadLive(false);
          loadSubscriptions();
          nextTick(function () {
            var el = document.getElementById('tvLivePanel');
            if (el && el.scrollIntoView) el.scrollIntoView({ behavior: 'smooth', block: 'start' });
          });
        }
      }
      function toggleLiveCheck(key) {
        var arr = liveChecked.value.slice();
        var i = arr.indexOf(key);
        if (i === -1) arr.push(key); else arr.splice(i, 1);
        liveChecked.value = arr;
      }
      function isLiveChecked(key) { return liveChecked.value.indexOf(key) !== -1; }
      // 可勾选（有 url）的源
      var liveCheckable = computed(function () {
        return liveList.value.filter(function (it) { return it && it.url; });
      });
      var liveAllChecked = computed(function () {
        var list = liveCheckable.value;
        if (!list.length) return false;
        var c = liveChecked.value;
        for (var i = 0; i < list.length; i++) { if (c.indexOf(list[i].key) === -1) return false; }
        return true;
      });
      function toggleLiveAll() {
        if (liveAllChecked.value) { liveChecked.value = []; return; }
        liveChecked.value = liveCheckable.value.map(function (it) { return it.key; });
      }
      function sourceState(item) {
        if (!item || !item.url) return 'unavailable';
        if (item.error) return 'warn';
        return 'ok';
      }
      function applyLive(item) {
        if (!item || !item.url) return;
        ElementPlus.ElMessageBox.confirm('将用该直播源整体替换当前电视频道列表（原列表会自动备份），确定继续？', '应用直播源', { type: 'warning', confirmButtonText: '确定应用', cancelButtonText: '取消' })
          .then(function () {
            applyBusyKey.value = item.key;
            liveStatusMsg('正在下载并更新…');
            return api.post('/live/apply', { url: item.url, name: item.name || '' }, { timeout: 120000 });
          }).then(function (data) {
            applyBusyKey.value = '';
            if (!data) return;
            if (data.code === 'ok') {
              liveStatusMsg('已更新：' + (data.channelCount || 0) + ' 个频道 / ' + (data.sourceCount || 0) + ' 个源');
              api.toast.ok('直播源已更新：' + (data.channelCount || 0) + ' 个频道');
              tvEditing.value = false;
              loadTV();
            } else {
              liveStatusMsg('更新失败');
              api.toast.err('更新失败：' + (data.msg || '未知错误'));
            }
          }).catch(function () { applyBusyKey.value = ''; });
      }
      function mergeLive() {
        var keys = liveChecked.value.slice();
        if (!keys.length) { api.toast.warn('请先勾选要合并的源'); return; }
        ElementPlus.ElMessageBox.confirm('将所选 ' + keys.length + ' 个源合并成列表并替换当前电视频道列表（原列表会自动备份），确定继续？', '合并直播源', { type: 'warning', confirmButtonText: '确定合并', cancelButtonText: '取消' })
          .then(function () {
            mergeBusy.value = true;
            liveStatusMsg('正在合并并应用…');
            return api.post('/live/merge', { keys: keys.join(',') }, { timeout: 180000 });
          }).then(function (data) {
            mergeBusy.value = false;
            if (!data) return;
            if (data.code === 'ok') {
              var msg = '已合并 ' + (data.channelCount || 0) + ' 个频道，' + (data.sourceCount || 0) + ' 个源';
              if (data.failed && data.failed.length) msg += '；' + data.failed.length + ' 个源失败';
              liveStatusMsg(msg);
              api.toast.ok(msg);
              tvEditing.value = false;
              loadTV();
            } else {
              liveStatusMsg('合并失败');
              api.toast.err('合并失败：' + (data.msg || '未知错误'));
            }
          }).catch(function () { mergeBusy.value = false; });
      }
      function addLive() {
        var n = (addName.value || '').trim();
        var u = (addUrl.value || '').trim();
        if (!n) { api.toast.warn('请输入源名称'); return; }
        if (!/^https?:\/\//i.test(u)) { api.toast.warn('请输入以 http:// 或 https:// 开头的直播源地址'); return; }
        addBusy.value = true;
        liveStatusMsg('正在添加并验证…');
        api.post('/live/addSource', { name: n, url: u }, { timeout: 60000 }).then(function (data) {
          addBusy.value = false;
          if (!data) { liveStatusMsg('添加失败'); return; }
          if (data.code === 'ok') {
            addName.value = ''; addUrl.value = '';
            api.toast.ok(data.msg || '已添加自定义源');
            loadLive(false);
          } else {
            liveStatusMsg('添加失败');
            api.toast.err('添加失败：' + (data.msg || '未知错误'));
          }
        });
      }
      function removeLive(item) {
        if (!item || !item.key) return;
        ElementPlus.ElMessageBox.confirm(item.custom ? '确定删除这个自定义直播源吗？' : '确定删除这个直播源吗？删除后刷新时不会再自动出现（重新添加同地址可恢复）。', '删除直播源', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
          .then(function () {
            return api.post('/live/removeSource', { key: item.key });
          }).then(function (data) {
            if (!data) return;
            if (data.code === 'ok') { api.toast.ok('已删除'); loadLive(false); }
            else api.toast.err('删除失败：' + (data.msg || '未知错误'));
          }).catch(function () {});
      }
      function loadSubscriptions() {
        api.get('/live/subscriptions', null, { silent: true }).then(function (data) {
          if (data && data.list) { subs.value = data.list; subsLoaded.value = true; }
        });
      }
      function addSubscription() {
        var n = (subName.value || '').trim();
        var u = (subUrl.value || '').trim();
        if (!n) { api.toast.warn('请输入订阅名称'); return; }
        if (!/^https?:\/\//i.test(u)) { api.toast.warn('请输入以 http:// 或 https:// 开头的订阅地址'); return; }
        subBusy.value = true;
        api.post('/live/addSubscription', { name: n, url: u }, { timeout: 60000 }).then(function (data) {
          subBusy.value = false;
          if (!data) { liveStatusMsg('订阅失败'); return; }
          if (data.code === 'ok') {
            subName.value = ''; subUrl.value = '';
            api.toast.ok(data.msg || '已添加订阅');
            loadSubscriptions();
            loadLive(false);
          } else {
            api.toast.err('订阅失败：' + (data.msg || '未知错误'));
          }
        });
      }
      function removeSubscription(it) {
        if (!it || !it.key) return;
        ElementPlus.ElMessageBox.confirm('确定删除订阅「' + (it.name || '') + '」吗？其生成的源也会一并移除。', '删除订阅', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' })
          .then(function () {
            return api.post('/live/removeSubscription', { key: it.key });
          }).then(function (data) {
            if (!data) return;
            if (data.code === 'ok') { api.toast.ok(data.msg || '已删除订阅'); loadSubscriptions(); loadLive(false); }
            else api.toast.err('删除失败：' + (data.msg || '未知错误'));
          }).catch(function () {});
      }
      function loadBackups() {
        liveBackupsOpen.value = !liveBackupsOpen.value;
        if (!liveBackupsOpen.value) return;
        api.get('/live/backups').then(function (data) {
          liveBackups.value = (data && data.list) ? data.list : [];
        });
      }
      function restoreBackup(file) {
        ElementPlus.ElMessageBox.confirm('确定还原到该备份吗？当前列表会再次自动备份。', '还原备份', { type: 'warning', confirmButtonText: '还原', cancelButtonText: '取消' })
          .then(function () {
            restoreBusyFile.value = file;
            return api.post('/live/restore', { file: file }, { timeout: 60000 });
          }).then(function (data) {
            restoreBusyFile.value = '';
            if (!data) return;
            if (data.code === 'ok') {
              api.toast.ok('已还原到备份');
              liveBackupsOpen.value = false;
              loadTV();
            } else {
              api.toast.err('还原失败：' + (data.msg || '未知错误'));
            }
          }).catch(function () { restoreBusyFile.value = ''; });
      }

      onMounted(function () {
        loadTV();
      });
      onUnmounted(function () { if (livePollTimer) clearTimeout(livePollTimer); });

      return {
        store: store, playUrl: playUrl, speedInterval: speedInterval,
        tvGroups: tvGroups, tvLoading: tvLoading, tvLoadFailed: tvLoadFailed, tvEditing: tvEditing, tvDraft: tvDraft, tvSaving: tvSaving,
        tvFilter: tvFilter, tvTotal: tvTotal, filteredGroups: filteredGroups,
        playUrlNow: playUrlNow, stopPlay: stopPlay, speedChanged: speedChanged, toggleUseSystem: toggleUseSystem,
        loadTV: loadTV, playTV: playTV, startEdit: startEdit, cancelEdit: cancelEdit, saveTV: saveTV,
        liveOpen: liveOpen, liveBusy: liveBusy, liveStatus: liveStatus, liveList: liveList, liveRefreshing: liveRefreshing,
        liveBackups: liveBackups, liveBackupsOpen: liveBackupsOpen, liveChecked: liveChecked, addName: addName, addUrl: addUrl, addBusy: addBusy,
        applyBusyKey: applyBusyKey, mergeBusy: mergeBusy, restoreBusyFile: restoreBusyFile,
        openLive: openLive, loadLive: loadLive, toggleLiveCheck: toggleLiveCheck, isLiveChecked: isLiveChecked,
        sourceState: sourceState, applyLive: applyLive, mergeLive: mergeLive, addLive: addLive, removeLive: removeLive,
        liveCheckable: liveCheckable, liveAllChecked: liveAllChecked, toggleLiveAll: toggleLiveAll,
        loadBackups: loadBackups, restoreBackup: restoreBackup,
        subs: subs, subName: subName, subUrl: subUrl, subBusy: subBusy, subsLoaded: subsLoaded,
        loadSubscriptions: loadSubscriptions, addSubscription: addSubscription, removeSubscription: removeSubscription
      };
    },
    template:
      '<div class="tv-page">' +
      '  <tv-page-head title="视频直播" subtitle="把视频地址或电视频道发送到电视播放">' +
      '    <template #right><tv-pill :text="store.useSystem ? \'使用系统播放器\' : \'内置播放器\'" icon="VideoPlay" :tone="store.useSystem ? \'warn\' : \'neutral\'"/></template>' +
      '  </tv-page-head>' +

      '  <tv-card title="网络视频" icon="Link">' +
      '    <div class="tv-row tv-row-gap tv-video-url-row">' +
      '      <el-input v-model="playUrl" size="large" clearable placeholder="粘贴视频地址（http / https / rtmp / mms 等）" aria-label="视频地址" @keyup.enter="playUrlNow"/>' +
      '      <tv-action-btn label="远程播放" icon="VideoPlay" type="primary" @click="playUrlNow"/>' +
      '    </div>' +
      '    <div class="tv-row tv-row-wrap tv-row-gap tv-mt">' +
      '      <el-checkbox :model-value="store.useSystem" @change="toggleUseSystem">调用系统播放器</el-checkbox>' +
      '      <span class="tv-speed-item">每次快进 <el-input-number v-model="speedInterval" :min="1" :max="120" size="small" @change="speedChanged"/> 秒</span>' +
      '      <el-button type="danger" plain size="large" @click="stopPlay"><tv-icon name="VideoPause" :size="18"/> 停止播放</el-button>' +
      '    </div>' +
      '    <el-alert v-if="store.playState.lastPlayError" class="tv-mt" type="error" :closable="false" show-icon' +
      '      :title="\'播放出错（\' + (apiFormatClock(store.playState.lastPlayErrorTime) || \'\') + \'）：\' + store.playState.lastPlayError" />' +
      '  </tv-card>' +

      '  <tv-card title="电视节目" icon="VideoCamera">' +
      '    <template #extra>' +
      '      <div class="tv-row tv-row-gap">' +
      '        <el-button size="large" @click="startEdit"><tv-icon name="Edit" :size="18"/> 编辑直播源</el-button>' +
      '        <el-button size="large" @click="loadTV"><tv-icon name="Refresh" :size="18"/> 刷新</el-button>' +
      '        <el-button size="large" type="primary" plain @click="openLive"><tv-icon name="Download" :size="18"/> 直播源管理</el-button>' +
      '      </div>' +
      '    </template>' +

      '    <div v-if="liveOpen" id="tvLivePanel" class="tv-live-panel">' +
      '      <div class="tv-live-head">' +
      '        <div class="tv-live-status">{{ liveStatus }}</div>' +
      '        <div class="tv-row tv-row-gap">' +
      '          <el-button size="large" :loading="liveBusy" @click="loadLive(true)"><tv-icon name="Refresh" :size="18"/> 刷新</el-button>' +
      '          <el-button size="large" @click="loadBackups"><tv-icon name="Clock" :size="18"/> 备份还原</el-button>' +
      '          <el-button size="large" @click="liveOpen = false">收起</el-button>' +
      '        </div>' +
      '      </div>' +

      '      <div v-if="liveBackupsOpen" class="tv-live-backups">' +
      '        <div v-if="!liveBackups.length" class="tv-hint-text">暂无备份</div>' +
      '        <div v-for="b in liveBackups" :key="b.file" class="tv-backup-item">' +
      '          <span>{{ apiFormatTime(b.time) }}（{{ Math.round((b.size || 0) / 1024) }} KB）</span>' +
      '          <el-button size="large" :loading="restoreBusyFile === b.file" @click="restoreBackup(b.file)">还原</el-button>' +
      '        </div>' +
      '      </div>' +

      '      <div class="tv-live-subcard">' +
      '        <div class="tv-live-subhead">订阅直播源（tvbox 配置 / M3U / TXT）</div>' +
      '        <div class="tv-live-add">' +
      '          <el-input v-model="subName" size="large" placeholder="订阅名称，例如：我的直播订阅" aria-label="订阅名称"/>' +
      '          <el-input v-model="subUrl" size="large" placeholder="tvbox 配置或 M3U/TXT 地址" aria-label="订阅地址"/>' +
      '          <el-button size="large" type="primary" :loading="subBusy" @click="addSubscription"><tv-icon name="Plus" :size="18"/> 添加订阅</el-button>' +
      '        </div>' +
      '        <div v-if="subs.length" class="tv-live-subs">' +
      '          <div v-for="it in subs" :key="it.key" class="tv-live-subitem">' +
      '            <span class="tv-live-subname">{{ it.name }}<span class="tv-live-subkind">{{ it.kind === \'tvbox\' ? \'tvbox 配置\' : \'直播列表\' }}</span></span>' +
      '            <span class="tv-live-suburl" :title="it.url">{{ it.url }}</span>' +
      '            <el-button size="large" type="danger" plain @click="removeSubscription(it)">删除</el-button>' +
      '          </div>' +
      '        </div>' +
      '        <div v-else class="tv-hint-text">添加订阅后，tvbox 配置会在每次刷新时自动重扫 lives[]；M3U/TXT 直链会立即生成一个可用源。</div>' +
      '      </div>' +

      '      <div class="tv-live-add">' +
      '        <el-input v-model="addName" size="large" placeholder="源名称，例如：iptv-org 中文" aria-label="源名称"/>' +
      '        <el-input v-model="addUrl" size="large" placeholder="M3U/TXT 地址，例如 https://iptv-org.github.io/iptv/languages/zho.m3u" aria-label="源地址"/>' +
      '        <el-button size="large" type="primary" :loading="addBusy" @click="addLive"><tv-icon name="Plus" :size="18"/> 添加自定义源</el-button>' +
      '      </div>' +

      '      <div class="tv-row tv-row-gap tv-mt">' +
      '        <el-button size="large" :disabled="!liveCheckable.length" @click="toggleLiveAll"><tv-icon name="Check" :size="18"/> {{ liveAllChecked ? \'取消全选\' : \'全选\' }}</el-button>' +
      '        <el-button size="large" type="primary" :loading="mergeBusy" :disabled="!liveChecked.length" @click="mergeLive">' +
      '          <tv-icon name="Check" :size="18"/> 合并所选并应用（已选 {{ liveChecked.length }} 个）' +
      '        </el-button>' +
      '        <span class="tv-hint-text">勾选多个源可合并成一个列表；也可直接点某个源的「应用」只用它。可用「全选」一次勾选全部可用源。</span>' +
      '      </div>' +

      '      <div v-if="liveBusy && !liveList.length" class="tv-loading">正在加载直播源…</div>' +
      '      <tv-empty v-else-if="!liveList.length" icon="Link" text="暂无直播源" hint="点「刷新」从网络获取，或在上方添加自定义源"/>' +
      '      <div v-else class="tv-live-list">' +
      '        <div v-for="it in liveList" :key="it.key" class="tv-live-item" :class="\'is-\' + sourceState(it)">' +
      '          <label class="tv-live-check">' +
      '            <input type="checkbox" :checked="isLiveChecked(it.key)" :disabled="!it.url" @change="toggleLiveCheck(it.key)">' +
      '          </label>' +
      '          <div class="tv-live-info">' +
      '            <div class="tv-live-name">{{ it.name || (it.url ? \'未命名源\' : \'（不可用）\') }}</div>' +
      '            <div class="tv-live-from">来源：{{ it.configName || \'-\' }}<span v-if="it.error"> ｜ {{ it.error }}</span></div>' +
      '            <div v-if="it.url" class="tv-live-url" :title="it.url">{{ it.url }}</div>' +
      '          </div>' +
      '          <div class="tv-live-actions">' +
      '            <el-button v-if="it.url" size="large" type="primary" :loading="applyBusyKey === it.key" @click="applyLive(it)">应用</el-button>' +
      '            <el-button v-if="it.url" size="large" type="danger" plain @click="removeLive(it)">删除</el-button>' +
      '          </div>' +
      '        </div>' +
      '      </div>' +
      '    </div>' +
      '    <div v-if="tvEditing" class="tv-tv-editor">' +
      '      <el-alert type="info" :closable="false" title="格式：[分组名] 单独一行，下面每行写「频道名=播放地址」；保存后立即生效。"/>' +
      '      <el-input v-model="tvDraft" type="textarea" :rows="12" class="tv-mt" aria-label="直播源文本"/>' +
      '      <div class="tv-row tv-row-gap tv-mt">' +
      '        <tv-action-btn label="保存" icon="Check" type="primary" :loading="tvSaving" @click="saveTV"/>' +
      '        <tv-action-btn label="取消" icon="Close" @click="cancelEdit"/>' +
      '      </div>' +
      '    </div>' +

      '    <template v-else>' +
      '      <div class="tv-row tv-row-gap tv-mt">' +
      '        <el-input v-model="tvFilter" size="large" clearable placeholder="搜索频道名，例如：CCTV-1 或 卫视" aria-label="搜索频道"/>' +
      '        <span class="tv-hint-text">共 {{ tvTotal }} 个源</span>' +
      '      </div>' +
      '      <div v-if="tvLoading" class="tv-loading">正在加载频道…</div>' +
      '      <tv-empty v-else-if="!filteredGroups.length && tvLoadFailed" icon="WarningFilled" text="直播列表加载失败" hint="请检查电视连接后重试"><el-button size="large" @click="loadTV">重新加载</el-button></tv-empty>' +
      '      <tv-empty v-else-if="!filteredGroups.length" icon="VideoCamera" text="没有电视频道" hint="可点「编辑直播源」手动填写，或点「直播源管理」从网络获取"/>' +
      '      <div v-else class="tv-channels">' +
      '        <div v-for="g in filteredGroups" :key="g.name" class="tv-channel">' +
      '          <div class="tv-channel-name">{{ g.name }}</div>' +
      '          <div class="tv-channel-sources">' +
      '            <button type="button" v-for="s in g.urls" :key="g.name + \'|\' + s.url" class="tv-source-btn" @click="playTV(s)" :title="s.url">{{ s.name }}</button>' +
      '          </div>' +
      '        </div>' +
      '      </div>' +
      '    </template>' +

      '  </tv-card>' +
      '</div>',
    methods: {
      apiFormatClock: function (ts) { return api.formatClock(ts); },
      apiFormatTime: function (ts) { return api.formatTime(ts); }
    }
  });

  global.tvPages = global.tvPages || {};
  global.tvPages.VideoPage = VideoPage;
})(window);
