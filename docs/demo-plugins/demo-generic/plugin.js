// 通用示例：同一入口同时是 ES Module；能力函数由内核按名称调用。
async function clickPlay() {
  const el = await ctx.dom.query('.bpx-player-ctrl-play,.txp_btn_play,.kui-play-icon-0,.vjs-big-play-button,.vjs-play-control,[aria-label=播放],[aria-label=暂停]');
  if (el) { await ctx.dom.click(el); return true; }
  const v = await ctx.video();
  if (v.found) { v.paused ? await v.play() : await v.pause(); return true; }
  return false;
}
export async function ok(ctx) { return clickPlay(); }
export async function play(ctx) { return clickPlay(); }
export async function pause(ctx) { const v = await ctx.video(); return v.found ? v.pause() : false; }
export async function seek(ctx, delta) { const v = await ctx.video(); return v.found ? v.seek(delta) : false; }
export async function next(ctx) { const el = await ctx.dom.query('a[title=下一集],button[aria-label=下一集]'); if (el) { await ctx.dom.click(el); return true; } return false; }
export async function prev(ctx) { const el = await ctx.dom.query('a[title=上一集],button[aria-label=上一集]'); if (el) { await ctx.dom.click(el); return true; } return false; }
