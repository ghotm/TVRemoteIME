import { pickPlayButton } from './helper.js';

let qualityList = [{ name: '自动' }, { name: '1080P' }, { name: '720P' }];

export async function channels(ctx, params) {
  return {
    items: [
      { name: 'B站测试频道 1', url: 'https://www.bilibili.com/video/BV1GJ411x7h7', site: 'bilibili' },
      { name: 'B站测试频道 2', url: 'https://www.bilibili.com/bangumi/play/ep1', site: 'bilibili' }
    ]
  };
}

export async function ok(ctx) {
  const sel = pickPlayButton();
  const el = await ctx.dom.query(sel);
  if (el) { await ctx.dom.click(el); return true; }
  const v = await ctx.video();
  if (v.found) { v.paused ? await v.play() : await v.pause(); return true; }
  return false;
}

export async function fullscreen(ctx) {
  const btn = await ctx.dom.query('.bpx-player-ctrl-full');
  if (btn) { await ctx.dom.click(btn); return true; }
  return false;
}

export async function episodes(ctx) {
  return [
    { name: '第1集', url: ctx.env.pageUrl || '' },
    { name: '第2集', url: ctx.env.pageUrl || '' }
  ];
}

export async function playEpisode(ctx, ep) {
  if (ep && ep.url) { await ctx.navigate(ep.url); return true; }
  return false;
}

export async function qualities(ctx) { return qualityList; }

export async function setQuality(ctx, index) {
  if (index >= 0 && index < qualityList.length) {
    await ctx.storage.set('quality', qualityList[index].name);
  }
  return true;
}

export async function onPageLoaded(ctx) {
  await ctx.log('demo-bilibili loaded', ctx.env.pageUrl);
  await ctx.episodes.set(await episodes(ctx));
  await ctx.qualities.set(qualityList, 0);
  const saved = await ctx.storage.get('quality');
  if (saved) await ctx.log('上次清晰度', saved);
}
