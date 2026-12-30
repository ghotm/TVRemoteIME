# 页面控制与播放器适配

当用户打开一个频道后，宿主会在 WebView 中加载页面并注入 Page Agent。插件可以通过 `ctx.dom`、`ctx.video` 和能力函数控制播放。

## 可控能力

入口模块中可导出以下页面能力：

```js
export async function ok(ctx) { ... }
export async function play(ctx) { ... }
export async function pause(ctx) { ... }
export async function togglePlay(ctx) { ... }
export async function seek(ctx, delta) { ... }
export async function next(ctx) { ... }
export async function prev(ctx) { ... }
export async function fullscreen(ctx) { ... }
```

宿主按电视遥控器或 Web 控制台的指令调用这些能力。未实现时使用内置默认逻辑。

## 1. 播放/暂停

```js
export async function play(ctx) {
  const btn = await ctx.dom.query('.bpx-player-ctrl-play');
  if (btn) { await ctx.dom.click(btn); return true; }

  const v = await ctx.video();
  if (!v.found) return false;
  await v.play();
  return true;
}
```

## 2. 选集

插件可返回选集列表，电视抽屉会显示“选集”区。

```js
export async function episodes(ctx) {
  const items = await ctx.dom.queryAll('.episode-item');
  const out = [];
  for (const el of items) {
    const name = await ctx.dom.text(el);
    const url = await ctx.dom.attr(el, 'data-url');
    if (name && url) out.push({ name, url });
  }
  return out;
}
```

切换选集：

```js
export async function playEpisode(ctx, ep) {
  if (!ep.url) return false;
  await ctx.navigate(ep.url);
  return true;
}
```

## 3. 清晰度

```js
export async function qualities(ctx) {
  const items = await ctx.dom.queryAll('.quality-item');
  const out = [];
  for (const el of items) {
    const name = await ctx.dom.text(el);
    if (name) out.push(name);
  }
  await ctx.qualities.set(out);
  return out;
}

export async function setQuality(ctx, index) {
  const items = await ctx.dom.queryAll('.quality-item');
  if (index < 0 || index >= items.length) return false;
  await ctx.dom.click(items[index]);
  return true;
}
```

- 最多 50 项；
- 每项 `name` 1..64 字符；
- 未上报时抽屉不显示清晰度区；
- 切换后页面可能刷新，插件应在 `onPageLoaded` 中重新上报。

## 4. 自动连播

```json
{
  "nextMethod": "next"
}
```

- 默认调用 `next` 能力；
- 可配置为 `prev` 等其他已声明能力；
- 如果插件实现了 `episodes` 但缺少 `nextMethod` 指定的能力，视频结束后**不会自动连播**；
- 宿主不会根据选集列表顺序推算下一集；
- 自动连播完全由插件能力实现。

## 5. 弹窗处理

插件可以接管页面弹窗。

### 方式一：`onPopup`

```js
export async function onPopup(ctx, info) {
  if (info.type === 'login') return { action: 'ignore' };
  const close = await ctx.dom.query('.dialog-close');
  if (close) {
    await ctx.dom.click(close);
    return { action: 'dismiss' };
  }
  return { action: 'ignore' };
}
```

`info`：

```json
{
  "found": true,
  "type": "login | vip | popup",
  "text": "登录提示",
  "closeFound": true,
  "key": "unique-popup-key"
}
```

### 方式二：`popupCloseSelectors`

```json
"popupCloseSelectors": [".dialog-close", ".mask-close"]
```

- 最多 20 个选择器；
- 宿主只按该列表点击；
- 未声明 `onPopup` 和 `popupCloseSelectors` 时才使用宿主通用关闭逻辑。

## 6. 页面全屏

宿主内置了通用全屏逻辑，会寻找当前页面最大的可见 `<video>` 并尽量将其全屏。插件可以补充站点专属逻辑：

```js
export async function fullscreen(ctx) {
  const btn = await ctx.dom.query('.site-fullscreen-button');
  if (btn) { await ctx.dom.click(btn); return true; }
  return false;
}
```

## 7. 页面加载钩子

```js
export async function onPageLoaded(ctx) {
  await ctx.episodes.set(await episodes(ctx));
  await ctx.qualities.set(await qualities(ctx));
}
```

页面每次整页加载或插件重建后会调用一次，适合重新上报选集、清晰度和登录态。

## 8. 页面请求头

```js
const res = await ctx.http.request('https://api.example.com/data', {
  pageHeaders: ['cookie', 'referer', 'origin']
});
```

- 只有列出的头会从当前页面记录器附加；
- 目标必须与当前页面同站且在插件声明域内；
- 记录器中没有的头会跳过并写警告日志；
- 页面跳转或频道切换后记录器整体清空。
