/* ============================================================
 * 应用管理页（AppPage）
 * 功能：应用列表、运行、卸载、安装 APK（带进度）、打开系统设置
 * ============================================================ */
(function (global) {
  'use strict';
  var Vue = global.Vue;
  var api = global.tvApi;
  var UI = global.tvUi;
  var ref = Vue.ref, onMounted = Vue.onMounted;
  var store = api.store;

  var AppPage = Vue.defineComponent({
    name: 'AppPage',
    components: {
      TvPageHead: UI.TvPageHead, TvCard: UI.TvCard, TvIcon: UI.TvIcon,
      TvActionBtn: UI.TvActionBtn, TvEmpty: UI.TvEmpty, TvProgress: UI.TvProgress, TvPill: UI.TvPill
    },
    setup: function () {
      var apps = ref([]);
      var loading = ref(false);
      var showSystem = ref(false);
      var fileInput = ref(null);
      var apkFile = ref(null);
      var autoInstall = ref(true);
      var uploadPercent = ref(0);
      var uploadStatus = ref('');
      var uploading = ref(false);
      var busyPkg = ref('');

      function load() {
        loading.value = true;
        api.post(api.urls.apps, { system: showSystem.value }).then(function (data) {
          loading.value = false;
          apps.value = Array.isArray(data) ? data : [];
        }, function () { loading.value = false; });
      }

      function run(app) {
        api.post(api.urls.run, { packageName: app.packageName }).then(function (res) {
          if (res === null) return;
          if (typeof res === 'string' && res.indexOf('error:') === 0) {
            api.toast.err('打开失败：' + res.substring(6));
          } else {
            api.toast.ok('已在电视上打开「' + (app.lable || app.packageName) + '」');
          }
        });
      }

      function uninstall(app) {
        var box = global.ElementPlus.ElMessageBox;
        var name = app.lable || app.packageName;
        box.confirm('确定要卸载「' + name + '」吗？', '卸载应用', {
          type: 'warning', confirmButtonText: '继续', cancelButtonText: '取消'
        }).then(function () {
          return box.confirm('卸载后无法恢复，再次确认卸载「' + name + '」？', '再次确认', {
            type: 'warning', confirmButtonText: '确认卸载', cancelButtonText: '取消'
          });
        }).then(function () {
          busyPkg.value = app.packageName;
          return api.post(api.urls.uninstall, { packageName: app.packageName });
        }).then(function (data) {
          busyPkg.value = '';
          if (!data) return;
          if (data.code === 'ok') {
            api.toast.ok('卸载成功');
            setTimeout(load, 1500);
          } else if (data.code === 'launch') {
            api.toast.warn('已打开系统卸载界面，请在电视上确认卸载');
            setTimeout(load, 3000);
          } else {
            api.toast.err('卸载失败：' + (data.msg || '未知原因'));
          }
        }).catch(function () { busyPkg.value = ''; });
      }

      function openSettings() {
        api.post(api.urls.runSystem, { packageName: 'android.settings.SETTINGS' }).then(function (res) {
          if (res === null) return;
          if (typeof res === 'string' && res.indexOf('error:') === 0) {
            api.toast.err('打开系统设置失败：' + res.substring(6));
          } else {
            api.toast.ok('已在电视上打开系统设置');
          }
        });
      }

      function chooseApk() {
        if (fileInput.value) fileInput.value.click();
      }

      function onFileChange(e) {
        var f = e.target.files && e.target.files[0];
        apkFile.value = f || null;
      }

      function uploadApk() {
        if (!apkFile.value) { api.toast.warn('请先选择 APK 文件'); return; }
        var fd = new FormData();
        fd.append('file', apkFile.value);
        fd.append('autoInstall', autoInstall.value);
        uploading.value = true;
        uploadPercent.value = 0;
        uploadStatus.value = '正在上传…';
        var xhr = new XMLHttpRequest();
        xhr.open('POST', api.urls.upload, true);
        xhr.upload.onprogress = function (ev) {
          if (ev.lengthComputable) {
            uploadPercent.value = Math.floor(ev.loaded / ev.total * 100);
            uploadStatus.value = '正在上传… ' + uploadPercent.value + '%';
          }
        };
        xhr.onload = function () {
          uploading.value = false;
          var data = null;
          try { data = JSON.parse(xhr.responseText); } catch (e) { data = null; }
          if (data && data.success) {
            uploadPercent.value = 100;
            uploadStatus.value = data.filePath
              ? ('上传成功，已保存为：' + data.filePath)
              : '上传成功';
            api.toast.ok('APK 上传成功' + (autoInstall.value ? '，已发起安装' : ''));
            apkFile.value = null;
            if (fileInput.value) fileInput.value.value = '';
            setTimeout(load, 2000);
          } else {
            uploadStatus.value = '上传失败：' + ((data && data.message) || '未知错误');
            api.toast.err(uploadStatus.value);
          }
        };
        xhr.onerror = function () {
          uploading.value = false;
          uploadStatus.value = api.NET_MSG;
          api.toast.err(uploadStatus.value);
        };
        xhr.send(fd);
      }

      onMounted(load);

      return {
        apps: apps, loading: loading, showSystem: showSystem, fileInput: fileInput,
        apkFile: apkFile, autoInstall: autoInstall, uploadPercent: uploadPercent,
        uploadStatus: uploadStatus, uploading: uploading, busyPkg: busyPkg,
        load: load, run: run, uninstall: uninstall, openSettings: openSettings,
        chooseApk: chooseApk, onFileChange: onFileChange, uploadApk: uploadApk
      };
    },
    template:
      '<div class="tv-page">' +
      '  <tv-page-head title="应用管理" subtitle="打开、卸载电视上的应用，或安装新的 APK">' +
      '    <template #right>' +
      '      <tv-action-btn label="系统设置" icon="Setting" @click="openSettings"/>' +
      '      <tv-action-btn label="刷新列表" icon="Refresh" :loading="loading" @click="load"/>' +
      '    </template>' +
      '  </tv-page-head>' +

      '  <tv-card title="安装 APK" icon="Upload">' +
      '    <div class="tv-upload-row">' +
      '      <tv-action-btn label="选择 APK 文件" icon="Folder" @click="chooseApk"/>' +
      '      <span class="tv-file-name">{{ apkFile ? apkFile.name : \'尚未选择文件\' }}</span>' +
      '      <input ref="fileInput" type="file" accept=".apk" class="tv-hidden-input" @change="onFileChange">' +
      '    </div>' +
      '    <div class="tv-upload-row">' +
      '      <tv-action-btn label="上传并安装" type="primary" icon="Upload" :loading="uploading" :disabled="!apkFile" @click="uploadApk"/>' +
      '      <el-switch v-model="autoInstall" active-text="上传后自动安装"/>' +
      '    </div>' +
      '    <tv-progress v-if="uploading || uploadPercent > 0 || uploadStatus" :percent="uploadPercent" :status="uploadStatus"/>' +
      '  </tv-card>' +

      '  <tv-card title="已安装的应用" icon="Grid">' +
      '    <template #extra>' +
      '      <el-switch v-model="showSystem" active-text="显示系统应用" @change="load"/>' +
      '    </template>' +
      '    <div v-if="loading" class="tv-loading">正在读取应用列表…</div>' +
      '    <tv-empty v-else-if="!apps.length" icon="Grid" text="没有找到应用" hint="可以打开「显示系统应用」再看看"/>' +
      '    <div v-else class="tv-app-list">' +
      '      <div v-for="app in apps" :key="app.packageName" class="tv-app-item">' +
      '        <img class="tv-app-icon" :src="\'/icon/\' + app.packageName" alt="" @error="$event.target.style.visibility=\'hidden\'">' +
      '        <div class="tv-app-info">' +
      '          <div class="tv-app-name">{{ app.lable || app.packageName }}</div>' +
      '          <div class="tv-app-pkg">{{ app.packageName }}</div>' +
      '        </div>' +
      '        <div class="tv-app-actions">' +
      '          <tv-action-btn label="打开" icon="VideoPlay" @click="run(app)"/>' +
      '          <tv-action-btn v-if="!app.isSysApp" label="卸载" icon="Delete" type="danger" :loading="busyPkg === app.packageName" @click="uninstall(app)"/>' +
      '        </div>' +
      '      </div>' +
      '    </div>' +
      '  </tv-card>' +
      '</div>'
  });

  global.tvPages = global.tvPages || {};
  global.tvPages.AppPage = AppPage;
})(window);
