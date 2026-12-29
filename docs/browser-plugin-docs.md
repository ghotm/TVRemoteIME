# 网页视频 QuickJS 插件开发文档（v2）

> 本文档对应 `docs/browser-plugin-quickjs-design.md` 的 QuickJS-NG 全新设计；旧 iframe 插件、旧 `plugin.json` 字段与旧 `main.js` 约定全部废弃。

## 1. 快速开始

一个插件就是一个目录（或 zip）：

```
demo-generic/
  plugin.json      # 清单（必填）
  plugin.js        # 单入口 ES Module（默认，可改为 src/plugin.js 等）
  src/helper.js    # 可选：被入口 import 的本地模块
```

最小 `plugin.json`：

```json
{
  "id": "demo",
  "name": "示例插件",
  "version": "2.0.0",
  "apiVersion": 2,
  "minKernel": 2,
  "script": "plugin.js",
  "capabilities": ["ok", "play", "pause", "seek", "next", "prev", "fullscreen"],
  "methods": ["channels"],
  "categories": [{ "tag": "live", "name": "直播" }],
  "groups": [
    {
      "id": "fixed",
      "name": "固定频道",
      "category": "live",
      "channels": [{ "name": "CCTV-1", "url": "https://tv.cctv.com/live/cctv1/" }]
    },
    {
      "id": "dynamic",
      "name": "动态频道",
      "category": "live",
      "ttlSec": 300,
      "refreshOnOpen": true,
      "provider": { "method": "channels", "params": { "region": "cn" } }
    }
  ]
}
```

入口 `plugin.js`：

```js
export async function ok(ctx) {
  const btn = await ctx.dom.query('.bpx-player-ctrl-play,.txp_btn_play,.vjs-big-play-button');
  if (btn) { await ctx.dom.click(btn); return true; }
  const v = await ctx.video();
  if (!v.found) return false;
  return v.paused ? v.play() : v.pause();
}

export async function channels(ctx, params) {
  return {
    items: [
      { name: '示例频道', url: 'https://example.com/live', site: 'demo' }
    ]
  };
}
```

> 插件代码全部在 QuickJS-NG 中执行，没有 `window/document/fetch/localStorage`。页面 DOM 操作通过 `ctx.dom`，网络请求通过 `ctx.http.request`。

## 2. plugin.json 字段

### 2.1 顶层字段

| 字段 | 必填 | 说明 |
|---|---|---|
| `id` | 是 | `^[a-z0-9][a-z0-9._-]{0,63}$`，同 id 跨来源需显式切换来源 |
| `name` | 是 | ≤80 字符 |
| `version` | 是 | ≤32 字符，按数值段比较 |
| `desc` | 否 | ≤500 字符 |
| `apiVersion` | 是 | 当前必须为 `2` |
| `minKernel` | 否 | 0..1000，当前内核 `KERNEL_VERSION=2` |
| `minUserdataVersion` | 否 | ≤32；大于旧版本且已有用户数据时提示清除数据 |
| `script` | 否 | 入口脚本，默认 `plugin.js`，必须是包内相对 `.js/.mjs` 路径；纯静态插件（无 capabilities/methods）可省略 |
| `capabilities` | 否 | 能力名数组；声明后必须导出同名函数 |
| `methods` | 否 | 动态目录方法名数组；声明后必须导出同名函数 |
| `domains` | 否 | 额外声明域（≤50），用于 Cookie/navigate/页面工具门控 |
| `remoteModules` | 否 | 远程 CDN 模块 `{url, sha256?}` 数组（≤50，仅 https .js/.mjs） |
| `remoteCacheTtlSec` | 否 | 0..2592000，默认 86400；0=每次创建 context 重新下载 |
| `catalogEffects` | 否 | 目录调用允许的页面副作用：`navigate/click/videoControl/episodes/qualities` |
| `popupCloseSelectors` | 否 | 页面弹窗关闭按钮选择器数组（≤20）；声明后弹窗只按该列表关闭，不再走宿主通用兜底 |
| `nextMethod` | 否 | 自动连播调用的能力名，默认 `next`；必须已在 `capabilities` 中声明；连续剧可按插件实现配置为 `prev` 等 |
| `categories` | 否 | 一级分类 `{tag,name}`（≤64） |
| `groups` | 是 | 二级分组（1..64） |
| `files` | 否 | 插件包内文件相对路径列表（≤200），必须包含入口脚本及本地 import 模块 |

### 2.2 capabilities（Player 能力）

`ok`、`play`、`pause`、`togglePlay`、`seek`、`next`、`prev`、`fullscreen`、`pickVideo`、`episodes`、`playEpisode`、`qualities`、`setQuality`、`onPageLoaded`、`onPopup`。

- 每个能力就是入口模块的**命名导出函数**：`export [async] function ok(ctx) {}`。
- 声明但未实现：记 `declared-not-implemented` 调试事件，回退内核默认。
- 实现但未声明：记 `implemented-not-declared`，内核不会调用。
- `capabilities` 与 `methods` 不得重名（重名会导致 `export-name-conflict`）。
- 能力函数抛异常/超时（默认 5s；`onPageLoaded`/`setQuality` 10s）时，动作类能力回退内核默认并记 `capability-timeout`。
- 参数：`seek(ctx, deltaSeconds)`、`playEpisode(ctx, ep)`（`{name,url}`）、`setQuality(ctx, index)`；其余只有 `ctx`。

### 2.3 methods（目录方法）

```js
export async function <method>(ctx, params) { return { items: [...] }; }
```

- `params` 来自 `groups[].provider.params`。
- 返回必须是 `{items: [...]}`，≤500 项、总 JSON ≤2MB。
- 每项 `{name, url, loginUrl?, autoNextSelector?, site?}`；`url` 必须 http/https；重复 URL 会去重。
- 任意非法项导致整次失败，不更新缓存。
- 目录方法也可以调用 `ctx.dom/ctx.video` 读取当前同插件页面；无页面时页面类工具 reject `page-not-ready`。
- 自动连播：插件实现 `episodes` 时，宿主在播放结束后按清单 `nextMethod`（默认 `next`）调用对应能力；只实现其中一个方法即可，缺少所配置的方法时不会自动连播，也不会按选集列表顺序推算。
- 目录调用默认只读页面：`dom.query/queryAll/text/attr/wait` 与 `ctx.video()` 只读可用；`navigate`、`dom.click`、`video.play/pause/seek`、`episodes.set`、`qualities.set` 需要 `catalogEffects` 声明，否则 reject `not-allowed-in-catalog`。

### 2.4 groups（静态/动态二选一）

- `id`：`^[a-z0-9][a-z0-9._-]{0,63}$`，插件内唯一。
- `name`：1..80。
- `category`：缺省 `default`。
- 静态分组：`channels` 数组；频道项 `{name,url,loginUrl?,autoNextSelector?,site?}`。
- 动态分组：`provider: {method, searchMethod?, params?}`；`ttlSec` 默认 300（0=恒过期）；`refreshOnOpen` 默认 true。
- 分组内搜索：声明 `provider.searchMethod`（必须是 `methods` 中的方法）后，Web 分组页显示搜索框，调用 `GET /browser/catalog/search?pluginId=&groupId=&wd=`，宿主以 `params = provider.params + {keyword}` 调用 `searchMethod`，返回 `{items}`（不写动态缓存，≤500 项、总 JSON ≤2MB）。未声明则分组不可搜索。
- 动态刷新真值表（Web/TV 共用）：手动刷新必刷；无缓存必刷；`stale=true` 按过期处理；TTL 内不刷；过期时 `refreshOnOpen=true` 才自动刷；`ttlSec=0` 恒过期。
- 缓存文件 `filesDir/browser/cache/<pluginId>/<groupId>.json`，失败保留旧缓存。
- `groupKey = pluginId + ":" + groupId`。

### 2.5 页面弹窗处理（可选）

插件可按需接管页面弹窗；优先级与语义如下（不会叠加兜底）：

1. **声明 `onPopup` 能力**：宿主检测到弹窗后只调用插件导出的 `export async function onPopup(ctx, info)`；插件失败/返回 `{action:'ignore'}` 时也**不会**回退通用关闭。
2. **未声明 `onPopup`，但声明 `popupCloseSelectors`**：宿主只按该选择器数组点击关闭；失败也**不会**回退通用关闭。
3. **两者都未声明**：宿主使用通用弹窗检测与关闭（`popup.genericClose`）。

`onPopup` 参数 `info`：`{found,type:'login'|'vip'|'popup',text,closeFound,key}`。插件可通过 `ctx.dom` 自行关闭，例如：

```js
export async function onPopup(ctx, info) {
  if (info.type === 'login' && /\/login/.test(ctx.env.pageUrl)) return { action: 'ignore' };
  const btn = await ctx.dom.query('.bili-mini-close, .bili-mini-close-icon');
  if (btn) { await ctx.dom.click(btn); return { action: 'dismiss' }; }
  return { action: 'ignore' };
}
```

`popupCloseSelectors` 示例：

```json
"popupCloseSelectors": [".bili-mini-close", ".bili-mini-close-icon"]
```


### 2.6 多文件 / CDN 模块

- 入口和本地模块都是 ES Module；支持 `import`/`export ... from`/动态 `import()`。
- 本地 import 只允许 `./`、`../`，规范化后必须在插件根目录内；只允许 `.js/.mjs`。
- 远程 import 必须先在 `remoteModules` 声明 `https://...` URL；未声明会 `import-not-declared`。
- 远程模块内部相对 import 解析为远程 URL，且同样必须在 `remoteModules` 声明；远程模块不能 import 本地 `plugin://`。
- 远程模块在 context 创建前由宿主在独立线程异步预取（当前串行，单模块 ≤2MB、总量 ≤10MB、单模块超时 15s、总超时 60s、仅 https、公网 SSRF 与重定向最终 URL 校验）；`sha256` 声明后必须匹配，失败不覆盖旧缓存。
- 模块限额：本地 ≤100 个、单模块 ≤2MB、本地总量 ≤10MB；单 context 合计 ≤150。

## 3. 统一 ctx

每个插件一个 JSContext；所有能力与目录方法共享同一工具集与插件存储。每次调用使用带独立 `ctx.env` 快照的 ctx facade（工具集合一致；页面字段由 getter 实时读取）：

```js
ctx.env = {
  mode: 'player' | 'catalog',
  method, group, params,       // 调用创建时固定只读快照
  plugin: { id, version },
  channel: { name, url, category, site, loginUrl } | null,
  channelKey,
  pageUrl, prevUrl, host       // 实时 getter；无页面为空；域外脱敏
}
```

### 3.1 ctx.dom

选择器必须是 ≤256 字符字符串，禁止 `" ' \ < > \r \n`；也可传不透明句柄 `{__handle}`。

| 方法 | 返回 / 说明 |
|---|---|
| `ctx.dom.query(sel)` | `handle \| null` |
| `ctx.dom.queryAll(sel)` | `handle[]` |
| `ctx.dom.click(target)` | `true`；失败 reject `click-failed` |
| `ctx.dom.text(target)` | 文本字符串 |
| `ctx.dom.attr(target, name)` | 属性值或 `null`；`name` ≤64 |
| `ctx.dom.wait(sel, timeoutMs)` | `handle \| null`；默认 10s，上限 30s，每 context 并发 ≤4，超时返回 null |

无页面或非当前插件页面 → reject `page-not-ready`；页面不在声明域 → `out-of-scope`。句柄悬空会按原 selector 重解析一次，仍失败 `stale-handle`。

### 3.2 ctx.video()

```js
const v = await ctx.video();
v.found; v.currentTime; v.duration; v.paused; v.ended;
await v.play(); await v.pause(); await v.seek(10); await v.refresh();
v.on('play' | 'pause' | 'ended', (state) => {});
```

主 video 默认取面积最大的可见 `<video>`；`pickVideo(ctx)` 可返回选择器或句柄覆盖。

### 3.3 ctx.http.request(url, opts)

```js
const res = await ctx.http.request('https://api.example.com/list', {
  method: 'GET',
  headers: { 'Referer': 'https://example.com' },
  pageHeaders: ['cookie', 'referer', 'origin', 'x-custom-header'],
  timeout: 15000
});
res.ok; res.status; res.body; res.error; res.code;
await res.text(); const data = await res.json();
```

- `method` 白名单 `GET/HEAD/POST/PUT/DELETE/PATCH`；`timeout` 1000..60000。
- `headers` ≤64 项，禁止 CRLF 与 `host/content-length/connection/upgrade/transfer-encoding/cookie`。
- `pageHeaders`（可选数组）：显式声明要从当前 WebView 页面请求头记录器附加的请求头名，默认**不附带任何页面头**；仅当当前插件页面与请求 URL 同站（eTLD+1）、两者都在声明域内、且记录器中有该头时才附加；没有就跳过并写入一条 `page-header-missing` 警告调试日志（只含头名/目标 host，不含值/Cookie）。`cookie` 可从 CookieManager 补充（同样仅同站）；插件无法直接读取 Cookie 值。
- 页面请求头记录器只在内存中保存当前页面同站请求头（按 host 细分并带同站回退），页面整页导航、SPA 路由变化、频道切换时整体替换；不落盘、不记录到调试日志。
- 限流：全局并发 ≤4、每插件 ≤30 次/分钟；超限 `ok:false, code:'rate-limited'`。
- 响应总是 resolve 对象；`json()` 解析失败 reject `invalid-json`。
- 非 2xx 时 `ok:false` 且 `error:"HTTP <status>"`（GET/HEAD 仍可读取 body）。

### 3.4 其他工具

| 方法 | 说明 |
|---|---|
| `ctx.navigate(url)` | 仅 http/https 且目标在声明域；整页导航并进入历史 |
| `ctx.episodes.set(list)` | ≤200 项 `{name 1..64, url 0..2048}`；url 非空必须 http/https；返回 true |
| `ctx.qualities.set(list, currentIndex)` | ≤50 项 `{name 1..64}`；返回 true |
| `ctx.storage.get(key)` / `set(key, value)` | 插件统一 `userdata/<id>/storage.json`；key ≤128；单插件 ≤1MB、总 ≤16MB；缺失 key 返回 `null`；并发 set last-writer-wins |
| `ctx.log(...args)` | 写调试日志（≤2000 字符）；不抛出 |
| `setTimeout/clearTimeout/setInterval/clearInterval` | 宿主定时器；每 context ≤32 个，最小 10ms |
| `console.log/warn/error` | 转调试日志 |

## 4. 能力默认回退

| 能力 | 默认行为 |
|---|---|
| `ok` | 点击页面播放按钮选择器（`.bpx-player-ctrl-play` 等）→ 否则切换主 video 播放/暂停 |
| `play/pause/togglePlay` | 主 video 播放/暂停 |
| `seek` | 主 video 当前时间 ±delta，钳制到 0..duration |
| `next/prev` | 点击页面「下一集/上一集」文本按钮；`autoNextSelector` 优先；不做 URL 数字递增 |
| `fullscreen` | `window.__tvFullscreen.request()`（CSS 全屏优先） |
| `pickVideo` | 默认最大可见 video |
| `episodes/qualities` | 无默认启发式，返回空 |
| `playEpisode` | 回退跳转 `ep.url`（仅 http/https 且声明域内，否则不跳并记事件） |
| `setQuality` | 无默认（不猜清晰度） |

自动播放：Page Agent 每 1.5s 扫描 video，非手动暂停时抵抗暂停；`ended` 且 `autoNext` 时调用清单 `nextMethod` 指定的能力（默认 `next`）。

## 5. 声明域

统一声明域 = `plugin.json.domains[]` ∪ 所有静态 `groups[].channels[].url/loginUrl` 的 eTLD+1 ∪ 当前打开频道 URL/loginUrl 的 eTLD+1。

- `ctx.dom/video/episodes.set/qualities.set` 仅当前页面 host 命中声明域时生效。
- `ctx.navigate` 仅允许声明域。
- `ctx.http.request` 的 Cookie/其它页面头仅通过 `pageHeaders` 显式申请、同站同声明域且记录器有值时才附加。
- 页面域外：`ctx.env.pageUrl/prevUrl` 脱敏为 `scheme://host/`，页面工具 `out-of-scope`。

## 6. 调试与错误码

- Web「网页视频 → 插件管理 → 调试」显示调试日志；`GET /browser/debug?since=&pluginId=&mode=&limit=` 增量查询。
- `GET /browser/debug/source?pluginId=&file=<包内相对路径>&sha256=` 读取包内 `.js/.mjs` 源码；`module=<url>` 读取已声明且已缓存的远程模块源码。
- 当前实现会产出的主要错误码：`invalid-selector`、`invalid-handle`、`stale-handle`、`not-found`、`click-failed`、`invalid-attr`、`too-many-waits`、`out-of-scope`、`page-not-ready`、`invalid-url`、`rate-limited`、`invalid-args`、`invalid-key`、`storage-limit`、`storage-total-limit`、`invalid-list`、`too-many-episodes`、`too-many-qualities`、`invalid-item`、`invalid-name`、`invalid-json`、`plugin-error`、`not-implemented`、`declared-not-implemented`、`implemented-not-declared`、`plugin-not-loaded`、`capability-timeout`、`execution-timeout`、`invalid-result`、`tool-timeout`、`unknown-tool`、`import-not-found`、`import-path-invalid`、`import-not-declared`、`import-network-failed`、`import-integrity-failed`、`import-redirect-invalid`、`too-many-modules`、`module-too-large`、`modules-too-large`、`module-parse-error`、`module-load-error`、`plugin-load-error`、`not-allowed-in-catalog`。`runtime-restarted`、`context-destroyed`、`navigation-interrupted` 等为保留码（watchdog/runtime 重建尚未实现）。
- 回退原因：`no-context`、`incompatible`、`not-declared`、`not-implemented`、`not-ready`、`timeout`、`plugin-error`、`default-failed`（当前主要写入这些）。

## 7. 安装、仓库与更新

- 仓库清单 `{version?, name, desc?, plugins:[{id,name,version,desc,icon?,manifest?,files?:[{path,url?,sha256?}]}]}`；仓库清单 ≤2MB，plugins 超过 500 截断。
- 仓库 `files[]` 列出全部本地模块；省略则只下载入口脚本。
- 本地安装：zip（≤20MB、单文件 ≤5MB、条目 ≤500、压缩比 ≤100×、禁路径穿越；必须含合法 `plugin.json`）或单插件清单 URL（按 `files` 下载）。安装期会做静态 import/export-from/字面量动态 import 校验（zip 与清单 URL 共用）。当前未对 zip symlink 做平台级检测。
- 同 id 跨来源需 `switchSource=true` 显式切换；同仓库新版本大于已装才更新；安装/更新失败不覆盖旧插件。
- 插件更新/卸载/禁用/清数据会销毁对应 QuickJS context；用户数据默认保留，可勾选删除。

## 8. Demo 插件

- `docs/demo-plugins/demo-channels`：纯静态频道。
- `docs/demo-plugins/demo-generic`：通用页面控制能力。
- `docs/demo-plugins/demo-bilibili`：多文件 ES Module + 动态目录 + 选集/清晰度/存储示例。
- 对应 zip 可直接在 Web「插件管理 → 本地安装」上传。
