# 网页视频插件开发文档

本应用「网页视频」功能是插件容器：频道、分类、站点适配逻辑全部由插件提供；程序内置逻辑只做插件管理（仓库/安装/更新/启停）、沙箱隔离、工具 API、播放器壳与遥控按键。本文说明如何编写插件、如何安装调试。

设计规格见 `docs/browser-plugin-design.md`（本目录内 zip 仅是打包好的示例，zip 内根目录必须直接包含 `plugin.json`，可选 `main.js` 与 `assets/`）。

## 快速开始

1. 打开 Web 面板「网页视频 → 插件管理」。
2. 「本地安装」上传 demo zip（`docs/demo-plugins/demo-channels.zip`、`demo-bilibili.zip`、`demo-generic.zip`），或粘贴单插件清单 URL。
3. 启用插件后，「频道」视图出现插件声明的频道；点击频道即由电视端打开并注入该插件。
4. 电视端播放中按遥控器菜单键（MENU/Tab）呼出侧边抽屉：清晰度 / 选集 / 频道三分区。

## 1. 插件结构

```
my-plugin/
├── plugin.json   # 必须：清单（声明频道/分类/能力/域）
├── main.js       # 可选：脚本（声明能力时需要）
└── assets/       # 可选：随插件携带的资源（JSON 数据等，≤5MB/文件）
```

- 本地安装：把上述目录打成 zip 上传（总量 ≤20MB、单文件 ≤5MB、条目 ≤500、压缩比 >100× 拒绝；zip 内不得有 `../` 路径穿越）。
- 仓库安装：仓库清单声明 `plugins[{id,name,version,manifest,script,assets}]`，manifest/script/assets 为相对仓库 URL 的路径或绝对 http(s)；icon 仅 https。清单 ≤2MB、条目 ≤500。
- 安装后存于电视 `filesDir/browser/plugins/<id>/`；用户数据在 `userdata/<id>/`（更新不覆盖、卸载默认保留）。

## 2. plugin.json

```json
{
  "id": "demo-bilibili",
  "name": "示例：哔哩哔哩",
  "version": "1.0.0",
  "apiVersion": 1,
  "desc": "可选描述",
  "capabilities": ["ok", "fullscreen", "episodes", "playEpisode", "qualities", "setQuality", "onPageLoaded"],
  "domains": ["api.bilibili.com"],
  "categories": [{ "tag": "bili", "name": "哔哩哔哩" }],
  "channels": [
    { "name": "B站首页", "url": "https://www.bilibili.com", "category": "bili" }
  ]
}
```

- `id`：`^[a-z0-9][a-z0-9._-]{0,63}$`，全局唯一；同一仓库新版本可更新；跨来源安装会被拒绝（需先卸载或显式切换来源）。
- `apiVersion`：内核契约版本（当前 1；内核兼容 N-1，超出时插件脚本不注入，仅频道数据生效）。
- `capabilities`：可选能力白名单——`ok, play, pause, togglePlay, seek, next, prev, fullscreen, pickVideo, episodes, playEpisode, qualities, setQuality, onPageLoaded`。
- `channels[].options` 固定支持 `site`（站点标记，进入 `ctx.env.channel.site`）、`loginUrl`（登录页）、`autoNextSelector`。
- 同一插件内相同 URL（trim+去尾部 `/`）只保留第一条；不同插件可声明相同 URL，点击哪个条目就注入哪个插件。

## 3. 能力契约（main.js）

在沙箱中注册全局对象（唯一入口）：

```js
window.__tvBrowserPlugin = {
  apiVersion: 1,
  ok: async (ctx) => { await ctx.dom.click('.bpx-player-ctrl-play'); },
  play: async (ctx) => {},
  pause: async (ctx) => {},
  togglePlay: async (ctx) => {},
  seek: async (ctx, delta) => {},        // 秒，±10
  next: async (ctx) => {},
  prev: async (ctx) => {},
  fullscreen: async (ctx) => {},
  pickVideo: (ctx) => '#bilibili-player video',  // 或 ctx.dom 句柄；未声明走内核默认「面积最大可见」
  episodes: async (ctx) => [{ name: '第1集', url: '...' }],
  playEpisode: async (ctx, ep) => {},
  qualities: async (ctx) => [{ name: '1080P 蓝光' }],
  setQuality: async (ctx, index) => {},  // 超时 10s
  onPageLoaded: async (ctx) => {}
};
```

- 能力以 `capabilities` 为准：声明未实现 → 回退内核默认并记日志；实现未声明 → 不调用；异常/超时（默认 5s，setQuality 10s）→ 回退默认，不影响播放。
- 未声明的能力由内核默认逻辑处理（点页面播放按钮→video 兜底、CSS 全屏、按钮文本启发式等）。
- 每次调用内核都重建 `ctx.env`；SPA 路由变化只更新 env，整页导航后 iframe 重建并重握手、重放 `onPageLoaded`。

## 4. ctx 工具 API（8 项）

插件访问页面/网络的唯一途径。全部异步 Promise + 超时。

### ctx.env

```js
ctx.env = {
  pageUrl: 'https://www.xx1.com/play/123',  // 声明域内为完整 URL；域外脱敏为 scheme://host/
  prevUrl: 'https://www.xx1.com/',           // 上一页；首次为空
  host: 'www.xx1.com',
  plugin: { id: 'demo-bilibili', version: '1.0.0' },
  channel: { name: '番剧', url: '...', category: 'bili', site: 'xx1' },  // 会话内固定
  channelKey: 'demo-bilibili:https://www.xx1.com/theater'                  // 插件id + ':' + 归一化频道URL
}
```

多站点插件按 `ctx.env.host` 或 `ctx.env.channel.site` 路由；不认识站点 `return null` / `throw` 回退内核默认。

### ctx.request(url, opts)

跨域 HTTP：`{ method, headers, body, timeoutMs }` → `{ ok, status, body, text(), json() }`。走原生 HttpFetcher（SSRF 公网校验/重定向/gzip/超时）；并发 ≤4、每插件 ≤30 次/分钟。仅当请求 URL 与插件声明域（全部 channels[].url / options.loginUrl 的注册域 eTLD+1 + `domains[]`）同注册域时自动附带该域 WebView Cookie；其它域匿名。无 `ctx.cookie.get`。

### ctx.dom

- `ctx.dom.query(selector)` / `queryAll(selector)` → 受控句柄（`{__handle:'hN'}`）。
- `ctx.dom.click(target)` / `text(target)` / `attr(target, name)`：接受选择器或句柄。
- `ctx.dom.wait(selector, timeoutMs)`：等待元素出现；timeout ≤30s、并发 ≤4。
- 选择器 ≤256 字符，禁止 `"` `'` `\` `<` `>` `\r` `\n`（只作为 JSON 数据参数传递，绝不拼接进 JS 字符串）。
- 句柄悬空（SPA 重渲染）时内核按原 selector 自动重解析一次，仍失败则报错。

### ctx.video()

主 video 控制句柄：`play() / pause() / seek(delta) / currentTime / duration / paused / ended` + 事件订阅（`v.on('play'|'pause'|'ended', cb)`）。主 video 由 `pickVideo` 决定，未声明走「面积最大可见」默认规则。

### ctx.navigate(url)

页面跳转，仅 http/https 且仅限插件声明域。

### ctx.episodes.set(list)

上报选集：`[{name,url}]`，≤200 项、`name`≤64、`url`≤2048，超限整次拒绝。也可实现 `episodes(ctx)` 供内核拉取（抽屉首次打开且无上报数据时调用一次；push/pull 先到者生效）。整页导航后上报清空。

### ctx.qualities.set(list, currentIndex)

上报清晰度：`[{name}]` ≤50 项、`name`≤64。用户在抽屉选中后内核回调 `setQuality(ctx, index)`（index 以选择瞬间列表为准，重报后旧 index 作废）；插件用 `ctx.dom` 切换并重报高亮。内核不做清晰度启发式。「打开自动设置清晰度」推荐实现：用户选过 → `ctx.storage.set('quality', name)`；`onPageLoaded` 里 `ctx.dom.wait` 等菜单出现后应用并重报。

### ctx.storage.get(key) / set(key, value)

插件用户数据持久化（`userdata/<id>/`；每插件 ≤1MB、总 ≤16MB；沙箱内 localStorage 不可用，一律走 ctx.storage）。

### ctx.log(...)

调试日志（环形 ≤200 条）。

## 5. 域门控（重要）

- `ctx.dom.*` / `ctx.video()` / `ctx.episodes.set` / `ctx.qualities.set` 仅在当前页面 host 命中插件声明域时生效；域外返回 `out-of-scope` 并回退内核默认，iframe 不销毁、`onPageLoaded` 照常；回到声明域恢复。
- 域外 `ctx.env.pageUrl/prevUrl` 脱敏为 `scheme://host/`。
- 插件生命周期 = 打开该频道到切台/退出浏览器；页面跳转到任何域名都不换插件；抽屉切台按新频道 `pluginId` 切换插件。

## 6. Chrome 83 基线（电视 WebView）

插件与工具对象不得依赖：`crypto.randomUUID`（Chrome 92+）、沙箱 iframe 的 `localStorage/sessionStorage`（抛 SecurityError）、`structuredClone`（Chrome 98+）、顶层 `await`。随机数用 `Math.random`，持久化一律 `ctx.storage`。

## 7. 安装方式

- **本地 zip**：插件管理 → 本地安装 → 上传 zip。
- **单插件清单 URL**：`https://.../plugin.json`（程序拉取并校验）。
- **仓库订阅**：插件管理 → 添加仓库（仓库清单 JSON）；可安装/更新/启停/卸载/排序/检查更新。不内置官方仓库。

## 8. 已调研站点选择器（供插件作者参考）

| 站点 | 播放器容器 | 全屏按钮 | 播放按钮 |
|---|---|---|---|
| 央视网 tv.cctv.com | `#_video_player` | `#player_fullscreen_player`、`.videoFull` | — |
| 哔哩哔哩 | `#bilibili-player-wrap` | `.bpx-player-ctrl-full`（跳过 `.bpx-player-ctrl-web` 网页全屏） | `.bpx-player-ctrl-play` |
| 爱奇艺 | `#video` | `playerButtons_fullScreenBtn__R0GRr` | — |
| 腾讯视频 | `.txp_videos_container` | `.txp_btn_fullscreen` | `.txp_btn_play` |
| 优酷 | `#ykPlayer` | `kui-toplayer-quanping`（拼音） | `.kui-play-icon-0` |
| 芒果 | `#mgtv-player-wrap` | — | — |

utao 思路摘要（仅参考，不搬代码）：CSS 强制铺满播放器容器（`position:fixed;100vw/100vh`）；OK 键点平台播放按钮；选集可走平台 API（如 B站 `api.bilibili.com/pgc/view/web/ep/list`，需带浏览器 UA）或 DOM 列表抓取。

## 9. Demo 说明

- `demo-channels`：纯数据插件（813 频道，无脚本）——演示只声明频道/分类。
- `demo-bilibili`：`ok/fullscreen/episodes/playEpisode/qualities/setQuality/onPageLoaded`——演示跨域请求、选集/清晰度菜单、ctx.storage 记忆自动清晰度。
- `demo-generic`：`ok/play/pause/seek/next/prev` 通用选择器——演示部分声明 + 其余回退内核默认。

## 10. 调试技巧

- `ctx.log('...')` 输出调试信息（环形 200 条）。
- 能力异常/超时会回退内核默认：先确认 `capabilities` 声明与 `__tvBrowserPlugin` 方法名一致。
- 域外工具返回 `out-of-scope` 属预期行为；回到声明域自动恢复。
- 整页导航后（含切清晰度触发 reload）需在 `onPageLoaded` 重新上报 episodes/qualities。
