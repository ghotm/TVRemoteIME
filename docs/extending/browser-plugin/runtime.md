# QuickJS 运行时与 ctx

所有插件代码都运行在 QuickJS-NG 中，宿主使用单一 JSRuntime，并为每个插件创建独立 JSContext。插件代码不能直接访问 `window`、`document`、`fetch` 或 `localStorage`，只能通过 `ctx` 提供的受控工具访问宿主能力。

## 生命周期

1. 首次调用插件或刷新动态目录时，宿主创建该插件的 JSContext；
2. 入口模块及其静态 import 只执行一次；
3. 每次页面能力或动态目录调用都会复用同一 context；
4. 插件更新、卸载、禁用或清数据时销毁 context；
5. 最多保留 8 个插件 context，超出后按 LRU 回收。

## ctx.env

```js
ctx.env = {
  mode: 'player' | 'catalog',
  method,
  group,
  params,
  plugin: { id, version },
  channel: { name, url, category, site, loginUrl } | null,
  channelKey,
  pageUrl,
  prevUrl,
  host,
  uaMode: 'mobile' | 'pc',
  userAgent
};
```

- `mode`：当前调用来源；
- `method` / `group` / `params`：本次调用创建时的只读快照；
- `pageUrl` / `prevUrl` / `host`：实时 getter，无页面或域外为空/脱敏；
- `channel`：当前播放频道信息；
- `uaMode`：网页视频设置里的 UA 模式（`mobile` 默认系统 UA，`pc` 桌面 Chrome UA）；
- `userAgent`：当前页面实际使用的 UA 字符串。

不要假设 `await` 之后 `ctx.env` 不变。如果需要固定值，请在函数开头拷贝。

## ctx.dom

用于查询和操作当前 WebView 页面。

```js
const btn = await ctx.dom.query('.bpx-player-ctrl-play');
if (btn) await ctx.dom.click(btn);
const title = await ctx.dom.text('.video-title');
const href = await ctx.dom.attr('.link', 'href');
const box = await ctx.dom.wait('.player', 5000);
const els = await ctx.dom.queryAll('.episode-item');
```

| 方法 | 说明 |
|---|---|
| `query(selector)` | 返回第一个匹配元素句柄或 `null` |
| `queryAll(selector)` | 返回元素句柄数组 |
| `hover(handle)` | 模拟悬停（pointer/mouse over、enter、move 事件序列） |
| `click(handle)` | 点击元素（悬停序列 + pointer/mouse down、up、click，事件模拟与浏览器自动化一致，React/Vue/原生组件均可响应） |
| `text(handle)` | 读取文本 |
| `attr(handle, name)` | 读取属性 |
| `wait(selector, timeoutMs)` | 等待元素出现，默认 10 秒，最长 30 秒 |

选择器必须为字符串，长度 ≤256，不允许引号、反斜杠、换行等字符。句柄可跨调用传递；页面刷新后悬空句柄会尝试按原 selector 重解析。

## ctx.input

用于向页面注入真实触摸点击（页面收到 `isTrusted=true` 的事件），用于只有真实用户手势才起播的站点（例如优酷移动页）。

```js
await ctx.input.tap();                   // 自动定位视频/播放按钮中心
await ctx.input.tap(x, y);               // 可选：指定 WebView 内 CSS 像素坐标
```

| 方法 | 说明 |
|---|---|
| `tap()` / `tap(x, y)` | 注入一次真实触摸点击，返回 `true/false` |

## resolve(ctx, item, options)

插件可声明 `resolve` 能力，把目录条目解析为统一的媒体描述，由宿主选择网页或直链播放后端：

```js
export async function resolve(ctx, item, options) {
  // item: { id, name, url }；options: { episodeId?, qualityId? }
  return {
    title: '某部动画',
    target: { type: 'stream', url: 'https://cdn.example.com/1.m3u8', protocol: 'hls', live: false },
    episodes: [{ id: '1', name: '第1集', url: 'https://...' }],
    qualities: [{ id: '1080p', name: '1080P', url: 'https://...' }],
    currentEpisode: 0,
    currentQuality: 0
  };
}
```

- `target.type`：`page`（网页播放）或 `stream`（直链播放）；
- `target.url`：播放地址，只允许 `http/https`；
- `episodes` / `qualities`：可选，供选集与清晰度切换使用；
- 未实现 `resolve` 的旧插件继续按目录条目的 `url` 作为网页地址打开。

## ctx.player

仅在页面暴露 `window.player`（例如 B 站移动版 H5 播放器）时可用，用来读取和切换播放器清晰度：

```js
const data = await ctx.player.qualities(); // { items: [{ name, qn }], currentIndex }
if (data) await ctx.player.setQuality(data.items[0].qn);
```

其它站点（如爱奇艺 PC 版的清晰度浮层）请用 `ctx.dom` 的 `hover`/`click`/`text`/`queryAll` 自行适配：模拟悬停并点击清晰度按钮打开浮层，读取浮层选项文本，点击对应选项完成切换。

## ctx.video()

用于控制当前页面主 `<video>`。

```js
const v = await ctx.video();
if (v.found) {
  if (v.paused) await v.play();
  else await v.pause();
}
```

| 属性/方法 | 说明 |
|---|---|
| `found` | 是否找到主 video |
| `currentTime` | 当前播放位置 |
| `duration` | 总时长 |
| `paused` | 是否暂停 |
| `ended` | 是否结束 |
| `play()` | 播放 |
| `pause()` | 暂停 |
| `seek(delta)` | 快进/快退 |
| `fullscreen()` | 触发宿主全屏引擎（点击页面全屏按钮或 CSS 伪全屏铺满窗口） |
| `refresh()` | 重新查找主 video |

主 video 默认取面积最大的可见 `<video>`（含开放 shadow DOM）。插件可实现 `pickVideo(ctx)` 返回选择器字符串、DOM 句柄，或包含 video 的容器选择器，宿主会让 Page Agent 优先使用该 video，找不到时回退默认查找。

返回结果会写入调试日志 `pickVideo-result`：命中为 `ok`，插件返回空/无效或页面已切换为 `empty` / `null` / `invalid-json` / `stale`，插件抛错或超时记录对应错误码。

## ctx.http.request(url, opts)

用于发起网络请求。

```js
const res = await ctx.http.request('https://api.example.com/list', {
  method: 'GET',
  headers: { 'Referer': 'https://example.com' },
  pageHeaders: ['cookie', 'referer', 'origin'],
  timeout: 15000
});
if (!res.ok) throw new Error('HTTP ' + res.status);
const data = await res.json();
```

- 支持 `GET/HEAD/POST/PUT/DELETE/PATCH`;
- 默认超时 15 秒；
- `pageHeaders` 只在目标与当前页面同站且在插件声明域内时生效；
- `Cookie` 优先取页面请求头记录器，缺失时从系统 CookieManager 补充；
- 不允许插件直接读取 Cookie 或页面头值；
- 跨站请求不会附带页面头。

## ctx.storage

用于插件持久化数据。

```js
await ctx.storage.set('lastEpisode', 3);
const last = await ctx.storage.get('lastEpisode');
```

- 每插件独立命名空间；
- 单插件 ≤1MB，全部插件合计 ≤16MB；
- 键名 ≤128 字符；
- 值必须是可 JSON 序列化的数据。

## ctx.log

```js
await ctx.log('loaded', ctx.env.pageUrl);
```

写入 Web 调试页的插件日志，不抛异常。

## 限制

- 插件全局没有 `window/document/fetch/localStorage`;
- `ctx.dom`、`ctx.video`、`ctx.player`、`ctx.navigate`、`ctx.episodes.set`、`ctx.qualities.set` 仅在当前页面 host 命中插件声明域时可用；
- 无页面或非当前插件页面时调用会 reject `page-not-ready`;
- 页面在声明域外时调用会 reject `out-of-scope`;
- 插件之间不共享 global；
- 同步 JS 执行有 CPU 截止时间，防止死循环。
