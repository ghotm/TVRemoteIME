/* ============================================================
 * 小盒精灵 Web 控制端 —— 可复用 UI 小组件（挂在全局 window.tvUi）
 * 全部使用 Vue.defineComponent + template 字符串，无构建。
 * ============================================================ */
(function (global) {
  'use strict';
  var Vue = global.Vue;
  var h = Vue.h;

  /* ---------- 图标：优先 Element Plus Icons，缺失时用字符兜底 ---------- */
  var ICON_FALLBACK = {
    Setting: '⚙', Refresh: '↻', Search: '🔍', Delete: '🗑', Plus: '+', Close: '✕',
    Back: '←', ArrowLeft: '←', ArrowRight: '→', ArrowUp: '↑', ArrowDown: '↓',
    VideoPlay: '▶', VideoPause: '⏸', VideoCamera: '🎬', Film: '🎥', Monitor: '🖥',
    Mouse: '🖱', Folder: '📁', FolderOpened: '📂', Document: '📄', Picture: '🖼',
    Upload: '⬆', Download: '⬇', House: '🏠', HomeFilled: '🏠', Menu: '☰', Operation: '☰',
    Mute: '🔇', Microphone: '🎤', Tools: '🛠', Warning: '⚠', CircleCheck: '✅',
    CircleClose: '❌', InfoFilled: 'ℹ', Star: '★', Clock: '⏰', Link: '🔗',
    Connection: '📶', Cpu: '⚙', List: '📋', Grid: '▦', Select: '✔', Check: '✓'
  };

  /** 图标组件：<tv-icon name="Refresh" :size="20"/> */
  var TvIcon = Vue.defineComponent({
    name: 'TvIcon',
    props: {
      name: { type: String, required: true },
      size: { type: [Number, String], default: 20 }
    },
    setup: function (props) {
      return function () {
        var icons = global.ElementPlusIconsVue || {};
        if (icons[props.name]) {
          return h(icons[props.name], { style: { width: props.size + 'px', height: props.size + 'px', verticalAlign: 'middle' } });
        }
        return h('span', {
          class: 'tv-icon-fallback',
          style: { fontSize: props.size + 'px', lineHeight: 1, verticalAlign: 'middle' }
        }, ICON_FALLBACK[props.name] || '•');
      };
    }
  });

  /** 空状态：<tv-empty icon="Film" text="还没有内容" hint="可以搜索试试"/> */
  var TvEmpty = Vue.defineComponent({
    name: 'TvEmpty',
    components: { TvIcon: TvIcon },
    props: {
      icon: { type: String, default: 'InfoFilled' },
      text: { type: String, default: '暂无内容' },
      hint: { type: String, default: '' }
    },
    template:
      '<div class="tv-empty">' +
      '  <div class="tv-empty-icon"><tv-icon :name="icon" :size="44"/></div>' +
      '  <div class="tv-empty-text">{{ text }}</div>' +
      '  <div v-if="hint" class="tv-empty-hint">{{ hint }}</div>' +
      '  <div class="tv-empty-extra"><slot/></div>' +
      '</div>'
  });

  /** 页面标题：<tv-page-head title="输入遥控" subtitle="..."> 右侧 slot */
  var TvPageHead = Vue.defineComponent({
    name: 'TvPageHead',
    props: { title: String, subtitle: String },
    template:
      '<div class="tv-page-head">' +
      '  <div class="tv-page-head-main"><h2>{{ title }}</h2><p v-if="subtitle">{{ subtitle }}</p></div>' +
      '  <div class="tv-page-head-side"><slot name="right"/></div>' +
      '</div>'
  });

  /** 卡片外壳：<tv-card title="..." icon="..."> */
  var TvCard = Vue.defineComponent({
    name: 'TvCard',
    components: { TvIcon: TvIcon },
    props: {
      title: { type: String, default: '' },
      icon: { type: String, default: '' },
      padding: { type: String, default: '' }
    },
    template:
      '<section class="tv-card" :style="padding ? { padding: padding } : null">' +
      '  <header v-if="title || $slots.extra" class="tv-card-head">' +
      '    <div class="tv-card-title"><tv-icon v-if="icon" :name="icon" :size="22"/><span>{{ title }}</span></div>' +
      '    <div class="tv-card-extra"><slot name="extra"/></div>' +
      '  </header>' +
      '  <div class="tv-card-body"><slot/></div>' +
      '</section>'
  });

  /** 状态小标签：<tv-pill tone="good" icon="CircleCheck">已启用</tv-pill> */
  var TvPill = Vue.defineComponent({
    name: 'TvPill',
    components: { TvIcon: TvIcon },
    props: { tone: { type: String, default: 'neutral' }, icon: String, text: String },
    template:
      '<span class="tv-pill" :class="\'tv-pill-\' + tone">' +
      '  <tv-icon v-if="icon" :name="icon" :size="14"/><span v-if="text || $slots.default"><slot>{{ text }}</slot></span>' +
      '</span>'
  });

  /** 带确认/加载的大按钮：<tv-action-btn label="播放" icon="VideoPlay" type="primary" @click=".."/> */
  var TvActionBtn = Vue.defineComponent({
    name: 'TvActionBtn',
    components: { TvIcon: TvIcon },
    props: { label: String, icon: String, type: { type: String, default: 'default' }, size: { type: String, default: 'large' }, disabled: Boolean, loading: Boolean, block: Boolean, plain: Boolean },
    emits: ['click'],
    template:
      '<el-button :type="type === \'default\' ? \'\' : type" :size="size" :disabled="disabled" :loading="loading" :plain="plain"' +
      '  :class="\'tv-action-btn\' + (block ? \' tv-block\' : \'\')" @click="$emit(\'click\')">' +
      '  <tv-icon v-if="icon" :name="icon" :size="20"/><span class="tv-action-label">{{ label }}</span>' +
      '</el-button>'
  });

  /** 进度条（上传用）：<tv-progress :percent="0" status="正在上传"/> */
  var TvProgress = Vue.defineComponent({
    name: 'TvProgress',
    props: { percent: { type: Number, default: 0 }, status: String },
    template:
      '<div class="tv-progress">' +
      '  <el-progress :percentage="Math.round(percent)" :stroke-width="14" :show-text="false"/>' +
      '  <div class="tv-progress-meta"><span>{{ status || \'准备中…\' }}</span><b>{{ Math.round(percent) }}%</b></div>' +
      '</div>'
  });

  /** 播放状态条（全局，显示在页头下） */
  var TvPlayBar = Vue.defineComponent({
    name: 'TvPlayBar',
    components: { TvIcon: TvIcon },
    setup: function () {
      var store = global.tvApi.store;
      return function () {
        var ps = store.playState || {};
        var err = ps.lastPlayError;
        if (!ps.isPlaying && !err) return null;
        return h('div', { class: 'tv-playbar' + (err ? ' tv-playbar-error' : '') }, [
          h('div', { class: 'tv-playbar-item' }, [
            h(TvIcon, { name: err ? 'Warning' : 'VideoPlay', size: 20 }),
            h('span', { class: 'tv-playbar-text' },
              err
                ? ('播放出错『' + (global.tvApi.formatClock(ps.lastPlayErrorTime) || '') + '』：' + err + ' —— ' + (ps.lastPlayUrl || ''))
                : ('电视正在播放：' + (ps.lastPlayUrl || ''))
            )
          ]),
          h('el-button', {
            size: 'small', type: err ? 'warning' : 'danger', plain: true,
            onClick: function () { store.stopPlay && store.stopPlay(); }
          }, function () { return '停止播放'; })
        ]);
      };
    }
  });

  function register(app) {
    app.component('tv-icon', TvIcon);
    app.component('tv-empty', TvEmpty);
    app.component('tv-page-head', TvPageHead);
    app.component('tv-card', TvCard);
    app.component('tv-pill', TvPill);
    app.component('tv-action-btn', TvActionBtn);
    app.component('tv-progress', TvProgress);
    app.component('tv-play-bar', TvPlayBar);
    app.mixin(global.tvApi.mixin);
  }

  global.tvUi = {
    TvIcon: TvIcon, TvEmpty: TvEmpty, TvPageHead: TvPageHead, TvCard: TvCard,
    TvPill: TvPill, TvActionBtn: TvActionBtn, TvProgress: TvProgress, TvPlayBar: TvPlayBar,
    register: register
  };
})(window);
