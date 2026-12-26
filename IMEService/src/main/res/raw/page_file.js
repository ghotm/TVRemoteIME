/* ============================================================
 * 文件管理页（FilePage）
 * 功能：浏览目录、选择文件/目录、复制/剪切/删除、安装 APK、上传、下载、播放媒体
 * ============================================================ */
(function (global) {
  'use strict';
  var Vue = global.Vue;
  var api = global.tvApi;
  var UI = global.tvUi;
  var ref = Vue.ref, computed = Vue.computed, onMounted = Vue.onMounted;
  var store = api.store;

  var FilePage = Vue.defineComponent({
    name: 'FilePage',
    components: {
      TvPageHead: UI.TvPageHead, TvCard: UI.TvCard, TvIcon: UI.TvIcon,
      TvActionBtn: UI.TvActionBtn, TvEmpty: UI.TvEmpty, TvProgress: UI.TvProgress, TvPill: UI.TvPill
    },
    setup: function () {
      var path = ref('');
      var dirs = ref([]);
      var files = ref([]);
      var parent = ref(null);
      var selected = ref([]);
      var disk = ref(null);
      var loading = ref(false);
      var fileInput = ref(null);
      var uploadPercent = ref(0);
      var uploading = ref(false);
      var uploadName = ref('');

      function load(p) {
        path.value = p || '';
        loading.value = true;
        api.get(api.fileDirUrl(path.value)).then(function (data) {
          loading.value = false;
          if (data && data.dirs) {
            dirs.value = data.dirs;
            files.value = data.files || [];
            parent.value = (data.parent !== undefined) ? data.parent : null;
          } else {
            dirs.value = []; files.value = [];
          }
          selected.value = [];
        }, function () { loading.value = false; });
      }
      function loadDisk() {
        api.get(api.urls.sdcardStat).then(function (d) { if (d) disk.value = d; });
      }
      function enter(d) { load(d.path); }
      function goUp() { if (parent.value !== null && parent.value !== undefined) load(parent.value); }
      function toggle(p) {
        var i = selected.value.indexOf(p);
        if (i >= 0) selected.value.splice(i, 1); else selected.value.push(p);
      }
      function isSelected(p) { return selected.value.indexOf(p) >= 0; }
      function clearSelected() { selected.value = []; }

      // 移动（剪切）暂存：记录待移动的路径
      var moveSrc = ref(null);

      function refresh() { load(path.value); }

      function createFolder() {
        var box = global.ElementPlus.ElMessageBox;
        box.prompt('新文件夹名称', '新建文件夹', {
          type: 'info', confirmButtonText: '创建', cancelButtonText: '取消',
          inputPattern: /^[^/\\]{1,255}$/, inputErrorMessage: '名称不能包含 / 或 \\，长度 1-255'
        }).then(function (r) {
          return api.post('/file/mkdir', { targetPath: path.value, name: r.value });
        }).then(function (data) {
          if (data && data.success) { api.toast.ok('已创建'); load(path.value); }
          else if (data) { api.toast.err(data.error || '创建失败'); }
        }).catch(function () {});
      }

      function renameOrMove(p, oldName) {
        var box = global.ElementPlus.ElMessageBox;
        var isMove = moveSrc.value && moveSrc.value.length;
        box.prompt(isMove ? ('移动 ' + moveSrc.value.length + ' 项到此目录（回车确认）') : '新名称', isMove ? '移动到当前目录' : '重命名 / 移动', {
          type: 'info', confirmButtonText: isMove ? '移动' : '确定', cancelButtonText: '取消',
          inputValue: isMove ? path.value : oldName,
          inputPattern: /^[^/\\]{1,255}$/, inputErrorMessage: '名称不能包含 / 或 \\，长度 1-255'
        }).then(function (r) {
          if (isMove) {
            // 剪切暂存：把所有暂存项移动到输入的目录
            var targets = moveSrc.value.slice();
            moveSrc.value = null;
            return api.post('/file/cut', { targetPath: r.value, paths: targets.join('|') }).then(function (d) {
              if (d === 'ok') { api.toast.ok('移动完成'); load(path.value); }
            });
          }
          return api.post('/file/rename', { path: p, name: path.value + '|' + r.value }).then(function (data) {
            if (data && data.success) { api.toast.ok('已重命名'); load(path.value); }
            else if (data) { api.toast.err(data.error || '操作失败'); }
          });
        }).catch(function () {});
      }

      function startMove() {
        if (!selected.value.length) { api.toast.warn('请先勾选要移动的项'); return; }
        moveSrc.value = selected.value.slice();
        api.toast.info('已放入待移动列表，进入目标目录后点「粘贴到此处」');
      }

      function pasteMove() {
        if (!moveSrc.value || !moveSrc.value.length) return;
        var targets = moveSrc.value.slice();
        moveSrc.value = null;
        api.post('/file/cut', { targetPath: path.value, paths: targets.join('|') }).then(function (d) {
          if (d === 'ok') { api.toast.ok('移动完成'); load(path.value); }
        });
      }

      function deleteOne(targetPath, targetName) {
        var box = global.ElementPlus.ElMessageBox;
        box.confirm('确定要删除「' + targetName + '」吗？', '删除文件', {
          type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消'
        }).then(function () {
          return box.confirm('删除后无法恢复，再次确认删除？', '再次确认', {
            type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消'
          });
        }).then(function () {
          return api.post('/file/delete', { targetPath: path.value, paths: targetPath });
        }).then(function (data) {
          if (data === 'ok') {
            api.toast.ok('删除成功');
            load(path.value);
          } else if (data !== null) {
            api.toast.err('删除失败');
          }
        }).catch(function () {});
      }

      function doAction(action) {
        if (!selected.value.length) return;
        var box = global.ElementPlus.ElMessageBox;
        var actionName = action === 'copy' ? '复制' : action === 'cut' ? '剪切' : '删除';
        var tip = '确定要' + actionName + '选中的 ' + selected.value.length + ' 项吗？';
        var p = box.confirm(tip, actionName + '文件', {
          type: action === 'delete' ? 'warning' : 'info',
          confirmButtonText: '确认' + actionName, cancelButtonText: '取消'
        });
        if (action === 'delete') {
          p = p.then(function () {
            return box.confirm('删除后无法恢复，再次确认删除？', '再次确认', {
              type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消'
            });
          });
        }
        p.then(function () {
          return api.post('/file/' + action, { targetPath: path.value, paths: selected.value.join('|') });
        }).then(function (data) {
          if (data === 'ok') {
            api.toast.ok(actionName + '成功');
            setTimeout(function () { load(path.value); }, 800);
          } else if (data !== null) {
            api.toast.err(actionName + '失败');
          }
        }).catch(function () {});
      }

      function installApks() {
        var apks = selected.value.filter(function (p) { return /\.apk$/i.test(p); });
        if (!apks.length) { api.toast.warn('选中的文件里没有 APK'); return; }
        var box = global.ElementPlus.ElMessageBox;
        box.confirm('确定要安装选中的 ' + apks.length + ' 个 APK 吗？', '安装 APK', {
          type: 'info', confirmButtonText: '安装', cancelButtonText: '取消'
        }).then(function () {
          return api.post(api.urls.fileInstall, { paths: apks.join('|') });
        }).then(function (data) {
          if (data && data.success) {
            api.toast.ok('已发起安装，请在电视上确认');
            selected.value = [];
          } else if (data !== null) {
            api.toast.err('安装失败');
          }
        }).catch(function () {});
      }

      function play(f) {
        api.post(api.urls.play, { playUrl: f.fullPath, useSystem: store.useSystem }).then(function () {
          api.toast.ok('已发送播放指令');
        });
      }

      function downloadUrl(f) { return api.fileDownloadUrl(f.path); }

      function chooseUpload() { if (fileInput.value) fileInput.value.click(); }

      function onUploadChange(e) {
        var f = e.target.files && e.target.files[0];
        if (!f) return;
        uploadName.value = f.name;
        uploading.value = true;
        uploadPercent.value = 0;
        var fd = new FormData();
        fd.append('path', path.value);
        fd.append('file', f);
        var xhr = new XMLHttpRequest();
        xhr.open('POST', api.urls.fileUpload, true);
        xhr.upload.onprogress = function (ev) {
          if (ev.lengthComputable) uploadPercent.value = Math.floor(ev.loaded / ev.total * 100);
        };
        xhr.onload = function () {
          uploading.value = false;
          var data = null;
          try { data = JSON.parse(xhr.responseText); } catch (err) { data = null; }
          if (data && data.success) {
            uploadPercent.value = 100;
            api.toast.ok('文件上传成功');
            load(path.value);
          } else {
            api.toast.err('文件上传失败');
          }
          if (fileInput.value) fileInput.value.value = '';
        };
        xhr.onerror = function () {
          uploading.value = false;
          api.toast.err(api.NET_MSG);
        };
        xhr.send(fd);
      }

      function clearCache() {
        ElementPlus.ElMessageBox.confirm('确定要清除网页上传的临时文件吗？此操作不可恢复。', '清除传送缓存', { type: 'warning', confirmButtonText: '清除', cancelButtonText: '取消' })
          .then(function () {
            return api.post('/clearCache', null);
          }).then(function (d) {
            if (d !== null) { api.toast.ok('已清除传送缓存'); load(path.value); loadDisk(); }
          }).catch(function () {});
      }

      onMounted(function () { load(''); loadDisk(); });

      return {
        path: path, dirs: dirs, files: files, parent: parent, selected: selected,
        disk: disk, loading: loading, fileInput: fileInput, uploadPercent: uploadPercent,
        uploading: uploading, uploadName: uploadName,
        load: load, loadDisk: loadDisk, enter: enter, goUp: goUp, toggle: toggle,
        isSelected: isSelected, clearSelected: clearSelected, doAction: doAction,
        installApks: installApks, play: play, downloadUrl: downloadUrl,
        chooseUpload: chooseUpload, onUploadChange: onUploadChange, clearCache: clearCache, deleteOne: deleteOne, refresh: refresh, createFolder: createFolder, renameOrMove: renameOrMove, startMove: startMove, pasteMove: pasteMove, moveSrc: moveSrc
      };
    },
    template:
      '<div class="tv-page tv-file-page">' +
      '  <tv-page-head title="文件管理" subtitle="浏览、上传、新建、移动、重命名、删除电视上的文件与文件夹">' +
      '    <template #right>' +
      '      <tv-pill v-if="disk" tone="neutral" icon="Coin">{{ \'可用 \' + $formatSize(disk.availableBytes) + \' / 共 \' + $formatSize(disk.totalBytes) }}</tv-pill>' +
      '      <tv-action-btn label="清除传送缓存" icon="Delete" type="danger" plain @click="clearCache"/>' +
      '    </template>' +
      '  </tv-page-head>' +

      '  <tv-card class="tv-file-card" padding="14px 14px 10px">' +
      '    <div class="tv-file-toolbar">' +
      '      <tv-action-btn v-if="parent !== null" label="返回上一级" icon="ArrowUp" type="primary" @click="goUp"/>' +
      '      <tv-action-btn v-else label="返回上一级" icon="ArrowUp" disabled/>' +
      '      <tv-action-btn label="新建文件夹" icon="FolderAdd" type="primary" plain @click="createFolder"/>' +
      '      <tv-action-btn label="上传文件" icon="Upload" type="primary" plain @click="chooseUpload"/>' +
      '      <tv-action-btn v-if="moveSrc && moveSrc.length" label="粘贴（移动 {{ moveSrc.length }} 项）" icon="FolderChecked" type="success" @click="pasteMove"/>' +
      '      <tv-action-btn v-else label="移动所选" icon="Rank" :disabled="!selected.length" @click="startMove"/>' +
      '      <tv-action-btn label="刷新" icon="Refresh" @click="refresh"/>' +
      '      <input ref="fileInput" type="file" class="tv-hidden-input" @change="onUploadChange">' +
      '    </div>' +
      '    <div class="tv-path-bar"><tv-icon name="Folder" :size="20"/><span>{{ path || \'/\' }}</span></div>' +
      '    <div v-if="uploading" class="tv-upload-progress">' +
      '      <tv-progress :percent="uploadPercent" :status="\'正在上传 \' + uploadName"/>' +
      '    </div>' +
      '    <div v-if="selected.length" class="tv-file-actions">' +
      '      <span class="tv-selected-count">已选 {{ selected.length }} 项</span>' +
      '      <tv-action-btn label="安装 APK" icon="Download" type="primary" @click="installApks"/>' +
      '      <tv-action-btn label="复制到当前" icon="CopyDocument" @click="doAction(\'copy\')"/>' +
      '      <tv-action-btn label="移动到当前" icon="Rank" @click="doAction(\'cut\')"/>' +
      '      <tv-action-btn label="删除所选" icon="Delete" type="danger" @click="doAction(\'delete\')"/>' +
      '      <tv-action-btn label="取消选择" icon="Close" @click="clearSelected"/>' +
      '    </div>' +
      '    <div class="tv-file-scroll">' +
      '      <div v-if="loading" class="tv-loading">正在读取文件夹…</div>' +
      '      <tv-empty v-else-if="!dirs.length && !files.length" icon="Folder" text="这个文件夹是空的" hint="可以上传文件、新建文件夹到这里"/>' +
      '      <div v-else class="tv-file-list">' +
      '        <div v-for="d in dirs" :key="\'d\' + d.path" class="tv-file-item tv-file-row" :class="{ selected: isSelected(d.path) }" role="button" tabindex="0" @click="enter(d)" @keyup.enter="enter(d)">' +
      '          <button class="tv-check" :class="{ on: isSelected(d.path) }" :aria-label="\'选择文件夹 \' + d.name" @click.stop="toggle(d.path)">' +
      '            <tv-icon v-if="isSelected(d.path)" name="Check" :size="18"/>' +
      '          </button>' +
      '          <tv-icon name="Folder" :size="26"/>' +
      '          <span class="tv-file-open">{{ d.name }}</span>' +
      '          <tv-pill tone="neutral">文件夹</tv-pill>' +
      '          <div class="tv-file-btns">' +
      '            <tv-action-btn label="重命名" icon="EditPen" @click.stop="renameOrMove(d.path, d.name)"/>' +
      '            <tv-action-btn label="删除" icon="Delete" type="danger" plain @click.stop="deleteOne(d.path, d.name)"/>' +
      '          </div>' +
      '        </div>' +
      '        <div v-for="f in files" :key="\'f\' + f.path" class="tv-file-item tv-file-row" :class="{ selected: isSelected(f.path) }" role="button" tabindex="0" @click="toggle(f.path)" @keyup.enter="toggle(f.path)">' +
      '          <button class="tv-check" :class="{ on: isSelected(f.path) }" :aria-label="\'选择文件 \' + f.name" @click.stop="toggle(f.path)">' +
      '            <tv-icon v-if="isSelected(f.path)" name="Check" :size="18"/>' +
      '          </button>' +
      '          <tv-icon :name="f.isMedia ? \'VideoCamera\' : \'Document\'" :size="26"/>' +
      '          <div class="tv-file-main">' +
      '            <div class="tv-file-name">{{ f.name }}</div>' +
      '            <div class="tv-file-meta">{{ $formatSize(f.size) }}</div>' +
      '          </div>' +
      '          <div class="tv-file-btns">' +
      '            <tv-action-btn v-if="f.isMedia" label="播放" icon="VideoPlay" @click.stop="play(f)"/>' +
      '            <a class="tv-link-btn" :href="downloadUrl(f)" target="_blank" rel="noopener" @click.stop>下载</a>' +
      '            <tv-action-btn label="重命名" icon="EditPen" @click.stop="renameOrMove(f.path, f.name)"/>' +
      '            <tv-action-btn label="删除" icon="Delete" type="danger" plain @click.stop="deleteOne(f.path, f.name)"/>' +
      '          </div>' +
      '        </div>' +
      '      </div>' +
      '    </div>' +
      '  </tv-card>' +
      '</div>'
  });

  global.tvPages = global.tvPages || {};
  global.tvPages.FilePage = FilePage;
})(window);
