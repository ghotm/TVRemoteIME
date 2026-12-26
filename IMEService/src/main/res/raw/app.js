/* ============================================================
 * 小盒精灵 Web 控制端 —— 页面组件（遥控 / 触摸板 / 应用 / 文件 / 视频直播 / 影视仓）
 * Vue 3 + Element Plus，全局 script 引入，无构建。
 * ============================================================ */
(function (global) {
  'use strict';
  var Vue = global.Vue;
  var api = global.tvApi;
  var UI = global.tvUi;
  var h = Vue.h;
  var ref = Vue.ref, reactive = Vue.reactive, computed = Vue.computed, onMounted = Vue.onMounted,
      onUnmounted = Vue.onUnmounted, watch = Vue.watch, nextTick = Vue.nextTick;
  var store = api.store;

  /* ============================================================
   * 一、输入遥控（controls）
   * ============================================================ */
  var ControlsPage = Vue.defineComponent({
    name: 'ControlsPage',
    components: { TvPageHead: UI.TvPageHead, TvCard: UI.TvCard, TvIcon: UI.TvIcon },
    setup: function () {
      var text = ref('');
      var sending = ref(false);

      // 长按支持：按下发 /keydown，抬起发 /keyup，click 兜底
      var curKey = '';
      var curKeyState = 0; // 0 空闲 1 按下 2 抬起
      var keyTimer = null;
      var keyStart = 0;
      var suppressClickUntil = 0;
      var longPressMs = 100;

      function keyUrl(kind) { return kind === 'down' ? '/keydown' : '/keyup'; }

      function sendKey(code) {
        if (!code) return;
        api.post('/key', { code: code }, { silent: true });
      }
      function sendKeyAction(code, action) {
        // 抬起事件必须与当前按下的键匹配，且仅在处于按下状态时发送一次
        // （document 级捕获兜底会先于按钮抬起触发，避免重复发送 /keyup）
        if (action === 2 && (curKeyState !== 1 || !curKey || curKey !== code)) {
          return;
        }
        curKey = code; curKeyState = action;
        if (action === 1) keyStart = Date.now();
        var loop = function () {
          api.post(keyUrl(action === 1 ? 'down' : 'up'), { code: code }, { silent: true }).then(function () {
            if (curKeyState === 1 && curKey === code && (Date.now() - keyStart < 5000)) {
              keyTimer = setTimeout(loop, longPressMs);
            } else {
              keyTimer = null;
            }
          });
        };
        if (action === 2 && keyTimer) { clearTimeout(keyTimer); keyTimer = null; }
        loop();
      }
      function stopKeyAction() {
        if (keyTimer) { clearTimeout(keyTimer); keyTimer = null; }
        if (curKeyState === 1) {
          curKeyState = 2;
          api.post('/keyup', { code: curKey }, { silent: true });
        }
        keyStart = 0;
      }
      function onKeyDown(e, code) {
        if (e.type === 'touchstart') e.preventDefault(); // 阻止合成 mouse 事件导致双发
        suppressClickUntil = Date.now() + 600;
        sendKeyAction(code, 1);
        if (kbFocused.value && (code === 19 || code === 20 || code === 21 || code === 22 || code === 23)) kbOnDpad(code);
      }
      function onKeyUp(e, code) {
        if (e.type === 'touchend') e.preventDefault();
        sendKeyAction(code, 2);
      }
      function onKeyClick(code) {
        if (Date.now() < suppressClickUntil) return;
        sendKey(code);
      }
      function onTap(code) {
        sendKey(code);
        if (kbFocused.value && (code === 19 || code === 20 || code === 21 || code === 22 || code === 23)) kbOnDpad(code);
      } // 单击类控制键（返回/菜单/音量等）

      // ---------- 虚拟键盘（与电视端键盘一致：底部网格布局，用方向键在按键间移动、按「确定」输入）----------
      // 电视端无法输入中文时，也可以用方向遥控在 TV 屏幕上对着本键盘移动光标选字
      // 布局：每个按键有 (row, col)，光标位置为 {row, col}，随电视发送的方向键同步移动。
      var kbLayout = ref('en');
      var kbShift = ref(false);
      var kbCursor = reactive({ row: 0, col: 0 });
      var kbLayouts = {
        en: [
          ['q','w','e','r','t','y','u','i','o','p'],
          ['a','s','d','f','g','h','j','k','l'],
          ['SHIFT','z','x','c','v','b','n','m','DEL'],
          ['NUM','空格','_','-','.','@','SEND']
        ],
        num: [
          ['1','2','3','4','5','6','7','8','9','0'],
          ['!','@','#','$','%','^','&','*','(',')'],
          ['-','_','+','=','/',':',';',',','.','?'],
          ['ABC','空格','DEL','SEND']
        ]
      };
      function kbRows() { return kbLayouts[kbLayout.value] || kbLayouts.en; }
      function kbCellText(ch) {
        if (ch === 'SHIFT') return '大写';
        if (ch === 'DEL') return '退格';
        if (ch === 'NUM') return '数字';
        if (ch === 'ABC') return '字母';
        if (ch === 'SEND') return '发送到电视';
        if (ch === '空格') return '空格';
        return kbShift.value ? ch.toUpperCase() : ch;
      }
      function kbClampCursor() {
        var rows = kbRows();
        if (kbCursor.row >= rows.length) kbCursor.row = rows.length - 1;
        if (kbCursor.row < 0) kbCursor.row = 0;
        var cols = rows[kbCursor.row].length;
        if (kbCursor.col >= cols) kbCursor.col = cols - 1;
        if (kbCursor.col < 0) kbCursor.col = 0;
      }
      function kbMoveCursor(dr, dc) {
        kbClampCursor();
        var rows = kbRows();
        kbCursor.row = Math.min(rows.length - 1, Math.max(0, kbCursor.row + dr));
        kbCursor.col = Math.min(rows[kbCursor.row].length - 1, Math.max(0, kbCursor.col + dc));
      }
      function kbPressCurrent() {
        kbClampCursor();
        var rows = kbRows();
        var ch = rows[kbCursor.row][kbCursor.col];
        kbPress(ch);
      }
      function kbPress(ch) {
        if (ch === 'SHIFT') { kbShift.value = !kbShift.value; return; }
        if (ch === 'NUM') { kbLayout.value = 'num'; kbCursor.row = 0; kbCursor.col = 0; return; }
        if (ch === 'ABC') { kbLayout.value = 'en'; kbCursor.row = 0; kbCursor.col = 0; return; }
        if (ch === 'DEL') { kbBackspace(); return; }
        if (ch === 'SEND') { submitText(); return; }
        if (ch === '空格') { text.value = (text.value || '') + ' '; return; }
        text.value = (text.value || '') + (kbShift.value ? String(ch).toUpperCase() : ch);
        kbShift.value = false;
      }
      function kbBackspace() {
        var v = text.value || '';
        text.value = v.length ? v.slice(0, -1) : '';
      }
      function kbClear() { text.value = ''; }
      function kbSetLayout(l) { kbLayout.value = l; kbCursor.row = 0; kbCursor.col = 0; kbShift.value = false; }

      // 电视方向键/hover 也能移动键盘光标：方向控制键调用 onTap 时先处理光标
      var kbFocused = ref(true);
      function kbOnDpad(code) {
        if (!kbFocused.value) return false;
        if (code === 19) { kbMoveCursor(-1, 0); return true; }
        if (code === 20) { kbMoveCursor(1, 0); return true; }
        if (code === 21) { kbMoveCursor(0, -1); return true; }
        if (code === 22) { kbMoveCursor(0, 1); return true; }
        if (code === 23) { kbPressCurrent(); return true; }
        return false;
      }

      function submitText() {
        var t = (text.value || '').trim();
        if (!t) return;
        sending.value = true;
        api.post('/text', { text: t }, { silent: true }).then(function (d) {
          if (d !== null) text.value = '';
          sending.value = false;
        });
      }
      function backspace() {
        suppressClickUntil = Date.now() + 600;
        sendKeyAction(67, 1);
      }
      function clearInput() {
        api.post('/key', { code: 'cls' }, { silent: true });
      }

      // 全局兜底：手指滑出按键后在别处抬起，补发 keyup
      function globalUp() { stopKeyAction(); }
      onMounted(function () {
        document.addEventListener('touchend', globalUp, true);
        document.addEventListener('mouseup', globalUp, true);
        document.addEventListener('touchcancel', globalUp, true);
      });
      onUnmounted(function () {
        document.removeEventListener('touchend', globalUp, true);
        document.removeEventListener('mouseup', globalUp, true);
        document.removeEventListener('touchcancel', globalUp, true);
      });

      return {
        text: text, sending: sending, onKeyDown: onKeyDown, onKeyUp: onKeyUp, onKeyClick: onKeyClick,
        onTap: onTap, submitText: submitText, backspace: backspace, clearInput: clearInput,
        kbLayout: kbLayout, kbShift: kbShift, kbCursor: kbCursor, kbLayouts: kbLayouts, kbRows: kbRows, kbCellText: kbCellText,
        kbPress: kbPress, kbBackspace: kbBackspace, kbClear: kbClear, kbSetLayout: kbSetLayout, kbFocused: kbFocused, kbOnDpad: kbOnDpad
      };
    },
    template:
      '<div class="tv-page">' +
      '  <tv-page-head title="输入遥控" subtitle="用手机当遥控器，也能给电视输入文字"/>' +
      '  <div class="tv-remote-layout">' +
      '    <tv-card class="tv-remote-card" padding="18px 14px">' +
      '      <div class="tv-dpad-wrap">' +
      '        <div class="tv-dpad">' +
      '          <div class="tv-dpad-side">' +
      '            <button type="button" class="tv-dpad-fn" @click="onTap(3)" aria-label="主页"><tv-icon name="HomeFilled" :size="20"/><span>主页</span></button>' +
      '            <button type="button" class="tv-dpad-fn" @click="onTap(82)" aria-label="菜单"><tv-icon name="Menu" :size="20"/><span>菜单</span></button>' +
      '          </div>' +
      '          <div class="tv-dpad-center">' +
      '            <button type="button" class="tv-dpad-btn tv-dpad-up" aria-label="上" @mousedown="onKeyDown($event,19)" @touchstart="onKeyDown($event,19)" @mouseup="onKeyUp($event,19)" @touchend="onKeyUp($event,19)" @touchcancel="onKeyUp($event,19)" @click="onKeyClick(19)"><tv-icon name="ArrowUp" :size="28"/></button>' +
      '            <button type="button" class="tv-dpad-btn tv-dpad-left" aria-label="左" @mousedown="onKeyDown($event,21)" @touchstart="onKeyDown($event,21)" @mouseup="onKeyUp($event,21)" @touchend="onKeyUp($event,21)" @touchcancel="onKeyUp($event,21)" @click="onKeyClick(21)"><tv-icon name="ArrowLeft" :size="28"/></button>' +
      '            <button type="button" class="tv-dpad-btn tv-dpad-ok" aria-label="确定" @mousedown="onKeyDown($event,23)" @touchstart="onKeyDown($event,23)" @mouseup="onKeyUp($event,23)" @touchend="onKeyUp($event,23)" @touchcancel="onKeyUp($event,23)" @click="onKeyClick(23)"><span>确定</span></button>' +
      '            <button type="button" class="tv-dpad-btn tv-dpad-right" aria-label="右" @mousedown="onKeyDown($event,22)" @touchstart="onKeyDown($event,22)" @mouseup="onKeyUp($event,22)" @touchend="onKeyUp($event,22)" @touchcancel="onKeyUp($event,22)" @click="onKeyClick(22)"><tv-icon name="ArrowRight" :size="28"/></button>' +
      '            <button type="button" class="tv-dpad-btn tv-dpad-down" aria-label="下" @mousedown="onKeyDown($event,20)" @touchstart="onKeyDown($event,20)" @mouseup="onKeyUp($event,20)" @touchend="onKeyUp($event,20)" @touchcancel="onKeyUp($event,20)" @click="onKeyClick(20)"><tv-icon name="ArrowDown" :size="28"/></button>' +
      '          </div>' +
      '          <div class="tv-dpad-side">' +
      '            <button type="button" class="tv-dpad-fn" @click="onTap(4)" aria-label="返回"><tv-icon name="Back" :size="20"/><span>返回</span></button>' +
      '            <button type="button" class="tv-dpad-fn" @click="onTap(164)" aria-label="音量"><tv-icon name="Mute" :size="20"/><span>静音</span></button>' +
      '          </div>' +
      '        </div>' +
      '        <div class="tv-dpad-vol">' +
      '          <button type="button" class="tv-dpad-volbtn" @click="onTap(24)" aria-label="音量加"><tv-icon name="ArrowUp" :size="18"/><span>音量加</span></button>' +
      '          <button type="button" class="tv-dpad-volbtn" @click="onTap(25)" aria-label="音量减"><tv-icon name="ArrowDown" :size="18"/><span>音量减</span></button>' +
      '        </div>' +
      '      </div>' +
      '    </tv-card>' +
      '    <div class="tv-remote-side">' +
      '      <tv-card title="给电视输入文字" icon="Microphone">' +
      '        <el-input v-model="text" type="textarea" :rows="3" maxlength="500" show-word-limit placeholder="在这里输入文字，点「发送到电视」" aria-label="输入文字"/>' +
      '        <div class="tv-row tv-row-gap tv-mt">' +
      '          <tv-action-btn label="发送到电视" icon="Select" type="primary" :loading="sending" :disabled="!text.trim()" @click="submitText"/>' +
      '          <tv-action-btn label="退格" icon="Back" @mousedown="backspace" @touchstart="backspace"/>' +
      '          <tv-action-btn label="清空输入" icon="Close" @click="clearInput"/>' +
      '        </div>' +
      '        <p class="tv-hint-text">提示：文字输入需要电视上已把「小盒精灵」设为当前输入法，且光标停在输入框里。</p>' +
      '      </tv-card>' +
      '      <tv-card title="虚拟键盘" icon="Grid">' +
      '        <div class="tv-kb-head">' +
      '          <span class="tv-hint-text">用鼠标/手指点击按键，或用电视方向键「上/下/左/右」移动光标、「确定」输入（与电视端键盘一致）</span>' +
      '          <label class="tv-kb-focus"><input type="checkbox" v-model="kbFocused"/> 方向键控制键盘光标</label>' +
      '        </div>' +
      '        <div class="tv-kb-layouts">' +
      '          <button type="button" class="tv-kb-tab" :class="{ active: kbLayout === \'en\' }" @click="kbSetLayout(\'en\')">字母</button>' +
      '          <button type="button" class="tv-kb-tab" :class="{ active: kbLayout === \'num\' }" @click="kbSetLayout(\'num\')">数字符号</button>' +
      '        </div>' +
      '        <div class="tv-kb-grid-wrap">' +
      '          <div v-for="(row, ri) in kbRows()" :key="\'row\' + ri" class="tv-kb-row">' +
      '            <button v-for="(ch, ci) in row" :key="ch + ci" type="button" class="tv-kb-key" :class="{ focused: kbCursor.row === ri && kbCursor.col === ci, wide: ch === \'SHIFT\' || ch === \'SEND\' || ch === \'空格\', send: ch === \'SEND\' }" @click="kbCursor.row = ri; kbCursor.col = ci; kbPress(ch)" @mouseenter="kbCursor.row = ri; kbCursor.col = ci">{{ kbCellText(ch) }}</button>' +
      '          </div>' +
      '        </div>' +
      '        <div class="tv-kb-actions">' +
      '          <el-button size="large" @click="kbBackspace">退格</el-button>' +
      '          <el-button size="large" @click="kbClear">清空</el-button>' +
      '          <el-button size="large" type="primary" @click="submitText">发送到电视</el-button>' +
      '        </div>' +
      '      </tv-card>' +
      '    </div>' +
      '  </div>' +
      '</div>'
  });

  /* ============================================================
   * 二、触摸板（touchpad）
   * ============================================================ */
  var TouchpadPage = Vue.defineComponent({
    name: 'TouchpadPage',
    components: { TvPageHead: UI.TvPageHead, TvCard: UI.TvCard, TvIcon: UI.TvIcon },
    setup: function () {
      var sensitivity = ref(1.5);
      var swipeDistance = ref(300);
      var longPressDuration = ref(600);
      var mousePos = ref('--');
      var serviceEnabled = ref(false);
      var padEl = ref(null);
      var state = { tracking: false, lastX: 0, lastY: 0, tapStartX: 0, tapStartY: 0, tapStartTime: 0, hasMoved: false, fingers: 0, maxFingers: 0, lastMoveTime: 0 };

      function pos(e) {
        if (e.touches && e.touches.length > 0) return { x: e.touches[0].clientX, y: e.touches[0].clientY };
        if (e.changedTouches && e.changedTouches.length > 0) return { x: e.changedTouches[0].clientX, y: e.changedTouches[0].clientY };
        return { x: e.clientX, y: e.clientY };
      }
      function start(e) {
        e.preventDefault();
        var p = pos(e);
        state.tracking = true; state.lastX = p.x; state.lastY = p.y;
        state.tapStartX = p.x; state.tapStartY = p.y; state.tapStartTime = Date.now();
        state.hasMoved = false;
        state.fingers = e.touches ? e.touches.length : 1;
        state.maxFingers = state.fingers;
      }
      function move(e) {
        if (!state.tracking) return;
        e.preventDefault();
        var now = Date.now();
        if (now - state.lastMoveTime < 16) return;
        state.lastMoveTime = now;
        var p = pos(e);
        var dx = (p.x - state.lastX) * sensitivity.value;
        var dy = (p.y - state.lastY) * sensitivity.value;
        var total = Math.abs(p.x - state.tapStartX) + Math.abs(p.y - state.tapStartY);
        if (total > 10) state.hasMoved = true;
        if (e.touches) {
          state.fingers = e.touches.length;
          if (state.fingers > state.maxFingers) state.maxFingers = state.fingers;
        }
        if (Math.abs(dx) > 0.5 || Math.abs(dy) > 0.5) {
          if (state.fingers >= 2) api.post('/mouse/scroll', { dy: Math.round(dy) }, { silent: true });
          else api.post('/mouse/move', { dx: Math.round(dx), dy: Math.round(dy) }, { silent: true }).then(function (d) {
            if (d && d.status === 'ok') mousePos.value = (d.x + ', ' + d.y);
          });
        }
        state.lastX = p.x; state.lastY = p.y;
      }
      function end(e) {
        if (!state.tracking) return;
        e.preventDefault();
        var dur = Date.now() - state.tapStartTime;
        var fingers = Math.max(state.fingers || 0, state.maxFingers || 0);
        if (e.touches && e.touches.length > fingers) fingers = e.touches.length;
        if (e.changedTouches && e.changedTouches.length > fingers) fingers = e.changedTouches.length;
        if (dur < 300 && !state.hasMoved) {
          api.post('/mouse/click', { button: fingers >= 2 ? 1 : 0 }, { silent: true });
        }
        state.tracking = false; state.fingers = 0; state.maxFingers = 0;
      }
      function cancel(e) {
        if (e) e.preventDefault();
        state.tracking = false; state.fingers = 0; state.maxFingers = 0;
      }
      function click(button) { api.post('/mouse/click', { button: button }, { silent: true }); }
      function longClick() { api.post('/mouse/longclick', { duration: longPressDuration.value }, { silent: true }); }
      function swipe(dir) { api.post(dir === 'up' ? '/mouse/swipeup' : '/mouse/swipedown', { distance: swipeDistance.value }, { silent: true }); }

      function refreshStatus() {
        api.get('/mouse/status', null, { silent: true }).then(function (d) {
          serviceEnabled.value = !!(d && d.serviceEnabled);
          store.mouseServiceEnabled = serviceEnabled.value;
          if (d && typeof d.mouseX === 'number') mousePos.value = d.mouseX + ', ' + d.mouseY;
        });
      }
      function openAccessibility() {
        api.post('/mouse/openAccessibility', {}, { silent: true }).then(function (d) {
          if (d && d.status === 'ok') api.toast.ok('已打开设备的「辅助功能 / 无障碍」设置，请找到「小盒精灵」并开启触控服务');
          else api.toast.warn('请手动进入电视的 设置 → 辅助功能 / 无障碍，开启「小盒精灵」触控服务');
        });
      }

      var ctxHandler = function (e) { e.preventDefault(); };
      var timer = null;
      onMounted(function () {
        refreshStatus();
        timer = setInterval(refreshStatus, 10000);
        var el = padEl.value;
        if (el) {
          el.addEventListener('touchstart', start, { passive: false });
          el.addEventListener('touchmove', move, { passive: false });
          el.addEventListener('touchend', end, { passive: false });
          el.addEventListener('touchcancel', cancel, { passive: false });
          el.addEventListener('mousedown', start);
          el.addEventListener('mousemove', move);
          el.addEventListener('mouseup', end);
                    el.addEventListener('contextmenu', ctxHandler);
        }
      });
      onUnmounted(function () {
        if (timer) clearInterval(timer);
        var el = padEl.value;
        if (el) {
          el.removeEventListener('touchstart', start);
          el.removeEventListener('touchmove', move);
          el.removeEventListener('touchend', end);
          el.removeEventListener('touchcancel', cancel);
          el.removeEventListener('mousedown', start);
          el.removeEventListener('mousemove', move);
          el.removeEventListener('mouseup', end);
                    el.removeEventListener('contextmenu', ctxHandler);
        }
      });

      return {
        sensitivity: sensitivity, swipeDistance: swipeDistance, longPressDuration: longPressDuration,
        mousePos: mousePos, serviceEnabled: serviceEnabled, padEl: padEl,
        click: click, longClick: longClick, swipe: swipe, openAccessibility: openAccessibility
      };
    },
    template:
      '<div class="tv-page">' +
      '  <tv-page-head title="触摸板" subtitle="手指在下方区域滑动控制电视上的鼠标指针">' +
      '    <template #right><tv-pill :tone="serviceEnabled ? \'good\' : \'bad\'" :icon="serviceEnabled ? \'CircleCheck\' : \'Warning\'" :text="serviceEnabled ? \'触控服务已启用\' : \'触控服务未启用\'"/></template>' +
      '  </tv-page-head>' +
      '  <tv-card class="tv-touchpad-card">' +
      '    <div class="tv-touchpad-area" ref="padEl">' +
      '      <div class="tv-touchpad-hint"><tv-icon name="Mouse" :size="34"/><span>滑动移动 · 轻点左键 · 双指轻点右键</span></div>' +
      '    </div>' +
      '    <div class="tv-touchpad-actions">' +
      '      <tv-action-btn label="左键" icon="Select" @click="click(0)"/>' +
      '      <tv-action-btn label="长按" icon="Clock" @click="longClick"/>' +
      '      <tv-action-btn label="右键" icon="Back" @click="click(1)"/>' +
      '      <tv-action-btn label="上划" icon="ArrowUp" @click="swipe(\'up\')"/>' +
      '      <tv-action-btn label="下划" icon="ArrowDown" @click="swipe(\'down\')"/>' +
      '    </div>' +
      '    <div class="tv-touchpad-settings">' +
      '      <div class="tv-slider-row"><span>灵敏度</span><el-slider v-model="sensitivity" :min="0.5" :max="3" :step="0.1" :show-tooltip="false"/><b>{{ Number(sensitivity).toFixed(1) }}</b></div>' +
      '      <div class="tv-slider-row"><span>滑动距离</span><el-slider v-model="swipeDistance" :min="100" :max="800" :step="50" :show-tooltip="false"/><b>{{ swipeDistance }}px</b></div>' +
      '      <div class="tv-slider-row"><span>长按时间</span><el-slider v-model="longPressDuration" :min="300" :max="1500" :step="100" :show-tooltip="false"/><b>{{ longPressDuration }}ms</b></div>' +
      '    </div>' +
      '    <div class="tv-touchpad-foot">' +
      '      <span class="tv-hint-text">指针位置：{{ mousePos }}</span>' +
      '      <el-button v-if="!serviceEnabled" type="warning" @click="openAccessibility">去开启触控服务</el-button>' +
      '    </div>' +
      '  </tv-card>' +
      '</div>'
  });

  /* 导出供后续页面注册 */
  global.tvPages = global.tvPages || {};
  global.tvPages.ControlsPage = ControlsPage;
  global.tvPages.TouchpadPage = TouchpadPage;
})(window);
