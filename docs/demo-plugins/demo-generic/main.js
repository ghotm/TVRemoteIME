/* 示例插件：通用选择器（演示部分声明 + 其余回退内核默认） */
(function () {
  var PLAY_BTNS = '.bpx-player-ctrl-play,.txp_btn_play,.kui-play-icon-0,.vjs-big-play-button,.vjs-play-control,.prism-play-btn,[aria-label="播放"],[aria-label="暂停"]';
  async function clickByText(ctx, re) {
    var hs = await ctx.dom.queryAll('button,a,[role="button"]');
    for (var i = hs.length - 1; i >= 0; i--) {
      var t = '';
      try { t = (await ctx.dom.text(hs[i])) || ''; } catch (e) { t = ''; }
      if (t.length <= 20 && re.test(t.trim())) {
        await ctx.dom.click(hs[i]);
        return true;
      }
    }
    return false;
  }
  window.__tvBrowserPlugin = {
    apiVersion: 1,
    ok: async function (ctx) {
      try { await ctx.dom.click(PLAY_BTNS); } catch (e) { var v = ctx.video(); await v.play(); }
    },
    play: async function (ctx) { var v = ctx.video(); await v.play(); },
    pause: async function (ctx) { var v = ctx.video(); await v.pause(); },
    seek: async function (ctx, delta) { var v = ctx.video(); await v.seek(delta); },
    next: async function (ctx) {
      var ok = await clickByText(ctx, /^(下一集|下集|下一话|下一期|next)\s*$/i);
      if (!ok) throw new Error('no next button');
    },
    prev: async function (ctx) {
      var ok = await clickByText(ctx, /^(上一集|上集|上一话|上一期|previous)\s*$/i);
      if (!ok) throw new Error('no prev button');
    }
  };
})();
