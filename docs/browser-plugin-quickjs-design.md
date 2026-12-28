# 网页视频插件体系完整设计（QuickJS 版）

> 状态：设计定稿候选，**不实施**，等待用户确认后才编排实施计划。
> 本版取代 `browser-plugin-design.md`（iframe 版）与 `browser-plugin-dynamic-channels-design.md`（双运行时/隐藏 WebView 方案）中的运行时部分；调试部分整合 `browser-plugin-debug-plan.md` 并要求按 QuickJS 原生栈定位。
> 用户拍板（@3398@）：1) 全面切换 QuickJS，不保留 iframe 插件；2) 接受 QuickJS 原生依赖；3) 共用同一个 VM；4) 不兼容旧插件，全部替换。

## 1. 目标与范围

- 插件只做「频道目录 + 页面适配」，程序只做插件容器、播放器壳、页面桥、按键与调试设施。
- **所有插件 JS（player 与 catalog 两个入口）都在 QuickJS 中执行**，不再把插件源码注入 WebView iframe，不存在 `window.parent` / `addJavascriptInterface` 暴露给插件的问题。
- **单进程唯一一个 QuickJS 运行时（一个 JSRuntime，即用户说的“同一个 VM”）**，所有插件入口在其上以独立 JSContext 执行；player 需要 DOM/video 时经原生宿主调用 WebView 内的极简可信 **Page Agent**；catalog 不需要页面，可在未打开浏览器时后台刷新动态频道。
- 支持：静态频道 + 动态频道（二级页签打开/过期时由 catalog 入口拉取）、插件仓库/本地安装/更新（无旧插件兼容）、调试定位到 `player.js:行:列` / `catalog.js:行:列`、能力回退与声明-实现自检。
- 不实现：旧 iframe 插件兼容、旧 `window.__tvBrowserPlugin` 注入、`defaults.autoNext`、跨插件共享数据、migrations、官方内置仓库、旧 `browser_channels.json` 种子。

## 2. 总体架构

```
手机 Web 面板 ──HTTP──┐
                       ├─ BrowserRequestProcesser ─ PluginStore / CatalogManager / DebugLogStore
电视遥控/页面按键 ─ BrowserActivity ─┐                         │
                                  ├─ QuickJsRuntimeHost（单线程、单 JSRuntime）
电视端抽屉 / 频道切换 ───────────────┘       ├─ JSContext(player, 当前频道)
                                             ├─ JSContext(catalog, 按插件懒加载)
                                             └─ NativeHostBridge（ctx.* 宿主函数）
BrowserActivity 的 WebView（真实视频页面，只注入可信 PageAgent：DOM/video/事件/默认播放控制）
```

### 2.1 组件职责

- **QuickJsRuntimeHost（进程单例）**：拥有唯一 JSRuntime、唯一 QuickJS 宿主线程（`quickjs-host`）、上下文表、定时器队列、宿主函数注册、超时中断、内存上限、崩溃/OOM 后重建。所有 JS 调用都在该线程串行执行；Java 主线程/HTTP 线程只能投递任务。
- **JsContext**：一个 `JSContext` + 插件入口元数据（pluginId、entrypoint、script 文件名/sha256、version、apiVersion）+ 该上下文独立的 globals/定时器/待处理宿主调用。上下文之间不能访问彼此对象（QuickJS 独立 global）；共享 JSRuntime 的堆内存与中断控制（见 §9 残余风险）。
- **NativeHostBridge**：向 JS 暴露的宿主函数集合（仅白名单）；按上下文绑定 pluginId/entry，**不依赖 JS 自报身份**；负责将调用转发到 Java 执行器/主线程，再回到 `quickjs-host` resolve Promise。
- **Page Agent**：仅当 BrowserActivity 打开真实网页时注入 WebView 的固定可信 JS（不含插件代码）；提供 DOM/video 操作、video 事件、路由变化上报、默认播放/全屏/连播控制。插件只能通过 QuickJS ctx → 原生 → Page Agent 间接操作页面。
- **CatalogManager**：解析 `groups[]` 中带 `provider` 的动态分组，调用对应插件的 catalog JSContext 方法，校验返回、维护 TTL/单飞/旧缓存/刷新接口，并通知 Web/TV 更新菜单。
- **PluginStore**：插件/仓库/安装/更新/存储/菜单合并（见 §5、§8）。
- **DebugLogStore**：进程级调试事件环形存储与查询接口（见 §7）。
- **BrowserRequestProcesser / BrowserActivity**：HTTP 接口与电视端 UI（分类/分组两级页签、频道抽屉、播放会话）。

## 3. QuickJS 运行时模型

### 3.1 线程、事件循环与异步边界

- 唯一 `quickjs-host` 线程拥有 JSRuntime 与全部 JSContext；JS 代码绝不在主线程/HTTP 线程/NanoHTTPD 工作线程执行。
- 每个入口调用（能力、catalog 方法、页面事件、定时器）作为任务投递到宿主线程；任务内同步执行 JS，随后执行 QuickJS pending jobs（Promise 微任务）。宿主异步调用（http/storage/dom/video）由 Java 执行器完成后投回宿主线程 resolve/reject 对应 Promise。
- 单次 JS 任务有 CPU 截止时间：通过 QuickJS interrupt handler 检查当前调用的 deadline；触发中断时该调用以 `execution-timeout` 失败，**销毁该 JSContext 并按需重建**（避免半中断状态污染）；等待宿主 I/O 不计 CPU 中断，而按调用总超时 reject Promise（见 §3.4）。
- 宿主线程一次只执行一个 JS 任务；异步宿主调用可并行（受各自并发/限流限制），完成后回到宿主线程依次 resolve。

### 3.2 VM/Context 隔离（“共用同一个 VM”）

- 一个 JSRuntime（一个 QuickJS 原生实例）承载所有 JSContext；每个插件入口创建独立 JSContext：
  - player：当前打开频道所属插件的 player 入口上下文（切台/换插件时销毁，页面内跳转/SPA 不销毁，仅 epoch++）。
  - catalog：按插件懒创建，调用结束保留到 TTL/LRU 上限（例如最多 8 个 context；未使用时回收），随插件更新/卸载/禁用销毁。
- JSContext 不共享 global，不提供 `parent`/`window`/`document`/`fetch`/`XMLHttpRequest`；只设置少量确定的全局（§3.3）。
- JSRuntime 共享内存配额与栈限制；任何一个插件的死循环由 interrupt 截止时间中止；全局内存耗尽时宿主销毁全部上下文并重建 JSRuntime（有序返回 `runtime-restarted`，正在等待的调用失败；UI 状态保留，按需重新加载）。

### 3.3 QuickJS 全局环境与兼容范围

- 使用 QuickJS 的 ES2020 能力：`Promise`、`async/await`、`JSON`、`Map/Set`、`RegExp`、`Date`、`Math`、`Proxy`、`Symbol`、`BigInt`、`TextEncoder/TextDecoder`（若绑定未提供由 polyfill 补）、`URL/URLSearchParams`、`atob/btoa`、`queueMicrotask`。
- 宿主提供（Bootstrap 注入，受控）：
  - `setTimeout/clearTimeout/setInterval/clearInterval`：由宿主定时器线程管理，按 context 隔离；上下文销毁自动清除；间隔/数量上限（每 context 定时器 ≤32 个，间隔 ≥10ms）。
  - `console.log/warn/error`：转发到 `ctx.log`，带来源标记。
  - 不提供：`fetch`、`XMLHttpRequest`、`WebSocket`、`localStorage/sessionStorage`、`document/window/navigator`、`require/import`（ES module loader 禁用）、`process`、`WebAssembly`（关闭）、`Worker/SharedArrayBuffer/Atomics`、QuickJS `std/os` 模块。
- 插件使用 `ctx.http.request` 联网，`ctx.storage` 持久化，`ctx.dom/ctx.video` 操作页面（仅 player）。
- 每个脚本以独立文件名编译（`player.js` / `catalog.js`，无拼接、无 sourceURL 换算）；QuickJS 异常/栈天然是 `文件名:行:列`。

### 3.4 超时、限额与错误处理

- 单次调用总超时：player 能力默认 **5s**（`setQuality` 10s、`onPageLoaded` 10s）；catalog 方法默认 **15s**（上限 30s）；`ctx.dom.wait` 最长 30s（不占用调用总超时？**规则**：调用总超时限制的是插件返回/CPU 同步时间，`await` 宿主 `dom.wait` 的最长等待单独计入 ≤30s 且其宿主调用有自己的超时；插件在 wait 期间不占 CPU 中断，但仍受调用总超时约束——因此推荐把长等待放 `onPageLoaded`/catalog，文档明确“总超时 5s 包含 await 等待”，如需等待请把 timeout 设小或能力用异步回退；为保证可用性，`onPageLoaded` 与 catalog 可配置较长，见 §6）。
  - 简化明确：**能力总超时包含所有 await 时间**（默认 5s；onPageLoaded 10s；setQuality 10s；catalog 方法 15s）；`dom.wait` 自身超时 ≤30s 但受能力总超时约束；超时即 reject 并在允许时调默认回退（player）。同步 CPU 超过 1s 连续执行且未让出时 interrupt 也触发（防死循环），错误 `execution-timeout`。
- 内存：JSRuntime 全局堆上限 **64MB**（常量可调）；单 context 无法独立限额（共享堆），记录每 context 分配统计仅用于诊断；`JS_SetMaxStackSize` 1MB。
- 参数/结果大小：宿主调用 args JSON ≤2MB；单次工具返回 ≤8MB（request）；`ctx.storage` 单插件（player+catalog 合并）≤1MB、全部插件总量 ≤16MB；`ctx.log` 环形 200 条、单条 ≤2000 字符；episodes ≤200、qualities ≤50。
- 错误码（统一 `Error.code`）：`invalid-args`、`invalid-selector`、`invalid-handle`、`stale-handle`、`not-found`、`click-failed`、`invalid-attr`、`too-many-waits`、`out-of-scope`、`page-not-ready`、`navigation-interrupted`、`invalid-url`、`rate-limited`、`invalid-key`、`storage-limit`、`storage-total-limit`、`unknown-op`、`storage-error`、`invalid-list`、`too-many-episodes`、`too-many-qualities`、`invalid-item`、`invalid-name`、`invalid-field`、`plugin-error`、`not-declared`、`not-implemented`、`plugin-not-loaded`、`capability-timeout`、`execution-timeout`、`context-destroyed`、`runtime-restarted`、`method-not-found`、`invalid-result`。
- 插件抛出的非 Error 值统一包为 `plugin-error`（message 记录值摘要，无栈明确标记 `non-error-rejection`）。

## 4. 页面桥（Page Agent）

### 4.1 注入与接口

- BrowserActivity 加载频道网页（真实视频页面）；在 `onPageFinished`（以及 `onPageCommitVisible` 若可用）注入固定可信 `PAGE_AGENT_JS`（幂等：`window.__tvPageAgentVersion` 守卫，当前版本号常量）。不含任何插件源码；页面跳转后重新注入。
- 原生 → Page Agent：`webView.evaluateJavascript("window.__tvPageAgent && __tvPageAgent.call(" + callId + "," + JSON.stringify(op) + "," + JSON.stringify(args) + ")", callback)`；**args 用原生 `JSONObject.quote`/JSON 序列化数据参数**，选择器/URL 不拼进 JS 源码。
- Page Agent → 原生：注入 `JavascriptInterface` 对象 `__tvNativePage`（唯一暴露给页面的原生对象），方法 `result(callId, ok, payloadJson)` 与 `event(eventJson)`；原生校验 callId 属于当前 page session、epoch 匹配、payload 大小/字段形状；未知/过期丢弃。**Page Agent 不暴露任何 http/storage/debug 原生能力**（页面脚本能做的只有页面自身 DOM/video 操作）。
- 页面脚本可观察/伪造 PageAgent 调用结果或事件（主世界）；Page Agent 只持有页面本就可操作的 DOM/video，无额外特权；原生校验形状/epoch/大小，伪造只影响当前页面/插件数据，作为已声明残余风险（§9）。

### 4.2 命令集（仅 player ctx 使用）

- `dom.query(selector)` → handle `{__handle:"hN"}` 或 null；`dom.queryAll(selector)` → handle 数组；`dom.click(target)`、`dom.text(target)`、`dom.attr(target,name)`、`dom.wait(selector,timeoutMs)`。选择器白名单：非空字符串 ≤256 字符，禁止 `" ' \ < > \r \n`（JSON 数据通道，不拼 JS）；句柄悬空按原 selector+index 重解析一次；wait 并发 ≤4，轮询 250ms，超时返回 null；错误码同 §3.4。
- `video`：目标主 video 由 `pickVideo` 决定（插件能力返回 handle/selector，超时或无效回退默认：面积最大可见 video）；`ctx.video()` 返回 ctl（play/pause/seek/on/refresh）；`get` 返回 `{found,currentTime,duration,paused,ended}`；Page Agent 监听主 video 的 `play/pause/ended` 并把 `{event,state}` 发给原生，再分发到 QuickJS `ctx.video().on` 回调；`found` 必返；视频未找到时操作返回 false（play/pause/seek）不抛。
- 默认内核控制（可信 PAGE_AGENT）：自动播放轮询/抵抗暂停（尊重 MANUAL_PAUSE）、全屏引擎（CSS 全屏优先、点击全屏按钮/原生触摸/requestFullscreen 兜底、`window.__tvFullscreen={try,request,exit,isFull}`）、播放按钮点击启发式、上一集/下一集按钮文本启发式（不实现 URL 数字递增）、快进/快退 ±10s。`window.__tvBrowser` 默认入口仅由 Page Agent/内核保留，不暴露给插件代码。
- 页面导航事件：Page Agent 监听 `history.pushState/replaceState/popstate/hashchange` 与 `window.load`/原生 `onPageFinished`；SPA 路由变化更新 env（`pageUrl/prevUrl`）但不改 nav epoch；主框架整页导航由原生递增 nav epoch、清空 handles/episodes/qualities/pickVideo、在途调用 reject `navigation-interrupted`、重建 Page Agent 并调用 `onPageLoaded`。锚点/同页 hash 变化按 SPA 处理。
- 无页面时（未打开 BrowserActivity 或 Page Agent 尚未注入）：player ctx 的 dom/video/navigate 立即 reject `page-not-ready`；catalog 不提供这些 API；动态频道在后台仍可运行。

## 5. 插件清单、仓库与安装

### 5.1 `plugin.json`（QuickJS 版，破坏性变更，`apiVersion: 2`）

**层级与 UI 一一对应：`categories[]` = 一级页签，`groups[]` = 二级页签，每个 group 的 `channels[]` = 该页签下的频道，或 `provider` = 动态刷新该页签的频道。** 不再分开 `channels`/`dynamicChannels` 两个顶层数组（避免“静态频道隐式归组、动态频道显式成组”的不对称；也避免开发者误解频道与分组的层级）。

```json
{
  "id": "demo",
  "name": "Demo",
  "version": "2.0.0",
  "desc": "",
  "apiVersion": 2,
  "minKernel": 2,
  "minUserdataVersion": "",
  "entrypoints": {
    "player": {
      "script": "player.js",
      "capabilities": ["ok", "togglePlay", "fullscreen", "episodes", "playEpisode", "qualities", "setQuality", "onPageLoaded"],
      "domains": ["extra.example.com"]
    },
    "catalog": {
      "script": "catalog.js",
      "methods": ["channels"],
      "domains": ["api.example.com"]
    }
  },
  "categories": [{"tag": "live", "name": "直播"}],
  "groups": [
    {
      "id": "fixed",
      "name": "固定频道",
      "category": "live",
      "channels": [
        {"name": "固定频道", "url": "https://www.example.com/live",
         "loginUrl": "", "autoNextSelector": "", "site": ""}
      ]
    },
    {
      "id": "live-mobile",
      "name": "移动直播",
      "category": "live",
      "ttlSec": 300,
      "refreshOnOpen": true,
      "provider": {"method": "channels", "params": {"region": "cn"}}
    }
  ]
}
```

- 校验：
  - `id` 同前 `^[a-z0-9][a-z0-9._-]{0,63}$`；`name` ≤80；`version` ≤32；`desc` ≤500；`apiVersion` 必须为 2（内核常量 `KERNEL_API_VERSION=2`、`KERNEL_VERSION=2`）；`minKernel` 0..1000（默认 0，超过当前内核版本视为不兼容）；`minUserdataVersion` 可空/≤32。
  - `entrypoints.player`：必填 `script`，**固定为插件根目录 `player.js`**（不接受路径分隔符/子目录；无旧插件兼容，固定文件名最简且避免 zip 路径问题）；`capabilities` 为白名单子集（`ok,play,pause,togglePlay,seek,next,prev,fullscreen,pickVideo,episodes,playEpisode,qualities,setQuality,onPageLoaded`）；`domains` ≤50。
  - `entrypoints.catalog` 可选；`script` 必须固定为 `catalog.js`；`methods` 为非空字符串数组 ≤20，每项 `[a-zA-Z_][a-zA-Z0-9_]*` ≤64；`domains` ≤50。存在带 `provider` 的 group 时 catalog 必填且 provider.method 必须在 `methods` 中。
  - `categories` 可选、≤64（tag 非空≤64，name≤80）；group.category 为空时归 `default`；未在 categories 声明的 category 自动以 tag 作为显示名（追加在声明顺序之后）。
  - `groups` 必填、1..64 项；每项：`id` 必填且同插件内唯一（`^[a-z0-9][a-z0-9._-]{0,63}$`，用于二级页签/缓存/调试 key）、`name` 1..80（二级页签显示名）、`category` ≤64（默认 `default`）；**必须且只能二选一**：`channels`（静态分组）或 `provider`（动态分组）；同时存在/都缺失均校验失败。
  - 静态分组 `channels`：≤3000 项（所有 group 合计 ≤3000）；每项 `{name 1..120, url http/https, loginUrl 可空 http/https, autoNextSelector 可空≤256 且字符白名单, site 可空≤64}`（**扁平字段**，与 catalog 返回的频道项结构一致，不再有 options 嵌套）；同组/同插件内 URL 归一化去重；空数组允许（空分组）。
  - 动态分组：`ttlSec` 0..86400 默认 300（0=始终过期）；`refreshOnOpen` bool 默认 true；`provider` 必须为对象 `{method 必填（须在 catalog.methods 中）, params 可空 JSON 对象，序列化 ≤8KB}`；不允许同时写 `channels`（动态结果完全由 provider 提供；需要兜底可改静态分组+后续扩展，本期不做 fallback channels）。
  - 顶层旧字段 `capabilities`/`domains`/`match`/`defaults`/`channels`/`dynamicChannels` 不再被识别（记录校验警告；旧 iframe 字段不生效，无兼容）。`match` 不再存在：频道来源由 pluginId 决定，任意网址打开功能已删除。
- 没有 `entrypoints.player` 的纯目录插件可作为仅 catalog 插件（无 player 也可）；没有 `entrypoints.catalog` 的纯静态插件允许（必须无带 provider 的 group）。
- 声明域：
  - player 声明域 = 所有静态分组 `channels[].url`/`loginUrl` 的 eTLD+1 注册域 ∪ **当前打开频道 URL（静态或动态）及其 loginUrl 的注册域** ∪ `entrypoints.player.domains`（合法主机名）；动态频道打开时自动把该频道 host 纳入本会话声明域，保证 player 页面工具可用。
  - catalog 声明域 = `entrypoints.catalog.domains` 的注册域（**不自动加频道域**，需显式声明 API 域）。
  - 域匹配：host 等于域或为其子域；用于 Cookie 附加、navigate 目标、页面级工具域门控（当前页面 host 命中 player 声明域；域外 dom/video/episodes.set/qualities.set 返回 `out-of-scope`，env pageUrl/prevUrl 脱敏为 scheme://host/，但 onPageLoaded/脚本继续运行；回到声明域恢复；详见 §6.2）。

### 5.2 仓库清单与本地安装

- 仓库清单 `{version?, name?, desc?, plugins:[{id,name,version,desc,icon,manifest?,script?,catalogScript?,assets?}]}`（≤2MB，plugins ≤500 截断）。`icon` 仅 https；`manifest` 默认相对 `plugins/<id>/plugin.json`，可绝对 http(s)；`script`/`catalogScript` 默认为 `plugins/<id>/player.js`、`plugins/<id>/catalog.js`（相对仓库 base）或可显式给出；`assets[]` 逐文件下载到 `assets/`（可选，单文件 ≤5MB，总量 ≤20MB，数量 ≤100）。URL 均为相对/绝对 http(s)，解析以仓库清单 URL 为 base。
- 本地安装：
  1) 上传 zip（主）：校验 zip slip（规范化路径必须在目标目录内、禁 symlink/绝对路径/`..`）、条目 ≤500、单文件 ≤5MB、解压总量 ≤20MB、压缩比 ≤100×、必须含合法 `plugin.json`、`player.js`/`catalog.js` 按清单存在且 ≤2MB（与单文件 5MB 取严？**真源**：脚本上限 2MB，zip 单文件 5MB 仅用于 assets）；返回 sha256 摘要供核对；临时目录唯一（`zip_extract_<ts>_<rand>.tmp`）并在锁内校验后原子替换。
  2) 单插件清单 URL：下载 manifest（≤2MB），按 manifest 的 script 文件名相对于 manifest URL 下载 player.js/catalog.js（≤2MB 各）；不下载 assets（assets 仅 zip/仓库）；同 id 跨来源需先卸载（本地不支持 switchSource）。
- 仓库安装/更新：先拉清单快照（失败保留旧快照+lastError）；下载 manifest + player.js + catalog.js（有 capabilities/catalog 时缺失/非 2xx 视为失败，不覆盖旧插件；纯静态无脚本插件可无脚本）；同仓库新版本 `compareVersions >` 才更新（同版本需卸载重装）；跨来源拒绝并提示切换来源（`switchSource=true` 显式切换）；安装/更新保留 `enabled` 与 `userdata`；更新/卸载时清理该插件的动态缓存与运行时上下文；写入 `plugins/<id>/` 用 tmp+`.bak` 替换；启动恢复 `.bak/.tmp`。
- 存储布局：`filesDir/browser/{plugins.json, repositories/<repoId>.json, plugins/<id>/{plugin.json,player.js,catalog.js,assets/}, userdata/<id>/{storage.json, catalog-storage.json}, cache/<pluginId>/<groupId>.json}`；`plugins.json` 单锁读改写 + tmp+rename。`userdata/<id>/storage.json` 是 player+catalog 共享的插件级配额（单插件 1MB），catalog 使用独立键命名空间前缀 `catalog:` 还是独立文件？**定**：`userdata/<id>/storage-player.json` 与 `storage-catalog.json` 分别存，合并计 1MB/总 16MB（简单隔离且可诊断）。

## 6. 插件 API 契约

### 6.0 模块加载规则（ES Module，不需要 globalThis 注册）

- `player.js` 与 `catalog.js` 都是**单文件 ES Module**：QuickJS 把入口脚本作为 module 编译执行（`JS_EVAL_TYPE_MODULE`），宿主直接读取 module namespace 的**命名导出**（named exports）；插件不需要、也不使用 `globalThis.__tvPlayerPlugin` / `__tvCatalogPlugin` / `window` 之类的注册对象。
- **约定**：能力/方法的导出名就是方法名。`player.js` 导出 `export function ok(ctx){...}` / `export async function play(ctx){...}`；`catalog.js` 导出 `export async function channels(ctx, params){...}`。`export default` 不被识别（可用但宿主不读）；命名导出不是函数按“声明未实现”处理。
- 本期**不支持 `import` 语句**（包括相对路径与裸模块名；QuickJS 模块解析发现 import 直接报 `import-not-allowed`，不读取其它文件），避免安装/仓库清单需要追踪多文件与相对路径；需要拆分代码的插件可放 `assets/` 数据或在后续版本扩展相对导入。
- 每个 JSContext 创建时执行一次入口模块顶层代码；顶层运行期错误/语法错误（带 `player.js/catalog.js:行:列`）使本次加载失败并触发回退/错误事件；模块级变量在 context 生命周期内保持（页面跳转不清空），页面级状态请在 `onPageLoaded` 重置。
- 宿主通过 `JS_GetModuleNamespace` 枚举导出函数；声明/实现一致性自检就是 `capabilities`（或 `methods`）与导出键对比。

### 6.1 Player（入口 `player.js`，命名导出）

- 能力函数签名 `export [async] function <cap>(ctx, ...args)`（同步或返回 Promise）。`ctx` 仅对当前页面会话有效；没有全局 ctx。
- 能力清单（`plugin.json.entrypoints.player.capabilities` 声明才被调用）：
  - `onPageLoaded(ctx)`：握手/每次整页导航完成后调用一次；超时 10s；返回忽略。
  - `ok(ctx)`、`play(ctx)`、`pause(ctx)`、`togglePlay(ctx)`、`seek(ctx, deltaSeconds)`、`next(ctx)`、`prev(ctx)`、`fullscreen(ctx)`、`playEpisode(ctx, episode)`、`setQuality(ctx, index)`：动作能力；返回 `undefined`/Promises resolve 视为成功；抛错/超时回退默认并记录。`setQuality` 超时 10s，其余 5s。
  - `pickVideo(ctx)`：返回 selector 字符串或 dom handle `{__handle}`；无效/超时回退默认最大可见 video；picked 后 Page Agent 重新绑定 video 事件。
  - `episodes(ctx)` / `qualities(ctx)`：可选 pull 能力（返回数组）；也可用 `ctx.episodes.set` / `ctx.qualities.set` push；同 nav epoch 内抽屉首次打开且无数据时 pull 一次；push 与 pull 先到先得；超过 5s 超时回退空。episodes 项 `{name 1..64, url ≤2048 可空}`，≤200；qualities 项 `{name 1..64}`，≤50，`currentIndex` 可选整数（无效 -1）。
- 默认内核行为（可信 Page Agent/原生，能力未声明/失败/超时回退）：
  - `ok` = 点击页面播放按钮（选择器表：`.bpx-player-ctrl-play,.txp_btn_play,.kui-play-icon-0,.vjs-big-play-button,.vjs-play-control,.txp-btn-play,.prism-play-btn,[aria-label=播放],[aria-label=暂停],[title=播放],[title=暂停]`，过滤可见且不含 fullscreen/全屏/next/下一/prev/上一）否则切换主 video 播放/暂停；`play/pause/togglePlay/seek(±10s 钳制)/next（下一集文本/选择器，排除“下一页”）/prev（上一集文本/选择器）/fullscreen（CSS 全屏引擎）/playEpisode（跳转选集项 url）`；默认**不做清晰度启发式**；默认**不做 URL 数字递增**。
  - 自动播放：每 1.5s 扫描 video 播放/抵抗暂停（手动暂停后 MANUAL_PAUSE 生效）；ended 且 autoNext=true（5s 防抖）调用 next。`autoNext` 来自 `/browser/open` 参数/Web 复选，默认 true；`plugin.json` 无 defaults。
  - 全屏：CSS 固定铺满优先（`[data-tvfs]`，尝试 ≤12 次、1.5s 间隔）→ 点击全屏按钮 → 原生真实触摸桥（授予 user activation）→ requestFullscreen 兜底；用户退出全屏后不自动恢复，显式 `fullscreen()` 才重置；BACK 先退全屏不翻历史。
- Player ctx：
  - `ctx.env`：`{pageUrl, prevUrl, host, plugin:{id,version}, channel:{name,url,category,site}, channelKey}`；整页导航/SPA 路由变化时实时更新；域外 pageUrl/prevUrl 脱敏为 `scheme://host/`（插件仍能用 env.host 判断）。
  - `ctx.http.request(url, opts)`：见 §6.3。
  - `ctx.dom.query/queryAll/click/text/attr/wait`（§4.2，返回 handle/值；域外 `out-of-scope`）。
  - `ctx.video()`：`ctl = await ctx.video()`；`ctl.found, currentTime, duration, paused, ended`；`ctl.play/pause/seek(delta)/on(event, cb)/refresh()`；`on` 支持 `play|pause|ended`；事件回调异常记调试事件不吞；域外 `out-of-scope`；无页面 `page-not-ready`。
  - `ctx.navigate(url)`：仅 http/https，目标 host 必须在 player 声明域，否则 `out-of-scope`；成功由原生在主线程加载（push 历史、整页导航 epoch++）；导航前退出 custom 全屏；返回 Promise。
  - `ctx.episodes.set(list)` / `ctx.qualities.set(list,currentIndex)`：校验同 §6.1；仅声明域内生效；推送后更新抽屉；返回 true。
  - `ctx.storage.get(key)/set(key,value)`：player 命名空间，key 非空≤128 无 CRLF，值任意可 JSON 序列化；配额合并 1MB/16MB；原子写。
  - `ctx.log(...args)`：拼成单条（string 原样；其他 JSON.stringify，失败 String），≤2000 字符；写入 DebugLogStore ring 200。

### 6.2 Catalog（入口 `catalog.js`，命名导出）

- 导出约定：`export async function <method>(ctx, params)`（如 `export async function channels(ctx, params)`），返回 Promise/`{items:[...]}` 或抛出异常；仅 `entrypoints.catalog.methods` 声明的方法可被 provider 调用；调用参数 `params` 为 manifest 的 `provider.params`（JSON 对象）。不再有全局 `__tvCatalogPlugin` 对象。
- 无页面上下文：不提供 dom/video/navigate/episodes/qualities；`ctx.env = {mode:'catalog', plugin:{id,version}, entry:'catalog', group:{id,name,category}, method, params}`；没有 pageUrl/host/channel；**不能访问 Page Agent**。
- Catalog ctx：
  - `ctx.http.request(url, opts)`：§6.3；Cookie 仅当目标 host 命中 catalog 声明域时附带 CookieManager 中该域 Cookie（无页面 Cookie 注入机制，仍用 WebView CookieManager 持久化）。
  - `ctx.storage.get/set`：catalog 命名空间（`storage-catalog.json`，配额合并 1MB/总量 16MB）。
  - `ctx.log(...)`：同 player，调试事件 runtime=catalog。
- 返回值：必须为对象 `{items:[{name,url,loginUrl?,autoNextSelector?,site?}]}`；**校验规则**：items 数组 ≤500；每项 name 非空≤120；url 仅 http/https 且 ≤2048；loginUrl 可空/http(s)；autoNextSelector ≤256 且通过选择器字符白名单；site 可空≤64；任意一项非法 → 整次调用失败 `invalid-item/invalid-list`（不更新缓存）；重复 URL 归一化去重；总返回 JSON ≤2MB。成功返回 items（宿主补全 category=组 category，pluginId 由宿主绑定，不信任返回中的 pluginId/category）。
- 超时 15s（可因常量调整）；单飞 + 缓存（§7）。

### 6.3 `ctx.http.request`（player/catalog 共用）

- 参数 `opts`：`{method?='GET', headers?={}, body?='', timeout?=15000}`；method 白名单 `GET/HEAD/POST/PUT/DELETE/PATCH`；headers 对象 ≤64 项，key≤128/value≤8192，禁止 CRLF；黑名单 `host,content-length,connection,upgrade,transfer-encoding,cookie`（`cookie` 由原生按域规则注入）；timeout 1000..60000（默认 15000）。
- 行为：GET/HEAD 经 HttpFetcher（SSRF 公网校验/每跳重定向校验/gzip/IDN/跨 host 重定向剥离 Cookie/Authorization）；HEAD 返回真实状态与空 body；非 GET 经 HttpURLConnection（不自动跟随重定向、状态 200..399 视为 ok，其他 ok=false + error `HTTP <status>`；请求体上限 4MB、响应上限 8MB；校验目标公网地址与 http/https）；Cookie 仅当目标 host 匹配当前上下文声明域（player 或 catalog 各自声明域）时由原生从 CookieManager 生成并加上（不允许插件自设 Cookie 头）；响应 `{ok:boolean,status:number,body:string,error:string,text():Promise<string>,json():Promise<any>}`；json 解析失败 reject（code `invalid-json`）。
- 限流：全局并发 ≤4；每插件 30 次/分钟（HTTP 层排队/拒绝 `rate-limited`）；请求不记录 Cookie/Authorization/请求体/响应体到调试日志（只记录脱敏 URL、方法、状态、耗时、大小）。
- 重定向跨 host 不转发敏感头；不返回响应头给插件（设计决定，降低泄漏面；如需可后续 Phase 2）。

### 6.4 工具/能力调用与回退

- 能力调用由原生宿主对 `JSContext` 发起，参数通过宿主函数/直接 JS 调用（不允许字符串拼接注入）；结果按 `capabilities` 声明校验；未声明不调用；声明未实现/超时/异常/`not-declared`/`not-implemented` 记录调试事件并回退默认（默认失败也记录 `default-failed`）。
- 页面域门控：`dom/video/episodes.set/qualities.set` 仅当 `location.host` 命中 player 声明域；域外返回 `out-of-scope` 而**不销毁** player context/脚本，`onPageLoaded` 照常触发，回到声明域恢复；`navigate` 目标必须在声明域；`ctx.http.request` Cookie 仅在声明域附带（域外请求仍可匿名发起，受 SSRF/限流）。
- 声明/实现一致性自检：模块加载后对比 `plugin.json` capabilities 与 player 模块命名导出函数（catalog 同理 methods 与 catalog 模块导出），记录 `declared-not-implemented` / `implemented-not-declared` 调试事件（MVP 调试要求）。

## 7. 动态频道（`groups[].provider` + Catalog）

### 7.1 模型与菜单合并

- 每个 `groups[]` 项就是一个二级页签（不再区分“静态频道顶层数组”与“动态频道顶层数组”）：`groupKey = pluginId + ":" + group.id`，稳定用于菜单/缓存/焦点/调试；一级分类页签来自所有插件的 `categories[]`（按 tag 聚合，显示名可加插件名前缀避免同名冲突；无 category 的分组归 `default`）。
- 静态分组：`channels[]` 直接成为该页签的频道列表；动态分组：`provider` 调 catalog 方法后把结果写入缓存，缓存项成为该页签的频道列表。**两类的分组结构、菜单结构、打开频道流程完全一致**，区别只在数据来源（清单 vs 缓存刷新）。
- 菜单对象统一为：`{tag: groupKey, groupKey, name: group.name, category, pluginId, pluginName, groupId: group.id, dynamic:boolean, ttlSec?, refreshOnOpen?, fetchedAt?, stale?, error?, vods:[{name,url,loginUrl?,autoNextSelector?,site?}]}`；静态分组 `dynamic:false`、`fetchedAt` 可空；动态分组无缓存时 `vods:[]`、`fetchedAt:0`、`stale:true`。
  `GET /browser/menu` 返回 `{code:0, categories:[{tag,name}], data:[分组...], updatedAt}`；动态分组刷新后由 CatalogManager 更新缓存并在下一次菜单读取/推送中体现（Web 刷新接口直接返回新 items；TV 直接调用本进程 CatalogManager 回调）。

### 7.2 缓存、刷新与调用

- 缓存文件 `filesDir/browser/cache/<pluginId>/<groupId>.json`（groupId 即 `group.id`）（原子写）：`{version, pluginId, groupId, method, fetchedAt, ttlSec, items:[...]}`；缓存按插件版本/groupId 隔离；插件更新/卸载/禁用/清除数据时删除对应缓存。
- 读取：`GET /browser/menu` 输出上述分组结构（动态分组的 `vods` 为缓存项，`stale=true` 表示无缓存或已过期）；Web/TV 打开分组时判断：无缓存/过期（now-fetchedAt>ttlSec*1000）/`refreshOnOpen=true` → 触发刷新（Web 调接口，TV 直接调用 CatalogManager）。
- 刷新：
  - `CatalogManager.refresh(pluginId, groupId, {force?, reason})`；单飞：同 pluginId+groupId 并发调用复用同一进行中 Future；不同分组/插件并发 ≤2（全局 catalog 执行并发上限，避免低内存电视压力）；每次调用有代际 token，过期返回（晚到结果不覆盖新请求/已切走分组）。
  - 调用 catalog JSContext（懒创建），经 NativeHostBridge 执行 `method(ctx, params)`；超时 15s；成功校验 items 后写入缓存并更新内存快照，失败：**保留旧缓存**（stale）并记录 `lastError`（错误码/消息摘要），返回 `{code:'error', msg, stale:true, items:旧items}`；无旧缓存则空列表+错误可重试。
  - 手动刷新：Web 提供分组刷新按钮（force）；TV 抽屉打开动态分组时若 stale/refreshOnOpen/无缓存自动刷新，加载中显示「正在刷新…」占位行（不可选/不影响按键导航），完成后重建抽屉并尽量保持焦点；失败保留旧列表并在顶部/状态行提示，不阻塞切台。
  - TTL=0 表示始终过期；`refreshOnOpen=false` 时仅在无缓存或手动刷新时拉取（过期仍可用旧缓存直到手动刷新）；`ttlSec` 默认 300。
- HTTP 接口：`POST /browser/catalog/refresh {pluginId, groupId, force?}`（form）：成功 `{code:'ok', groupId, items:[{name,url,...}], fetchedAt, stale:false}`；失败 `{code:'error', msg, stale:true|false, items?:旧}`（HTTP 200 JSON，逻辑错误用 code）；`GET /browser/menu` 包含动态分组状态/缓存；`GET /browser/catalog/status?pluginId=&groupId=`（可选，返回 fetching/stale/lastError）；Web 请求超时 ≥30s（后端 15s 调用 + 排队）。
- TV 抽屉：分类页签/分组页签两级；若分组是动态且需要刷新，抽屉内显示加载态，异步完成后 `rebuildDrawerPreserveSelection()` 保持当前分组/焦点；切走分组/关闭抽屉后旧请求结果只更新缓存不改变当前选中的分组；抽屉打开时刷新在后台线程/宿主线程执行，不阻塞 UI 按键。
- 动态频道与搜索：Web 搜索范围=已加载（含静态+缓存动态）频道；搜索到未加载的动态分组可在该分组页签内点击刷新；不自动为搜索调用所有 catalog（防止大量网络请求）。Web 分组页签选中时触发刷新逻辑与 TV 相同。
- 失败/空态：动态分组加载失败显示错误文案+重试按钮（Web）/TV 抽屉提示行；空列表提示「该分组暂无频道」；不删除其他分组缓存。

## 8. 调试、源码定位与验收

- QuickJS 直接编译插件源码文件（`player.js`/`catalog.js`），异常栈天然为 `文件名:行:列`；不再存在 srcdoc/sourceURL 偏移换算。源文件内容与运行所用完全一致；加载时对原始脚本字节计算 SHA-256，写入每个调试事件 `scriptSha256`；更新后事件绑定旧 sha，源码接口返回当前 sha 并给出 `matches:false` 提示「源码已变化，行号可能失效」。
- 统一诊断事件（整合 `docs/browser-plugin-debug-plan.md`）：`{seq,time,level,source,pluginId,version,entrypoint:'player'|'catalog',scriptSha256,method,cap,tool,phase,event,code,message,stack,pluginFrames,callSiteFrames,lastCallSite,durationMs,env 脱敏信息,detail}`；不吞错（Promise rejection、定时器回调、getter 异常、Page Agent/video 事件回调、默认回退异常、宿主桥异常）；同步死循环只能报最后调用点/无栈。
- 生命周期事件：install/compat/inject(context-created)/load(parse/run error)/plugin-object-present|missing/ready/onPageLoaded/pickVideo/page navigation/iframe→page-agent ready/failed；不兼容（apiVersion !=2 或 minKernel>KERNEL_VERSION）不创建/不加载 player.js，但仍显示静态频道并走内核默认，事件 `compat-incompatible` 明确；catalog 兼容性失败则动态分组显示错误。
- 调试接口与页面：`DebugLogStore` 进程单例（环形 1000 + 关键事件独立保留 + 每插件限速/折叠）；`GET /browser/debug?since=&pluginId=&entry=&level=&limit=` 增量（`truncated`），`active` 包含 url/channel/pluginId/entrypoint/version/scriptSha256/contextState/ready/lastError/capStats/fallbackStats；`GET /browser/debug/source?pluginId=&entry=player|catalog` 仅读固定脚本文件（id 正则+路径白名单，no-store/nosniff）；Web 插件管理「调试」页（文本安全渲染，禁 v-html；源码行高亮、栈帧跳行、过滤、复制/导出诊断包、1–2s 增量轮询）；URL 脱敏（去 userinfo/query/fragment），不记录 Cookie/Authorization/请求响应体；日志含控制字符清洗与长度上限。
- 调试页覆盖「声明未实现/实现未声明」、回退原因（no-context/incompatible/not-declared/not-implemented/not-ready/timeout/plugin-error/navigation-interrupted/default-failed）、Page Agent 注入失败/CSP/页面加载失败/渲染进程崩溃等。

## 9. 安全边界与残余风险

- **插件代码不在 WebView 中**：QuickJS 无 `parent`、无 `document`、无 `addJavascriptInterface`；插件脚本不能直接触碰 WebView/原生对象；所有能力经宿主函数白名单。QuickJS 禁用 `os/std`、模块加载、`fetch/XMLHttpRequest`、WebAssembly、Worker/Atomics。
- **无 frame 身份伪造**：宿主按 JSContext 绑定 pluginId/entrypoint，不做“自报 id”信任；调用/存储/日志按 context 归属；上下文间对象不互通。
- **共享 VM 残余风险（如实声明）**：单 JSRuntime 共享内存堆，无法对单个插件严格内存隔离；恶意/异常插件大量分配可能影响其他插件（全局 64MB 限额 + 溢出时重启 runtime，所有上下文重新加载；单次调用 CPU 中断防止永久阻塞）；插件同步长任务会占用宿主线程导致其他插件调用排队（每调用 deadline 中断后销毁该 context；文档提示避免同步大循环）；无独立进程/进程级隔离。
- **Page Agent 主世界残余风险**：Page Agent 注入主页面，主页面脚本可观察/伪造 DOM/video 事件与结果；Page Agent 只操作页面自身 DOM/video，不含网络/存储/调试原生桥；原生校验 callId/epoch/形状/大小；伪造只影响当前页面/插件逻辑数据；插件需容错。平台若提供 isolated world 可后续加强（AndroidX WebView 特性探测）。
- **网络**：HttpFetcher 仍存在 DNS rebinding 残余；重定向仅转发已剥离敏感头后的 headers；Cookie 仅声明域；catalog Cookie 来自 CookieManager 同样按声明域；SSRF 公网校验（含 CGNAT/IPv6 ULA）；限流全局并发 4/每插件 30 次/分钟；请求/响应日志脱敏。
- **存储/安装**：zip slip/symlink/路径穿越拒绝（按现有校验实现并补充 symlink 拒绝）；脚本哈希仅用于调试一致性，不做签名校验（未签名插件与现有模型一致，风险自担）；`plugins.json`/缓存原子写+启动恢复。
- **源码接口**：局域网无鉴权（与现有 Web 面板模型一致），只暴露已安装插件脚本文件，不提供任意文件读取。

## 10. 实施拆分与验证阶段（待确认后才执行）

- **Phase 0 技术验证（必须先做）**：
  - 选定 QuickJS 绑定/依赖并锁定版本：优先成熟 Android AAR/绑定；否则 vendored QuickJS-NG + CMake/NDK。**CI 当前无 NDK**，若需自编译则在 `.github/workflows/android-build.yml` 增加 NDK/CMake；ABI 覆盖：TCL 电视 `armeabi-v7a` 必过、`arm64-v8a` 与 BlueStacks 模拟器 ABI 验证，APK 体积与 16KB page 对齐检查。
  - 真机（TCL Android 11 armeabi-v7a）验证：多 JSContext 隔离、Promise/async/await、timers、中断死循环（interrupt）、内存上限与 OOM 恢复、栈 `文件:行:列` 精度、context 销毁/重建、启动耗时/内存占用；不通过则选定备选绑定重新评估。
- **实施任务（后续写实现计划）**：
  1. `:quickjs` 原生模块 + `QuickJsRuntimeHost`（单 JSRuntime/单线程/多 JSContext/内存/中断/重建/定时器/host bridge Promise）。
  2. PluginStore 升级（QuickJS manifest v2 校验、player/catalog 脚本下载、zip/仓库/本地安装、脚本 SHA-256、动态缓存清理、storage 分文件、菜单合并 groupKey/dynamic）。
  3. NativeHostBridge 全量 ctx API（http/dom/video/navigate/episodes/qualities/storage/log）与 PageAgent（注入/命令/事件/默认播放控制/全屏/连播/导航 epoch），BrowserActivity 移除 iframe/BOOTSTRAP/KERNEL 注入，改为 QuickJS 会话。
  4. CatalogManager + 缓存/单飞/TTL/刷新接口 + Web/TV 动态二级页签加载态。
  5. Web 管理/频道页（插件管理保持现状 + 动态分组刷新 + 调试页）与电视抽屉两级页签（已有静态基础，接动态分组）。
  6. 调试：DebugLogStore/接口/源码接口/Web 调试页 + 声明-实现自检、回退日志、栈定位。
  7. Demo 插件（player/catalog 分离示例）+ `docs/browser-plugin-docs.md` 重写（QuickJS Player/Catalog SDK、全部 API/字段/错误码/示例）+ 旧 iframe 文档标记废弃。
- **验收测试矩阵**：QuickJS 隔离与死循环中断；player 打开频道自动全屏/播放控制/选集/清晰度；无页面时 catalog 刷新动态分组；缓存/TTL/失败保留旧数据/切台竞态；调试栈定位到真实行号、源哈希变更提示、回退原因；安装/更新/回滚/zip 安全/ABI；内存/低内存设备稳定性；无旧 iframe 残留（grep `BOOTSTRAP_JS`/`KERNEL_RUNTIME_JS`/`__tvBrowserPlugin`/srcdoc 注入均移除）。

## 11. 待确认（文档中的设计决定，需你拍板后实施）

1. **共享 VM 的具体隔离**：一个 JSRuntime + 每插件入口独立 JSContext（本文方案，既满足“共用同一个 VM”又隔离全局）；是否接受？若不接受（所有插件同一 global），安全隔离会显著下降，不建议。
2. **模块导出约定 + `groups` 统一模型**：入口为单文件 ES Module，能力/方法用命名导出（不再有 globalThis 插件对象、不再有 `import`）；`plugin.json` 用 `categories[] + groups[]`（每 group 静态 `channels` 或动态 `provider` 二选一），取消顶层 `channels`/`dynamicChannels` 两个数组；`apiVersion` 升为 2、旧插件全部不兼容重写。是否确认？
3. **QuickJS 依赖与 CI**：接受 Phase 0 可能需要在 CI 加 NDK/CMake 自编译 QuickJS；若只接受预编译 AAR 而当时库不满足 Android 5+/ABI 则需重新选型。
4. **动态频道刷新参数默认值**：ttlSec 默认 300、refreshOnOpen 默认 true、catalog 方法超时 15s、结果 ≤500 条、并发 ≤2；如你要更短/更长可调整。
5. **调试页范围**：MVP 做进程内调试日志+源码接口+Web 调试页；catalog/player 全部覆盖；无需电视端 HUD（Phase 2）。
