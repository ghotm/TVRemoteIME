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
      } // 单击类控制键（返回/菜单/音量等）

      // ---------- 虚拟键盘：完整 109 键布局；点击按键直接发送到电视（无需发送按钮） ----------
      // 连续点击时通过 Promise 链串行发送，保证输入顺序与点击顺序一致。
      var kbShift = ref(false);
      var kbCaps = ref(false);
      // 键盘模式：native=直接输入（IME/普通按键，默认）；hid=虚拟 HID 键盘（真实组合键）
      var kbMode = ref('native');
      var kbSendChain = Promise.resolve();

      // 可单键发送的基础字符 -> Android KeyEvent 键值（小写字母/数字/基础符号）
      var KB_CHAR_CODES = {
        '0': 7, '1': 8, '2': 9, '3': 10, '4': 11, '5': 12, '6': 13, '7': 14, '8': 15, '9': 16,
        'a': 29, 'b': 30, 'c': 31, 'd': 32, 'e': 33, 'f': 34, 'g': 35, 'h': 36, 'i': 37, 'j': 38,
        'k': 39, 'l': 40, 'm': 41, 'n': 42, 'o': 43, 'p': 44, 'q': 45, 'r': 46, 's': 47, 't': 48,
        'u': 49, 'v': 50, 'w': 51, 'x': 52, 'y': 53, 'z': 54,
        '-': 69, '=': 70, '[': 71, ']': 72, '\\': 73, ';': 74, "'": 75, '/': 76, ',': 55, '.': 56, '`': 68,
        '+': 81, '*': 17, '@': 77, '#': 18
      };
      function kbEnqueue(fn) {
        kbSendChain = kbSendChain.then(fn, fn).catch(function () { });
      }
      function kbSendCode(code) {
        kbEnqueue(function () { return api.post('/key', { code: code }, { silent: true }); });
      }
      function kbSendChar(ch) {
        if (!ch) return;
        if (KB_CHAR_CODES[ch] !== undefined) {
          kbSendCode(KB_CHAR_CODES[ch]);
        } else {
          // 上档符号（! $ % 等）没有单独键值，改由 /text 直接提交字符
          kbEnqueue(function () { return api.post('/text', { text: ch }, { silent: true }); });
        }
      }
      // 字符键：b=基础字符，s=Shift 上档字符（字母自动大写）
      function ck(b, s, w) {
        return { kind: 'char', b: b, s: s || null, top: s || '', main: /[a-z]/.test(b) ? b.toUpperCase() : b, w: w || 4 };
      }
      function fk(label, code) { return { kind: 'key', label: label, main: label, code: code }; }
      function sk(label, action, w) { return { kind: 'action', action: action, label: label, main: label, w: w }; }
      function npc(b, r, c, rs, cs) { return { kind: 'char', b: b, s: null, top: '', main: b, r: r, c: c, rs: rs || 1, cs: cs || 1 }; }
      function npk(label, code, r, c, rs, cs) { return { kind: 'key', main: label, code: code, r: r, c: c, rs: rs || 1, cs: cs || 1 }; }

      // 功能键行：Esc + F1-F12 + Print/Scroll/Pause + 5 个电视常用键（共 21 键）
      var kbFuncGroups = [
        [fk('Esc', 111)],
        [fk('F1', 131), fk('F2', 132), fk('F3', 133), fk('F4', 134)],
        [fk('F5', 135), fk('F6', 136), fk('F7', 137), fk('F8', 138)],
        [fk('F9', 139), fk('F10', 140), fk('F11', 141), fk('F12', 142)],
        [fk('Print', 120), fk('Scroll', 116), fk('Pause', 121)],
        [fk('音量+', 24), fk('音量-', 25), fk('静音', 164), fk('主页', 3), fk('返回', 4)]
      ];

      // 主键区 5 行（每行 60 列网格，宽按 4 列 = 1 键位）
      var kbMainRows = [
        [ck('`', '~'), ck('1', '!'), ck('2', '@'), ck('3', '#'), ck('4', '$'), ck('5', '%'), ck('6', '^'), ck('7', '&'), ck('8', '*'), ck('9', '('), ck('0', ')'), ck('-', '_'), ck('=', '+'), { kind: 'key', label: '退格', main: '退格', code: 67, w: 8 }],
        [{ kind: 'key', label: 'Tab', main: 'Tab', code: 61, w: 6 }, ck('q'), ck('w'), ck('e'), ck('r'), ck('t'), ck('y'), ck('u'), ck('i'), ck('o'), ck('p'), ck('[', '{'), ck(']', '}'), ck('\\', '|', 6)],
        [sk('Caps', 'caps', 7), ck('a'), ck('s'), ck('d'), ck('f'), ck('g'), ck('h'), ck('j'), ck('k'), ck('l'), ck(';', ':'), ck("'", '"'), { kind: 'key', label: 'Enter', main: 'Enter', code: 66, w: 9 }],
        [sk('Shift', 'shift', 9), ck('z'), ck('x'), ck('c'), ck('v'), ck('b'), ck('n'), ck('m'), ck(',', '<'), ck('.', '>'), ck('/', '?'), sk('Shift', 'shift', 11)],
        [{ kind: 'key', label: 'Ctrl', main: 'Ctrl', code: 113, w: 5 }, { kind: 'key', label: 'Win', main: 'Win', code: 117, w: 5 }, { kind: 'key', label: 'Alt', main: 'Alt', code: 57, w: 5 }, { kind: 'key', label: '空格', main: '空格', code: 62, w: 25 }, { kind: 'key', label: 'Alt', main: 'Alt', code: 58, w: 5 }, { kind: 'key', label: 'Win', main: 'Win', code: 118, w: 5 }, { kind: 'key', label: '菜单', main: '菜单', code: 82, w: 5 }, { kind: 'key', label: 'Ctrl', main: 'Ctrl', code: 114, w: 5 }]
      ];

      // 编辑键区 + 方向键（10 键）
      var kbNavKeys = [
        { kind: 'key', main: 'Insert', code: 124, r: 1, c: 1 },
        { kind: 'key', main: 'Home', code: 122, r: 1, c: 2 },
        { kind: 'key', main: 'PageUp', code: 92, r: 1, c: 3 },
        { kind: 'key', main: 'Delete', code: 112, r: 2, c: 1 },
        { kind: 'key', main: 'End', code: 123, r: 2, c: 2 },
        { kind: 'key', main: 'PageDn', code: 93, r: 2, c: 3 },
        { kind: 'key', main: '↑', code: 19, r: 4, c: 2 },
        { kind: 'key', main: '←', code: 21, r: 5, c: 1 },
        { kind: 'key', main: '↓', code: 20, r: 5, c: 2 },
        { kind: 'key', main: '→', code: 22, r: 5, c: 3 }
      ];

      // 小键盘区（17 键）
      var kbNumpadKeys = [
        npk('Num', 143, 1, 1), npc('/', 1, 2), npc('*', 1, 3), npc('-', 1, 4),
        npc('7', 2, 1), npc('8', 2, 2), npc('9', 2, 3), npk('+', 81, 2, 4, 2, 1),
        npc('4', 3, 1), npc('5', 3, 2), npc('6', 3, 3),
        npc('1', 4, 1), npc('2', 4, 2), npc('3', 4, 3), npk('Enter', 66, 4, 4, 2, 1),
        npc('0', 5, 1, 1, 2), npc('.', 5, 3)
      ];

      // 修饰键：Ctrl / Alt / Win 为「锁定」模式（点击后高亮，再点主键即发送组合并在发送后自动解除）；
      // Shift 也支持锁定（可与字母/符号组合）。Caps 为大小写锁定（不发送修饰键状态）。
      var kbCtrl = ref(false);
      var kbAlt = ref(false);
      var kbWin = ref(false);
      // 哪些修饰键需要用「按住/松开」通道（当前实现用 send 的 modifier 参数统一生成报告）

      function kbModifierNames() {
        var mods = [];
        if (kbCtrl.value) mods.push('ctrl');
        if (kbAlt.value) mods.push('alt');
        if (kbWin.value) mods.push('meta');
        return mods;
      }
      function kbHasLocks() {
        return kbCtrl.value || kbAlt.value || kbWin.value || kbShift.value;
      }
      function kbSendCombo(code, modifiers) {
        kbEnqueue(function () {
          return api.post('/keycombined', { code: code, modifiers: (modifiers || []).join(',') }, { silent: true });
        });
      }
      // 组合键（虚拟 HID 键盘）发送一段组合：Shift 等上档字符优先用 /text 直接补字，
      // 避免 HID 路径不可用时字符丢失；其余修饰组合交给 /keycombined（失败会由后端回退单键）。
      // 表情/上档符号 -> 基础键字符（用于 /keycombined 的 keycode 换算）
      var KB_SHIFT_BASE = { '!': '1', '@': '2', '#': '3', '$': '4', '%': '5', '^': '6', '&': '7', '*': '8', '(': '9', ')': '0',
        '_': '-', '+': '=', '{': '[', '}': ']', '|': '\\', ':': ';', '"': "'", '<': ',', '>': '.', '?': '/', '~': '`' };
      function kbKeyCodeOfChar(ch) {
        // 上档符号优先映射到基础键（配合 shift 修饰），如 '@'->'2'；避免命中 KB_CHAR_CODES 的 @/#/*/+ 单键值
        var base = KB_SHIFT_BASE[ch];
        if (base && KB_CHAR_CODES[base] !== undefined) return KB_CHAR_CODES[base];
        if (KB_CHAR_CODES[ch] !== undefined) return KB_CHAR_CODES[ch];
        var lc = ch.toLowerCase();
        if (KB_CHAR_CODES[lc] !== undefined) return KB_CHAR_CODES[lc];
        return undefined;
      }
      function kbSendHidChar(ch, modifiers) {
        if (!ch) return;
        if (!modifiers || modifiers.length === 0) { kbSendChar(ch); return; }
        // 只有 Shift/Caps 相关的上档字符：commitText 能准确输入大小写与符号
        var onlyShift = modifiers.length === 1 && modifiers[0] === 'shift';
        if (onlyShift) {
          kbEnqueue(function () { return api.post('/text', { text: ch }, { silent: true }); });
          return;
        }
        // /keycombined 需要 Android 数字 keycode；上档符号需以基础键 + shift 修饰发送
        var code = kbKeyCodeOfChar(ch);
        if (code === undefined) {
          kbEnqueue(function () { return api.post('/text', { text: ch }, { silent: true }); });
          return;
        }
        kbSendCombo(code, modifiers);
      }
      // 原生模式：字符用 /text（IME commitText，支持大小写/上档符号），功能键与方向键用 /key
      function kbSendNativeChar(ch, shiftOnly) {
        if (!ch) return;
        if (shiftOnly) {
          kbEnqueue(function () { return api.post('/text', { text: ch }, { silent: true }); });
        } else {
          kbSendChar(ch);
        }
      }

      function kbKeyPress(k) {
        if (!k) return;
        if (k.kind === 'action') {
          if (k.action === 'shift') kbShift.value = !kbShift.value;
          else if (k.action === 'caps') kbCaps.value = !kbCaps.value;
          return;
        }
        // 修饰键切换（锁定高亮，再点主键即组合）
        if (k.kind === 'key') {
          if (k.code === 113 || k.code === 114) { kbCtrl.value = !kbCtrl.value; return; }
          if (k.code === 57 || k.code === 58) { kbAlt.value = !kbAlt.value; return; }
          if (k.code === 117 || k.code === 118) { kbWin.value = !kbWin.value; return; }
        }
        var mods = kbModifierNames();
        if (kbShift.value) mods.push('shift');
        var hasMod = mods.length > 0;
        // Ctrl/Alt/Win 组合必须走虚拟 HID 键盘（/keycombined），两种模式下都生效，
        // 避免「直接输入」模式下锁定的 Ctrl 被忽略、只输入了字母本身。
        var comboModsActive = kbCtrl.value || kbAlt.value || kbWin.value;
        if (k.kind === 'char') {
          if (/^[a-z]$/.test(k.b)) {
            // 字母：基础字母键 + Shift（大写时包含 shift），大小写由 Caps XOR Shift 决定
            var upper = (kbCaps.value ? true : false) !== kbShift.value;
            var m = mods.slice();
            if (upper) {
              if (m.indexOf('shift') < 0) m.push('shift');
            } else {
              // Caps 与 Shift 同时锁定 => XOR 为小写，需移除 shift 修饰位
              var si = m.indexOf('shift');
              if (si >= 0) m.splice(si, 1);
            }
            if (kbMode.value === 'native' && !comboModsActive) {
              kbSendNativeChar(upper ? k.b.toUpperCase() : k.b, true);
            } else {
              kbSendHidChar(upper ? k.b.toUpperCase() : k.b, m);
            }
            kbClearLocks();
            return;
          }
          // 符号：先决定实际要输出的字符（Shift 且有上档字符时取上档）；否则输出基础字符
          var m2 = mods.slice();
          var validShift = m2.indexOf('shift') >= 0 && !!k.s;
          if (m2.indexOf('shift') >= 0 && !k.s) m2.splice(m2.indexOf('shift'), 1);
          var outChar = validShift ? k.s : k.b;
          if (kbMode.value === 'native' && !comboModsActive) {
            // 直接输入模式：用 /text 精确提交字符（支持上档符号与大小写）
            kbSendNativeChar(outChar, true);
          } else if (m2.length > 0 || validShift) {
            kbSendHidChar(outChar, m2);
          } else {
            kbSendChar(outChar);
          }
          kbClearLocks();
          return;
        }
        if (k.kind === 'key' && k.code) {
          // 有修饰键锁定（Ctrl/Alt/Win/Shift）时统一走虚拟 HID 组合键，两种模式都生效
          if (hasMod) kbSendCombo(k.code, mods);
          else kbSendCode(k.code);
          kbClearLocks();
        }
      }
      function kbClearLocks() {
        kbShift.value = false;
        kbCtrl.value = false; kbAlt.value = false; kbWin.value = false;
      }
      function kbModLabel() {
        var parts = kbModifierNames();
        if (kbShift.value) parts.push('shift');
        return parts.join(' + ');
      }
      function kbKeyClass(k) {
        if (k && k.kind === 'action') {
          if (k.action === 'shift' && kbShift.value) return 'on';
          if (k.action === 'caps' && kbCaps.value) return 'on';
        }
        if (k && k.kind === 'key') {
          if (k.code === 113 || k.code === 114) return kbCtrl.value ? 'on' : '';
          if (k.code === 57 || k.code === 58) return kbAlt.value ? 'on' : '';
          if (k.code === 117 || k.code === 118) return kbWin.value ? 'on' : '';
          if (k.code === 66) return 'npk-sm';
        }
        return '';
      }
      function kbGridStyle(k) {
        return {
          gridRow: k.r + ' / span ' + (k.rs || 1),
          gridColumn: k.c + ' / span ' + (k.cs || 1)
        };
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
        kbFuncGroups: kbFuncGroups, kbMainRows: kbMainRows, kbNavKeys: kbNavKeys, kbNumpadKeys: kbNumpadKeys,
        kbShift: kbShift, kbCaps: kbCaps, kbCtrl: kbCtrl, kbAlt: kbAlt, kbWin: kbWin,
        kbHasLocks: kbHasLocks, kbModLabel: kbModLabel,
        kbKeyPress: kbKeyPress, kbKeyClass: kbKeyClass, kbGridStyle: kbGridStyle, kbMode: kbMode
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
      '    </div>' +
      '  </div>' +
      '  <tv-card class="tv-kb-card" title="虚拟键盘（完整 109 键）" icon="Grid">' +
      '    <template #extra>' +
      '      <span class="tv-kb-seg">' +
      '        <button type="button" class="tv-kb-seg-btn" :class="{ active: kbMode === \'native\' }" @click="kbMode = \'native\'">直接输入</button>' +
      '        <button type="button" class="tv-kb-seg-btn" :class="{ active: kbMode === \'hid\' }" @click="kbMode = \'hid\'">组合键</button>' +
      '      </span>' +
      '    </template>' +
      '    <p class="tv-hint-text tv-kb-tip">点击按键直接发送到电视（无需再点发送）。锁定 Ctrl / Alt / Win（或 Shift）后点任意主键即发送组合键（如 Ctrl+A、Alt+Tab），两种模式下均生效；纯文字走系统输入法/按键通道，组合键走虚拟 HID 键盘。发送后自动解除锁定，Caps 可锁定大写。</p>' +
      '    <div v-if="kbHasLocks()" class="tv-kb-modbar">已锁定修饰键：<b>{{ kbModLabel() }}</b> — 点击任意主键发送组合键</div>' +
      '    <div class="tv-kb-board-wrap">' +
      '      <div class="tv-kb-board">' +
      '        <div class="tv-kb-fnrow">' +
      '          <div class="tv-kb-fgroup" v-for="(g, gi) in kbFuncGroups" :key="\'fg\' + gi">' +
      '            <button v-for="(k, ki) in g" :key="k.label + ki" type="button" class="tv-kb-key tv-kb-fkey" @click="kbKeyPress(k)">{{ k.main }}</button>' +
      '          </div>' +
      '        </div>' +
      '        <div class="tv-kb-body">' +
      '          <div class="tv-kb-main">' +
      '            <div class="tv-kb-row" v-for="(row, ri) in kbMainRows" :key="\'mr\' + ri">' +
      '              <button v-for="(k, ki) in row" :key="ki" type="button" class="tv-kb-key" :class="kbKeyClass(k)" :style="{ gridColumn: \'span \' + k.w }" @click="kbKeyPress(k)">' +
      '                <span v-if="k.top" class="tv-kb-sub">{{ k.top }}</span>' +
      '                <span class="tv-kb-main-char">{{ k.main }}</span>' +
      '              </button>' +
      '            </div>' +
      '          </div>' +
      '          <div class="tv-kb-nav">' +
      '            <button v-for="(k, ki) in kbNavKeys" :key="\'nv\' + ki" type="button" class="tv-kb-key tv-kb-navkey" :style="kbGridStyle(k)" @click="kbKeyPress(k)">{{ k.main }}</button>' +
      '          </div>' +
      '          <div class="tv-kb-numpad">' +
      '            <button v-for="(k, ki) in kbNumpadKeys" :key="\'np\' + ki" type="button" class="tv-kb-key tv-kb-npk" :class="kbKeyClass(k)" :style="kbGridStyle(k)" @click="kbKeyPress(k)">{{ k.main }}</button>' +
      '          </div>' +
      '        </div>' +
      '      </div>' +
      '    </div>' +
      '  </tv-card>' +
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
