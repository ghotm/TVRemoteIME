/* 示例插件：哔哩哔哩（演示能力声明 + 工具 API；Chrome 83 基线，不使用禁用 API） */
(function () {
  function pickEpId(ctx) {
    var u = (ctx.env.pageUrl || '') + '';
    var m = u.match(/ep_id=(\d+)/) || u.match(/\/bangumi\/play\/ep(\d+)/);
    return m ? m[1] : '';
  }
  window.__tvBrowserPlugin = {
    apiVersion: 1,
    ok: async function (ctx) {
      await ctx.dom.click('.bpx-player-ctrl-play');
    },
    fullscreen: async function (ctx) {
      await ctx.dom.click('.bpx-player-ctrl-full');
    },
    episodes: async function (ctx) {
      var epId = pickEpId(ctx);
      if (!epId) return [];
      var res = await ctx.request('https://api.bilibili.com/pgc/view/web/ep/list?ep_id=' + epId, { headers: { 'User-Agent': 'Mozilla/5.0' } });
      if (!res.ok) return [];
      var data = res.json();
      var eps = (data && data.result && data.result.episodes) || [];
      return eps.map(function (e) {
        return { name: (e.title || ('第' + e.ep_id + '集')).substring(0, 64), url: 'https://www.bilibili.com/bangumi/play/ep' + e.ep_id };
      }).slice(0, 200);
    },
    playEpisode: async function (ctx, ep) {
      if (ep && ep.url) await ctx.navigate(ep.url);
    },
    qualities: async function (ctx) {
      return [{ name: '1080P 蓝光' }, { name: '720P 高清' }];
    },
    setQuality: async function (ctx, index) {
      // 演示：实际站点需按页面清晰度菜单选择器点击；这里只上报选择结果并记忆偏好
      var list = [{ name: '1080P 蓝光' }, { name: '720P 高清' }];
      var idx = (index >= 0 && index < list.length) ? index : 0;
      try { await ctx.storage.set('quality', list[idx].name); } catch (e) { }
      await ctx.qualities.set(list, idx);
    },
    onPageLoaded: async function (ctx) {
      try {
        var saved = await ctx.storage.get('quality');
        if (!saved) return;
        // 演示：等清晰度菜单出现后自动应用上次选择（真实站点按自身菜单结构实现）
        var found = await ctx.dom.wait('.bpx-player-ctrl-quality', 5000);
        if (!found) return;
        var list = [{ name: '1080P 蓝光' }, { name: '720P 高清' }];
        var idx = 0;
        for (var i = 0; i < list.length; i++) { if (list[i].name === saved) idx = i; }
        await ctx.qualities.set(list, idx);
      } catch (e) { }
    }
  };
})();
