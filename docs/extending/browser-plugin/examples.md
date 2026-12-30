# 插件示例

## 1. 最小静态插件

`plugin.json`：

```json
{
  "id": "demo-static",
  "name": "示例静态插件",
  "version": "1.0.0",
  "apiVersion": 2,
  "minKernel": 2,
  "categories": [{ "tag": "live", "name": "直播" }],
  "groups": [
    {
      "id": "fixed",
      "name": "固定频道",
      "category": "live",
      "channels": [
        { "name": "示例频道", "url": "https://example.com/live" }
      ]
    }
  ]
}
```

静态插件不需要 `plugin.js`，也不需要 `script` 字段。

## 2. 动态目录插件

`plugin.json`：

```json
{
  "id": "demo-dynamic",
  "name": "示例动态目录",
  "version": "1.0.0",
  "apiVersion": 2,
  "minKernel": 2,
  "script": "plugin.js",
  "methods": ["movies"],
  "categories": [{ "tag": "movie", "name": "电影" }],
  "domains": ["api.example.com"],
  "groups": [
    {
      "id": "hot",
      "name": "热门电影",
      "category": "movie",
      "ttlSec": 1800,
      "refreshOnOpen": true,
      "provider": {
        "method": "movies",
        "params": { "sort": "hot" }
      }
    }
  ],
  "files": ["plugin.js"]
}
```

`plugin.js`：

```js
export async function movies(ctx, params) {
  const res = await ctx.http.request('https://api.example.com/movies?sort=' + encodeURIComponent(params.sort || 'hot'), {
    headers: { Referer: 'https://example.com/' },
    timeout: 15000
  });
  if (!res.ok) throw new Error('HTTP ' + res.status);
  const data = await res.json();
  return {
    items: (data.list || []).map(function (x) {
      return { name: x.title, url: x.url, site: 'demo' };
    })
  };
}
```

## 3. 动态目录 + 分组搜索

`plugin.json`：

```json
"provider": {
  "method": "movies",
  "searchMethod": "search",
  "params": { "sort": "hot" }
}
```

`plugin.js`：

```js
export async function search(ctx, params) {
  const keyword = String(params.keyword || '').trim();
  if (!keyword) return { items: [] };
  const res = await ctx.http.request('https://api.example.com/search?q=' + encodeURIComponent(keyword));
  const data = await res.json();
  return {
    items: (data.list || []).map(function (x) {
      return { name: x.title, url: x.url };
    })
  };
}
```

## 4. 页面播放控制

```js
export async function ok(ctx) {
  const btn = await ctx.dom.query('.player-play-btn');
  if (btn) { await ctx.dom.click(btn); return true; }

  const v = await ctx.video();
  if (!v.found) return false;
  if (v.paused) await v.play();
  else await v.pause();
  return true;
}

export async function seek(ctx, delta) {
  const v = await ctx.video();
  if (!v.found) return false;
  await v.seek(Number(delta) || 0);
  return true;
}

export async function fullscreen(ctx) {
  const btn = await ctx.dom.query('.site-fullscreen-button');
  if (btn) { await ctx.dom.click(btn); return true; }
  return false;
}
```

## 5. 选集与自动连播

```js
export async function episodes(ctx) {
  const els = await ctx.dom.queryAll('.episode-item');
  const out = [];
  for (let i = 0; i < els.length; i++) {
    const name = await ctx.dom.text(els[i]);
    const url = await ctx.dom.attr(els[i], 'data-url');
    if (name && url) out.push({ name, url });
  }
  return out;
}

export async function playEpisode(ctx, ep) {
  if (!ep || !ep.url) return false;
  await ctx.navigate(ep.url);
  return true;
}

export async function next(ctx) {
  // 根据当前页面与选集列表找到下一集并 navigate
  return true;
}
```

`plugin.json` 中声明：

```json
"capabilities": ["episodes", "playEpisode", "next"],
"nextMethod": "next"
```

如果不实现 `next` 或配置指定的下一集方法，宿主不会自动连播。

## 6. 清晰度

```js
export async function qualities(ctx) {
  const els = await ctx.dom.queryAll('.quality-item');
  const names = [];
  for (let i = 0; i < els.length; i++) {
    const t = await ctx.dom.text(els[i]);
    if (t) names.push(t.trim());
  }
  await ctx.qualities.set(names);
  return names;
}

export async function setQuality(ctx, index) {
  const els = await ctx.dom.queryAll('.quality-item');
  if (index < 0 || index >= els.length) return false;
  await ctx.dom.click(els[index]);
  return true;
}
```

## 7. 弹窗接管

```js
export async function onPopup(ctx, info) {
  if (info.type === 'login') return { action: 'ignore' };
  const btn = await ctx.dom.query('.dialog-close');
  if (!btn) return { action: 'ignore' };
  await ctx.dom.click(btn);
  return { action: 'dismiss' };
}
```

或使用声明式选择器：

```json
"popupCloseSelectors": [".dialog-close", ".mask-close"]
```

## 8. 多文件插件

```text
plugin.json
src/plugin.js
src/api.js
```

`plugin.json`：

```json
{
  "script": "src/plugin.js",
  "files": ["src/plugin.js", "src/api.js"]
}
```

`src/plugin.js`：

```js
import { fetchList } from './api.js';

export async function movies(ctx, params) {
  const items = await fetchList(ctx, params);
  return { items };
}
```
