# 网页视频插件体系整体设计（QuickJS-NG 全新设计）

> 状态：设计定稿，已获用户确认并开始按本设计实施（不再保留旧 iframe 插件）。
> 运行时引擎已锁定 **QuickJS-NG**（https://github.com/quickjs-ng/quickjs）。本文后文“QuickJS”均指 QuickJS-NG；具体上游 tag/commit 与 Android 构建方式在 Phase 0 验证记录中锁定。
>
> 本方案从零重写，不兼容旧 iframe/旧插件/旧字段；旧设计仅保留核心目的：
> 手机 Web 管理插件与频道、点击频道电视打开网页自动全屏播放、MENU 抽屉切台/选集/清晰度、插件控制播放与页面自动化、动态频道、调试能定位到插件代码行。

## 1. 目标

- 程序（内核）只做**插件容器**：安装/仓库/更新/启停/隔离/运行时/页面桥/播放器壳/按键/调试。
- 所有频道、分类、分组、播放控制、动态列表都来自插件；程序不内置频道数据、不内置官方仓库。
- 插件 JS **全部在 QuickJS 执行**（player 与 catalog 两个脚本均由 QuickJS 加载），不再把插件源码注入 WebView/iframe。
- 一套插件包可以同时提供：
  - 单一插件入口（`plugin.json.script`，默认 `plugin.js`，可为包内相对路径）同一个 ES Module 同时导出 **Player 能力**（页面适配：播放/暂停/选集/清晰度/全屏/自动化）与 **Catalog 方法**（目录/动态频道拉取，可在未打开任何网页时后台执行）——不再分 player.js / catalog.js 两个文件；可 import 包内其它模块及 `remoteModules` 声明的 https CDN 模块。
- 动态频道：每个二级分组可声明为静态 `channels` 或动态 `provider`；点开二级分组时按 TTL/refreshOnOpen 自动刷新，失败保留旧缓存。
- 调试：插件出错时可定位到包内任意模块 `相对路径:行:列`（如 `src/plugin.js:12:5`）或远程模块 URL `行:列`、错误码、回退原因和调用点。
- 不实现：旧 iframe 插件、`window.__tvBrowserPlugin` 注入、旧 manifest 字段、内置频道种子、官方仓库、migrations。

## 2. 总体架构

```
手机 Web（插件管理 / 频道 / 调试）
        │ HTTP
        ▼
BrowserRequestProcesser ── PluginStore（仓库/安装/菜单/缓存）
        │                └─ CatalogManager（动态分组刷新/缓存）
        │                └─ DebugLogStore（进程级调试事件）
        ▼
BrowserActivity（WebView 真实视频页面 + 抽屉/按键）
        │                         │
        │ evaluateJavascript       │ 同进程调用
        ▼                         ▼
   Page Agent（可信页面桥）   QuickJsRuntimeHost（单线程 / 单 JSRuntime）
   - DOM / video 操作          ├─ JSContext：按插件一个（懒加载，player/catalog 模式共用）
   - video/路由事件            ├─ 同一个插件 JSContext + 同一
   -                         │  ctx（页面/目录调用共用同一套工具）
   - 默认播放/全屏/连播         ├─ NativeHostBridge：ctx.* 宿主函数
                               └─ 定时器 / 超时中断 / 内存上限 / 重建
```

### 2.1 组件职责

- **QuickJsRuntimeHost（进程单例）**：唯一 JSRuntime、唯一宿主线程 `quickjs-host`、JSContext 表、定时器、宿主函数、调用超时中断、内存上限/栈限制；OOM/崩溃后重建 runtime 并通知调用失败。
- **JSContext**：**每个插件一个 JSContext**（同一 `plugin.json.script` 加载一次，player 模式能力与 catalog 模式方法共用；不再按入口拆分）。不同插件 context 的 `global` 不互通；context 内只有 QuickJS 标准能力 + 少量全局 polyfill；每次调用传入带独立 `ctx.env` 快照的 ctx facade（与插件 context 共享同一工具集与插件存储；实现上不同调用的 ctx 对象身份不同，以隔离并发 env）。
- **NativeHostBridge**：按 context 绑定 `pluginId`（不信任插件自报身份）；每个插件 context 只创建一个**统一 `ctx`**（同一对象传给所有能力与目录方法），始终提供 `ctx.http/storage/log` + `ctx.dom/video/navigate/episodes/qualities` 全套工具；页面类工具是否可用由**当前页面会话状态/声明域**在调用时判定（无页面/未打开当前插件页面或 Page Agent 未就绪 → `page-not-ready`；页面域名不在声明域 → `out-of-scope`），而不是按 player/catalog 模式删掉 API。异步操作在 Java 线程执行，完成后回 QuickJS 宿主线程 resolve。
- **Page Agent**：只注入 BrowserActivity 当前 WebView 主页面，**不含插件代码**；提供受控 DOM/video/默认播放控制/全屏/事件上报；通过原生 `__tvNativePage` 回传结果/事件（原生校验 callId/epoch/大小/形状）。
- **PluginStore**：仓库清单、本地安装、插件文件、校验、原子更新、插件状态、合并菜单、动态缓存。
- **CatalogManager**：动态分组 `provider` 调用、TTL/单飞/并发/旧缓存/刷新接口、通知 Web/TV 更新。
- **DebugLogStore**：进程级日志环 + 生命周期/错误/回退事件，Web 调试接口读取。
- 所有重型执行都不在 UI/HTTP 线程；主线程只做 WebView、Intent、UI 操作。

## 3. QuickJS 运行时

### 3.1 单 VM 共享模型

- **一个 JSRuntime（用户所说“共用同一个 VM”）**；每个插件创建独立 **JSContext**（一个脚本、一个 context，同时服务 player/catalog 调用）。
- Context 隔离：全局对象互不相通，不能跨 context 访问对象；每个 context 绑定独立 `ctx` 与宿主调用表。
- **调用环境快照（防并发交错覆盖）**：`ctx.env` 中调用相关字段（`mode`/`method`/`params`/`group`）在每次宿主发起调用或事件回调**创建时固定**为该次调用的只读快照；页面实时字段 `pageUrl`/`prevUrl`/`host`/`channelKey` 由宿主 getter 实时反映当前同插件页面；`channel` 为调用创建时快照（当前实现）（`ctx.env` 为每次调用独立 facade 或 getter 对象，不共享可变 `params`）。同一插件两个动态分组并发刷新时各自拿到自己的 `params`，视频/定时器事件回调拿到自己创建时的快照；`ctx.dom/video/navigate` 等工具在调用执行时按当前页面状态校验。
- 生命周期：
  - 插件 context：按插件懒创建（首次打开该插件频道或后台刷新其动态分组时）；之后页面能力调用、事件回调与目录方法**共用同一 context、同一模块实例与同一工具集**（每次调用独立 `ctx.env` 快照 facade）；按 LRU 回收（当前实现最多 8 个 context，创建新 context 时淘汰最久未用且无进行中调用、非当前页面插件者；闲置 5 分钟定时回收尚未实现；**附有页面的 context 不参与 LRU 回收**，切台/退出页面后才允许回收；重新调用时按需重建并重新加载模块）；插件更新/卸载/禁用/清除数据时销毁。
  - **时序与重建**：context 创建含远程模块预取（最坏 60s），页面可能更早就绪：页面就绪时 context 未就绪 → 记录调试事件，`onPageLoaded`/`pickVideo` 入队（绑定 pageEpoch），context 就绪后补发（若期间已整页导航/切台则丢弃旧 pageEpoch 任务）；任何原因（LRU 以外、OOM 重启、`runtime-restarted`、插件更新后重建）重建仍附着页面的 context 后，必须对当前页面重放 `onPageLoaded`（文档要求 `onPageLoaded` 幂等）；两条路径都记调试事件。
  - 页面会话：整页导航由原生递增 pageEpoch，不换 context；SPA 路由变化只更新 `ctx.env`，不递增 pageEpoch；切台若仍是同一插件保留 context（页面级状态由 onPageLoaded 重置），换插件销毁旧 context 新建；`onPageLoaded`/播放控制等仅在 BrowserActivity 当前页面存在时调用。
  - 目录方法（catalog）调用：任意时刻可调用（不依赖 BrowserActivity 是否打开）。同一插件页面打开时，目录方法可通过同一 `ctx` 使用 `ctx.env`/`ctx.dom`/`ctx.video` 查看当前页面内容后再决定返回的频道；没有页面或当前页面不属于该插件/Page Agent 未就绪时，页面类工具统一 reject `page-not-ready`（`ctx.env` 页面字段为空），目录方法应回退到 `ctx.http.request` 等纯网络/存储路径。目录方法与页面事件/能力在 `quickjs-host` 串行执行但允许通过 `await` 交错：不要依赖跨调用的模块级可变状态；`ctx.env` 是实时对象，异步等待后可能已变化，需要快照时请在函数开头复制。
- 共享资源风险：所有 context 共享 JSRuntime 堆（全局 64MB 上限）与宿主线程；单个插件死循环由 interrupt 中断并销毁该 context（但见 §3.2 的 RegExp/原生长调用限制与 watchdog 兜底）；全局 OOM/致命错误则重启整个 JSRuntime，所有 context 失效重建（调用返回 `runtime-restarted`，UI 状态保留并显示恢复提示）。不能对单个插件做严格内存隔离（残余风险，如实声明）。
- 无 `window/document/fetch/XMLHttpRequest/WebSocket/localStorage/Worker/Atomics/WebAssembly/require/process`；QuickJS std/os 模块不暴露。

### 3.2 线程与事件循环

- `quickjs-host` 单线程串行执行 JS 任务与 Promise 微任务；所有 `ctx.*` 都是宿主函数返回 Promise。
- JS 同步调用有截止时间（interrupt handler）：能力默认 5s（`onPageLoaded` 10s、`setQuality` 10s）；catalog 方法 15s；CPU 连续同步执行超过 1s 也触发 `execution-timeout` 并销毁该 context，避免死循环拖死全部插件。
- **同步中断限制与 watchdog（Phase 0 验证）**（实现状态：当前按调用 timeout 设置 interrupt 截止时间并产出 `execution-timeout`，但 watchdog 重建 runtime、CPU 连续 1s 独立预算、命中后销毁 context 尚未实现，列为残余风险）：QuickJS-NG 的 interrupt handler 只在主解释循环轮询，`libregexp` 的灾难性回溯正则、或其它原生长循环可能不响应中断，`quickjs-host` 可能永久挂死。要求：① Phase 0 验证 QuickJS-NG 的 ReDoS 是否可被 interrupt；② 若不可中断，则在 vendored QuickJS-NG 构建中给 `libregexp` 主循环打 interrupt 轮询补丁；③ 始终提供独立 watchdog 线程，监测 `quickjs-host` 任务停滞超过硬上限（如 10s，可配置）→ 将 runtime 标记毒化并**整体重建 JSRuntime**（旧线程可能无法强杀：标记遗弃并计数，不等待退出；达到上限则提示重启应用；所有在途调用返回 `runtime-restarted`，后续调用使用新 runtime 重新创建 context；UI 状态保留）；④ 该风险如实写入 §11。
- **实现红线**：UI 线程与 `quickjs-host` 禁止互相同步等待（所有桥调用异步；`evaluateJavascript`/WebView 操作必须 hop 到 UI 线程，避免双向 join 死锁）；`NativeHostBridge` 禁止跨 context 缓存或传递 `JSValue`（跨 context 使用 JSValue 属未定义行为/崩溃），只传 JSON 字符串或原生类型。
- 宿主 I/O（http、dom、video、storage）在独立执行器/主线程运行，不在 QuickJS 线程阻塞；调用总超时（含 await）从宿主发起时计时，超时 reject + 记录调试事件。
- 异步完成后回 `quickjs-host` resolve；context 已销毁/epoch 变化/调用已超时则丢弃并记事件。
- 定时器：`setTimeout/clearTimeout/setInterval/clearInterval` 由宿主定时器队列驱动；每个 context ≤32 个定时器、最小间隔 10ms；context 销毁清理全部定时器。

### 3.3 全局环境（Bootstrap 注入）

- QuickJS-NG 插件兼容基线：ES2020（Promise、async/await、JSON、Map/Set、Proxy、Symbol、BigInt、Date、Math、RegExp）、TextEncoder/TextDecoder、URL/URLSearchParams、atob/btoa、queueMicrotask（缺少则宿主补 polyfill）。QuickJS-NG 当前版本可能支持更新语法，但插件文档以 ES2020 为最低兼容基线，插件不得依赖 ES2020 之外的语法/内置对象。
- 宿主提供：`setTimeout/clearTimeout/setInterval/clearInterval`、`console.log/warn/error`（转 DebugLogStore，标记 ctx 调用模式/插件）。
- 无 DOM/BOM；插件只能使用统一 `ctx` 对象和标准 JS。
- **实现锁定**：采用 QuickJS-NG；Phase 0 记录实际使用的上游 tag/commit 与构建方式（预编译 AAR 或 vendored + NDK/CMake），并按其实际 API 实现（模块加载器使用 `JS_SetModuleLoaderFunc2` 等 QuickJS-NG API）。
- **URL 规范化算法（远程模块统一使用）**：小写 scheme/host、去默认端口（https 443）、空路径→`/`、合并 `..`/`.` 段、保留 query（去空 query `?`）、去 fragment、IDN 转 ASCII（punycode）、不接受 userinfo；dispatch/environment 校验、remoteModules 声明匹配、重定向最终 URL 校验、缓存键 `sha256(normalizedUrl)` 共用同一函数。
- **多文件 ES Module + 远程 CDN 模块**：入口脚本按 ES Module 编译（`JS_EVAL_TYPE_MODULE`）。每个 JSContext 绑定插件包根目录 + 已声明的远程模块表，使用 QuickJS 模块加载器（`JS_SetModuleLoaderFunc2` 归一化 + loader）解析 `import`/`export ... from`/动态 `import()`：
  - **本地模块**：只允许**相对路径说明符**（`./`、`../`），相对当前本地模块解析并规范化；规范化后必须在插件根目录内（越界 → `import-path-invalid`）；禁止绝对路径、裸模块名、`..` 逃逸、symlink；后缀 `.js`/`.mjs`。模块名为 `plugin://<id>@<version>/<包内相对路径>`。
  - **远程模块**：`plugin.json.remoteModules[]` 显式声明 `{url, sha256?}`（仅 `https://` 绝对 URL、路径 `.js`/`.mjs`、无凭据/无 fragment、≤2048 字符、规范化去重、≤50 个）；只有被声明的远程 URL 才可被 `import`，否则 `import-not-declared`（**不能 import 任意 CDN 未声明文件**）。
    - 本地模块可 `import` 远程 URL 字面量（如 `import {x} from "https://cdn.example.com/lib@1.2.0/mod.js"`）；远程模块内部的相对 `./`/`../` import 解析为其**远程 URL 相对路径**（解析后仍必须在 remoteModules 声明中，否则 `import-not-declared`）；远程模块**不能** import `plugin://` 本地模块（远程模块自包含）；禁止裸模块名。
    - QuickJS loader 回调是**同步**的，不能在其中发网络请求：在创建/加载 context 前，宿主先**异步预取**该插件声明的全部 `remoteModules`（独立线程池、单模块超时 15s、总超时 60s、单模块 ≤2MB、远程总量 ≤10MB；当前实现为独立线程串行预取，并发 ≤4 尚未实现）到内存 map + 磁盘缓存并验证（见 §9.1）；loader 只从预取结果同步读取并编译。预取失败但存在有效旧缓存时使用旧缓存并记 `remote-cache-stale-used` 警告；无可用缓存则 context 加载失败 `import-network-failed`/`import-timeout`。
    - 远程拉取规则：仅 HTTPS；不发送 Cookie/Authorization/任何插件提供的请求头（只带默认 UA `TVRemoteIME`）；每跳重定向仅允许 https 且目标为公网地址（复用 SSRF 校验），**重定向后的最终 URL 必须等于某个已声明 remoteModules 的规范化 URL**，否则 `import-redirect-invalid`；若声明了 `sha256` 则必须与下载字节的 SHA-256 完全一致（大小写不敏感 hex，`import-integrity-failed` 时不覆盖旧缓存）；未声明 sha 时记录实际 sha 用于调试/缓存一致性；响应非 2xx 视为失败。
    - 模块名/栈帧：远程模块以**完整 URL** 作为文件名（如 `https://cdn.example.com/lib@1.2.0/mod.js:12:5`），调试事件附该 URL 与实际 sha256；动态 `import()` 只能指向已声明且已预取的 URL。
  - 只提供插件包内的 `.js`/`.mjs` 与声明的远程模块；无 Node/Browser 内置模块、无 `fetch`/DOM/文件；`assets/` 不作为模块代码（仅静态数据保留，本期不提供读取 API）。
  - 模块按 JSContext 独立缓存；循环依赖由 ES Module 标准语义处理；模块顶层代码每个 context 执行一次；本期禁止 top-level await（统一在 async 能力/方法内部使用 await）。远程模块磁盘缓存为插件级共享（§9.1），loader 读取同一份已校验缓存。
  - 拦截加载错误并映射：文件不存在 `import-not-found`、路径越界/非法 `import-path-invalid`、未声明远程 URL `import-not-declared`、预取网络失败/超时 `import-network-failed`/`import-timeout`、sha/大小不符 `import-integrity-failed`、远程重定向非法 `import-redirect-invalid`、模块数超限 `too-many-modules`、单模块超限 `module-too-large`、总大小超限 `modules-too-large`、解析/运行错误 `module-parse-error`/`module-load-error`（带模块名与行列）。模块名/栈帧：本地 `plugin://<id>@<version>/<包内相对路径>:行:列`，远程为 URL:行:列。
  - 每个 context 的模块缓存与模块计数独立；QuickJS-NG 加载器必须在 Phase 0 真机验证（本地静态/动态 import、循环依赖、缺失模块、远程预取 + 同步 loader 读取、远程相对 import、离线缓存、sha 不匹配、动态 import、Promise 与 job 队列）。

### 3.4 限额与错误码

- 调用大小：宿主→插件参数 JSON ≤2MB；请求响应 ≤8MB；catalog 返回 ≤2MB / ≤500 项。
- 存储：单插件 player + catalog 合并 ≤1MB；全部插件 ≤16MB。
- 单条日志 ≤2000 字符，环形 200 条/context。
- **超时语义统一**：能力调用（player 能力、onPageLoaded 等）超时 = **回退内核默认 + 记 `capability-timeout` 调试事件（不 reject）**；`ctx.*` 工具调用（http/dom/video/wait/storage 等）超时 = **reject**（带对应错误码）；catalog 方法超时 = 失败保留旧缓存并记 `capability-timeout`。
- 模块限额：本地模块 ≤100 个、单模块 ≤2MB、本地 JS 总量 ≤10MB；远程模块 ≤50 个、单模块 ≤2MB、远程总大小 ≤10MB；单 context 模块合计 ≤150；远程模块磁盘缓存每插件 ≤20MB（超限按 LRU 淘汰）；远程预取并发 ≤4、单模块超时 15s、总超时 60s；`remoteCacheTtlSec` 默认 86400、范围 0..2592000（**0=每次 context 创建都全量重新下载，不走缓存**；不做 304/条件请求）。
- 统一 `Error.code`：
  **唯一权威错误码表**（调试事件、工具 Error.code、接口 code 都引用此表）：
  `invalid-args, invalid-selector, invalid-handle, stale-handle, not-found, click-failed, invalid-attr, too-many-waits, out-of-scope, page-not-ready, navigation-interrupted, invalid-url, rate-limited, invalid-key, storage-limit, storage-total-limit, unknown-op, storage-error, invalid-list, too-many-episodes, too-many-qualities, invalid-item, invalid-name, invalid-field, plugin-error, not-declared, not-implemented, declared-not-implemented, implemented-not-declared, plugin-not-loaded, capability-timeout, execution-timeout, context-destroyed, runtime-restarted, method-not-found, invalid-result, invalid-json, page-error, import-not-found, import-path-invalid, import-not-declared, import-network-failed, import-timeout, import-integrity-failed, import-redirect-invalid, too-many-modules, module-too-large, modules-too-large, module-parse-error, module-load-error, dynamic-import-failed, export-name-conflict, plugin-load-error, not-allowed-in-catalog`。
  **回退原因（debug 字段 `fallbackReason`）**为独立枚举，与错误码一一对应：`no-context→plugin-not-loaded`、`incompatible→plugin-not-loaded`、`not-declared→not-declared`、`not-implemented→not-implemented`、`not-ready→page-not-ready`、`timeout→capability-timeout`、`plugin-error→plugin-error`、`navigation-interrupted→navigation-interrupted`、`default-failed→default-failed（默认实现自身异常）`。

## 4. 页面桥（Page Agent）

### 4.1 注入与通信

- Page Agent 是固定可信脚本（不含插件代码），在 `onPageFinished` 注入；有 `window.__tvPageAgentVersion` 幂等守卫；页面跳转由原生重新注入。
- 原生→Page Agent：参数用 JSON 数据串传入（原生 `JSONObject.quote` 编码），绝不自拼选择器到 JS：
  `window.__tvPageAgent.call(callId, op, argsJson)`；Page Agent 完成后回调原生。
- Page Agent→原生：唯一 `JavascriptInterface` 对象 `__tvNativePage`：
  - `result(callId, ok, payloadJson)`
  - `event(eventJson)`（`videoEvent`、`routeChange`、`pageReady`、`fullscreenChange`、`error`）
  原生校验 callId 属于当前 page session、epoch 匹配、payload 形状/大小；过期/未知丢弃。
- Page Agent 不暴露 http/storage/log/debug 原生桥；页面脚本可观察/伪造 Page Agent 结果与事件（主世界限制），伪造只影响当前页面自身 DOM/video（页面本就能操作），作为残余风险声明（§9）。
- Page Agent → 原生事件限速/折叠：同一事件类型最小间隔 100ms，每秒最多 50 个事件；高频事件（如 routeChange/routeChange/videoEvent）按类型折叠计数并记 debug 事件 `event-throttled`；超过丢弃不阻塞。
- **epoch 命名统一**：`pageEpoch` = 页面会话代数（整页导航/主框架切换时递增，Page Agent/原生/调试事件统一使用该名称）；`ctxEpoch` = 插件 context 代数（context 创建/销毁/重建时递增）；两者独立，事件携带 `pageEpoch` 与 `ctxEpoch` 由原生校验匹配。
- **目录调用模式默认只读页面**：`catalog` 调用（groups[].provider 方法）可使用只读页面工具 `ctx.dom.query/queryAll/text/attr/wait` 与 `ctx.video()` 只读状态（`found/currentTime/duration/paused/ended`、`on`/`refresh`）；**写/有副作用工具** `ctx.navigate`、`ctx.dom.click`、`ctx.video().play/pause/seek`、`ctx.episodes.set`、`ctx.qualities.set` 默认拒绝 `not-allowed-in-catalog`。插件可在 `plugin.json.catalogEffects[]` 显式声明允许的副作用（取值 `navigate|click|videoControl|episodes|qualities`，≤5 项）才可用；未声明即拒绝并记调试事件。
- 无可用页面时（BrowserActivity 未打开、Page Agent 尚未就绪、或当前页面不属于该插件 context）：任何调用方的 `ctx.dom/video/navigate/episodes.set/qualities.set` 均立即 `page-not-ready`（目录方法也适用；插件可捕获后走 `ctx.http.request` 等）；有同一插件页面打开时目录方法同样可以使用这些页面工具。

> **页面弹窗（popup）扩展**：Page Agent 周期检测可见阻塞弹窗并上报 `popup` 事件。宿主处理优先级：① 插件声明 `onPopup` 能力 → 只调用 `onPopup(ctx, info)`，失败/ignore 不回退通用；② 未声明 `onPopup` 但声明 `popupCloseSelectors` → 只按该选择器列表关闭，失败不回退通用；③ 两者均未声明 → 宿主通用关闭（`popup.genericClose`）。弹窗处理后宿主可重试 `play`。该机制用于登录/会员/广告/提示遮罩等阻塞播放的场景，登录流程中由插件自行决定 ignore。

### 4.2 命令集

- 选择器：非空字符串 ≤256，禁止 `" ' \ < > \r \n`（数据通道传入）；错误 `invalid-selector`；句柄 `{__handle:"hN"}` 为不透明 token（存 selector+index，悬空重解析一次，失败 `stale-handle`）。
- `dom.query(sel)` → handle 或 null；`dom.queryAll(sel)` → handle[]；`dom.click(target)` → true（否则 `not-found/click-failed`）；`dom.text(target)` → string；`dom.attr(target,name)` → string|null（`name` 非空 ≤64，否则 `invalid-attr`）；`dom.wait(sel, timeoutMs)` → handle|null（默认 10s，上限 30s，**每 context 并发 ≤4**（超限 `too-many-waits`），轮询 250ms，超时返回 null 并记 debug `wait-timeout`）。
- `video`：
  - 主 video：`pickVideo(ctx)` 结果优先（selector 或 handle）；未声明/失败回退默认“面积最大的可见 video”。
  - `ctx.video()` 返回 ctl：`found, currentTime, duration, paused, ended, play(), pause(), seek(delta), on(event,cb), refresh()`；事件 `play|pause|ended`。
  - 无 video 时操作返回 false（不抛）；`get` 字段 `found:false`。
- 默认播放/全屏/连播（Page Agent + 原生可信内核，能力未声明/失败回退）：
  - `ok`：点击可见页面播放按钮（选择器表 `.bpx-player-ctrl-play,.txp_btn_play,.kui-play-icon-0,.vjs-big-play-button,.vjs-play-control,.txp-btn-play,.prism-play-btn,[aria-label=播放],[aria-label=暂停],[title=播放],[title=暂停]`，过滤含 fullscreen/全屏/next/下一/prev/上一）→ 否则 toggle 主 video。
  - `play/pause/togglePlay/seek(±10s 钳制)/next(下一集/下集/next episode 按钮文本，排除下一页)/prev(上一集)/playEpisode`；`next/prev` 不做 URL 数字递增；默认清晰度不做启发式。
  - 自动播放：每 1.5s 扫描 video 挂 play/canplay/ended/pause；非 MANUAL_PAUSE 抵抗暂停；ended 且 `autoNext`（来自 `/browser/open`，默认 true）时 5s 防抖调用 next。
  - 全屏：CSS 固定铺满优先（`[data-tvfs]` fixed 100vw/100vh、隐藏页面干扰层、`window.__tvFullscreen={try,request,exit,isFull}`；最多 12 次尝试、1.5s 间隔）→ 点击全屏按钮 → 原生真实触摸桥（授予 user activation）→ requestFullscreen 兜底；用户退出后 EXITED 不再自动全屏，显式 request 才重置。
- 页面事件：
  - video 事件：Page Agent 监听主 video 的 play/pause/ended，上报原生→转 QuickJS 回调。
  - 导航：原生 `onPageFinished` 与 Page Agent 的 `history.pushState/replaceState/popstate/hashchange`、`load` 事件；SPA 路由变化只更新 `ctx.env`（pageUrl/prevUrl），不改 epoch、不重载脚本；主框架整页导航由原生递增 pageEpoch，清空 handles/episodes/qualities/pickVideo 与在途调用（reject `navigation-interrupted`），重新注入 Page Agent，调用 `onPageLoaded`。
- 页面域门控（统一声明域，见 §5.1）：只有当前 `location.host` 命中插件声明域时 `dom/video/episodes.set/qualities.set` 生效，否则 `out-of-scope`；域外 `env.pageUrl/prevUrl` 脱敏为 `scheme://host/`；context 继续存活，回到声明域恢复；`navigate` 目标必须在声明域。
- `ctx.navigate(url)`：仅 http/https 且 URL host 在声明域；原生主线程 `webView.loadUrl`（push 历史、整页导航由原生处理）；域外 `out-of-scope`；导航前退出 custom 全屏。
- 错误页/渲染进程崩溃/SSL 错误/iframe（自定义全屏）事件：原生产生 `page-error` 调试事件；自定义全屏由页面 `onShowCustomView` 处理并上报状态。

## 5. 插件清单与数据模型

### 5.1 `plugin.json`

```json
{
  "id": "demo",
  "name": "Demo",
  "version": "2.0.0",
  "desc": "示例插件",
  "apiVersion": 2,
  "minKernel": 2,
  "minUserdataVersion": "",
  "script": "src/plugin.js",
  "capabilities": ["ok", "togglePlay", "fullscreen", "episodes", "playEpisode", "qualities", "setQuality", "onPageLoaded"],
  "methods": ["channels"],
  "domains": ["extra.example.com", "api.example.com"],
  "remoteModules": [
    { "url": "https://cdn.example.com/lib@1.2.0/mod.js", "sha256": "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef" }
  ],
  "remoteCacheTtlSec": 86400,
  "categories": [{ "tag": "live", "name": "直播" }],
  "groups": [
    {
      "id": "fixed",
      "name": "固定频道",
      "category": "live",
      "channels": [
        { "name": "固定频道", "url": "https://www.example.com/live", "loginUrl": "", "autoNextSelector": "", "site": "" }
      ]
    },
    {
      "id": "live-mobile",
      "name": "移动直播",
      "category": "live",
      "ttlSec": 300,
      "refreshOnOpen": true,
      "provider": { "method": "channels", "params": { "region": "cn" } }
    }
  ]
}
```

- 文件/入口：`script` 为**插件包内相对路径**，默认 `plugin.js`，允许子目录（如 `src/plugin.js`），必须为 `.js`/`.mjs`；禁止绝对路径、`..`、反斜杠、URL；规范化后必须在插件根目录内。**单一入口脚本同时导出 player 能力与 catalog 方法**（按 capability/method 名直接命名导出，二者共用模块命名空间、不能重名）；可 `import` 同包内其它相对路径模块及 `remoteModules` 声明的远程 https 模块（见 §3.3 / §6.1）。若插件既无 capabilities、methods 为空且所有分组均为静态 channels，可省略 `script`（纯静态插件）。
- 字段校验：
  - `id`: `^[a-z0-9][a-z0-9._-]{0,63}$`；`name` ≤80；`version` ≤32 语义化比较；`desc` ≤500。
  - `apiVersion`: 正整数（当前内核 `KERNEL_API_VERSION=2`）；`minKernel`: 0..1000 默认 0；`minUserdataVersion`: 可空 ≤32。兼容条件：`apiVersion == KERNEL_API_VERSION` 且 `minKernel <= KERNEL_VERSION`（当前 `KERNEL_VERSION=2`）。不兼容时不自动卸载：Web 标记“API 不兼容”，不创建/加载 JS context，静态 groups 菜单仍可展示并走内核默认能力；动态分组无缓存时为空并记录错误；能力/目录调用记 `incompatible`/`plugin-not-loaded`；兼容后自动恢复加载。
  - `capabilities`: 可选，player 能力白名单子集 `ok,play,pause,togglePlay,seek,next,prev,fullscreen,pickVideo,episodes,playEpisode,qualities,setQuality,onPageLoaded,onPopup`；声明了 capabilities 时 `script` 必填。
  - `methods`: 可选字符串数组 ≤20，每项 `[A-Za-z_][A-Za-z0-9_]{0,63}`；存在带 `provider` 的分组时必须非空且 provider.method 在列表中；`capabilities` 与 `methods` 名称集合必须互斥（重名 → 校验失败 `export-name-conflict`）。声明了 methods 时 `script` 必填。
  - `domains`: 可选数组 ≤50 合法主机名；与所有静态频道/当前打开频道的域合并为**统一的插件声明域**（§5.1），用于 `ctx.http.request` Cookie 附带、`navigate` 目标、页面工具域门控；目录方法与页面能力使用同一套声明域，不再分别计算。
  - `remoteModules`: 可选数组 ≤50；每项对象 `{url, sha256?}`：`url` 必须为绝对 `https://` URL、无 userinfo、无 `#fragment`、路径后缀 `.js`/`.mjs`、长度 ≤2048、规范化后不得重复；`sha256` 可选、必须 64 位十六进制（大小写不敏感，规范为小写）；不允许 `http://`、`data:`、`file:`、相对 URL、裸模块名。声明即预取清单（在 context 创建前由宿主预取，见 §3.3）；`remoteModules` 不参与 `files`（不在插件包/zip/仓库 files 内）。
  - `remoteCacheTtlSec`: 可选整数 0..2592000（默认 86400；**0=每次 context 创建都全量重新下载，不走缓存、不做 304/条件请求**）；只对远程模块缓存有效。
  - `catalogEffects`: 可选数组 ≤5，取值白名单 `navigate|click|videoControl|episodes|qualities`（去重）；缺省空数组（目录调用默认只读页面，见 §4.1）。
  - `categories`: ≤64 项 `{tag ≤64 非空, name ≤80}`；未声明分类的 group 用 `default`（显示名 default），未列出的 category 用 tag 作显示名并追加到已声明分类后。
  - `groups`: 必填 1..64；每项 `id` 同插件唯一（`^[a-z0-9][a-z0-9._-]{0,63}$`）、`name` 1..80、`category` 可空默认 `default`；**必须且只能二选一**：
    - 静态 `channels`: 数组 ≤3000（全插件合计）；每项 `name` 1..120、`url` http/https、`loginUrl` 可空 http/https、`autoNextSelector` 可空 ≤256 且通过选择器黑名单字符校验（禁 `" ' \ < > \r \n`，见 §4.2）、`site` 可空 ≤64；同组 URL 归一化去重；空数组允许。
    - 动态 `provider`: `{method 必填且在 catalog.methods 中, searchMethod 可空且必须在 catalog.methods 中, params 可空 JSON 对象 序列化 ≤8KB}`；同一 method 可被多个分组复用，由 params 区分（例如热门/最新/高分）；`ttlSec` 0..86400 默认 300（0=始终过期）；`refreshOnOpen` bool 默认 true。动态分组不能同时有 `channels`（无静态兜底，缓存例外见 §7）。
  - `popupCloseSelectors`: 可选，≤20 个选择器字符串（同选择器黑名单校验）；与 `onPopup` 均为可选弹窗接管声明。
  - 旧字段（顶层 `channels`、`dynamicChannels`、`entrypoints`、`match`、`defaults`、频道项的 `options` 嵌套）一律不存在（无旧兼容；未知字段校验警告并忽略，不生效）。注意 `capabilities`、`domains` 是本版正式顶层字段。
- **声明域（统一一套）**：所有静态 `groups[].channels[].url/loginUrl` 的 eTLD+1 ∪ 当前打开频道 URL/loginUrl 的 host 的 eTLD+1（动态频道打开时加入）∪ `domains[]`。页面技术与目录方法共用这套域：`ctx.http.request` Cookie 仅声明域附带、`ctx.navigate` 仅声明域目标、页面工具仅当前页面 host 命中声明域时生效（`out-of-scope` 否则）。动态频道的 API 域需在 `domains[]` 显式声明（未被打开的动态频道结果 host 不自动进入声明域）。匹配：host 等于域或是其子域；内置简化 PSL（后续可替换 Public Suffix List）。
- 字段校验：入口脚本路径（包内相对、`.js`/`.mjs`、无越界）、可选 `files` 列表（包内相对文件路径，≤200 项，包含入口脚本及所有被 import 的模块/资源；禁止 `..`/绝对路径/反斜杠；zip 与仓库安装以其为全集；见 §9）。校验禁止：`provider` 指向未声明 method、动态分组和静态频道同时存在、缺失 `groups`、入口 script 缺失/路径越界。
- 多文件模块约束：代码模块为插件包内任意允许的 `.js`/`.mjs` 相对路径；模块总数 ≤100（含入口/被 import 模块）、单模块 ≤2MB、全部模块源码合计 ≤10MB；`plugin.json` 列出 `files` 时必须包含入口与所有模块文件。
- **Cookie 口径与风险**：`ctx.http.request` 仅在 `pageHeaders` 显式请求、目标与当前页面同站且在统一声明域内时附带页面请求头记录器/CookieManager 的值（章节说明见 §6.3）；`catalog` 方法若在声明域内也可读取同域 Cookie 行为（不直接暴露 cookie 内容，Cookie 由原生附加）；Cookie 是 CookieManager 共享池按 host/域生效，不同插件访问同一域会共享登录态（如实声明，是否分隔由未来 Cookie 隔离设计解决）。

### 5.2 菜单/分组模型

- 一级分类 = 插件分类聚合；二级分组 = 每个 `group`（`groupKey = pluginId + ":" + group.id`，稳定用于 UI/缓存/调试）。
- `GET /browser/menu` 返回：
```json
{
  "code": 0,
  "categories": [{ "tag": "live", "name": "直播" }],
  "data": [{
    "tag": "pluginId:groupId", "groupKey": "pluginId:groupId", "groupId": "groupId",
    "name": "移动直播", "category": "live", "categoryName": "直播",
    "pluginId": "demo", "pluginName": "Demo",
    "dynamic": true, "ttlSec": 300, "refreshOnOpen": true,
    "fetchedAt": 0, "stale": true, "error": "",
    "vods": [{ "name": "...", "url": "...", "loginUrl": "", "autoNextSelector": "", "site": "" }]
  }],
  "updatedAt": 0
}
```
- 静态分组 `dynamic:false`、`vods=channels`（保留声明顺序）；动态分组 `vods` 为最近缓存（无缓存 `[]`、`fetchedAt=0`、`stale=true`）；`stale = !fetchedAt || now-fetchedAt > ttlSec*1000`（ttlSec=0 恒 stale）。
- 菜单合并按插件在 `plugins.json` 的顺序（即安装/排序顺序），分类聚合去重（tag 相同合并，显示名首次出现）。

## 6. Player 与 Catalog API

### 6.0 ES Module 导出约定

- 单一入口脚本（`script`）是 ES Module，**命名导出**全部 player 能力函数与 catalog 方法：`export [async] function ok(ctx) {...}`（capabilities）、`export async function channels(ctx, params) {...}`（methods）；导出名与 `capabilities`/`methods` 并集对应，二者不得重名（`export-name-conflict`）；`export default` 不识别。**不再有 player.js / catalog.js 双入口**；同一模块、同一插件 context 同时服务两种调用模式。
- 入口脚本可 `import` 同插件包内其它相对路径 `.js`/`.mjs` 模块，也可 `import` `plugin.json.remoteModules` 中声明的 https CDN 模块（静态 `import`/`export ... from` 与动态 `import()`；本地模块相对路径包内解析，远程模块按声明 URL 精确匹配且相对 import 解析为其远程 URL 相对路径并同样必须在声明中；远程模块不可 import 本地 `plugin://`；按 context 独立缓存；循环依赖按 ES Module 标准处理；`import-not-found`/`import-path-invalid`/`import-not-declared`/`import-network-failed`/`import-timeout`/`import-integrity-failed`/`import-redirect-invalid`/`too-many-modules`/`module-too-large`/`modules-too-large`/`module-parse-error`/`module-load-error`/`dynamic-import-failed` 等错误码；模块问题记调试事件并带模块名:行:列，远程模块模块名为其 URL）。
- 不再有 `globalThis.__tvPlayerPlugin` / `__tvCatalogPlugin` / `window` 注册对象；不要依赖任何全局插件对象；无 Node/Browser 内置模块、无文件读取、无 `fetch`（用 `ctx.http.request`）；`assets/` 不作为模块代码（本期不提供读取 API）。
- 每个插件 context 加载时执行入口及其依赖模块的顶层代码一次（模块级变量在 context 生命周期内保持，player/catalog 模式共用）；页面级状态请在 `onPageLoaded` 重置（不要假设 catalog 调用与页面调用不会交错）；顶层语法/运行错误使加载失败并记录 `plugin-load-error`（带模块名:行:列）。
- 声明-实现自检：入口模块加载后比较 manifest 的 capabilities ∪ methods 与入口模块命名导出函数集合：缺失 → 记 `declared-not-implemented` 诊断事件并按标准回退；多出 → 记 `implemented-not-declared`，不调用未声明函数；二者均为诊断事件，不阻止插件加载/安装；重名/冲突在 manifest 校验阶段拒绝 `export-name-conflict`。

### 6.1 Player 模式（同一 `script` 的页面能力，当前打开频道页适配）

- 能力（`capabilities` 声明才调用；同步或 async；返回 undefined/Promise resolve 视为动作成功）：
  | 能力 | 参数 | 超时 | 默认回退 |
  |---|---|---|---|
  | `onPageLoaded(ctx)` | 无 | 10s | 无 |
  | `ok/play/pause/togglePlay/next/prev/fullscreen` | `ctx` | 5s | 点击播放按钮/内核默认控制/全屏引擎 |
  | `seek(ctx, deltaSeconds)` | 数字 | 5s | 主 video 时间 ±delta（钳制 0..duration） |
  | `pickVideo(ctx)` | 无 | 5s | 最大可见 video |
  | `episodes(ctx)` | 无 | 5s | pull 空（可被 push 替代） |
  | `qualities(ctx)` | 无 | 5s | pull 空（可被 push 替代） |
  | `playEpisode(ctx, ep)` | `{name,url}` | 5s | 默认回退跳转 ep.url（仅 http/https 且命中统一声明域，否则不跳转并记 `out-of-scope` 事件） |
  | `setQuality(ctx, index)` | 数字 | 10s | 无（不猜清晰度） |
- `ctx`（**统一 ctx，同一对象也传给 §6.2 的目录方法**，不区分 PlayerContext/CatalogContext）：
  - `ctx.env`: `{mode, pageUrl, prevUrl, host, plugin:{id,version}, channel:{name,url,category,site}|null, channelKey, group?, method?, params?}`。`ctx.env` 为**每次调用独立的 facade**：调用相关字段 `mode/group/method/params` 在调用创建时固定为只读快照（并发调用/事件互不覆盖）；页面字段 `pageUrl/prevUrl/host/channelKey` 由 getter 实时读取当前同插件页面，无页面时为 `""`/null，域外 pageUrl/prevUrl 脱敏为 `scheme://host/`；SPA/整页导航实时更新。需要固定页面字段时在函数开头复制。
  - `ctx.dom`: `query/queryAll/click/text/attr/wait`（§4.2；同一插件当前页面已打开且属于声明域时可用，否则 `page-not-ready`/`out-of-scope`；目录方法同样可调用）。
  - `ctx.video()`: Promise<ctl>（§4.2）。
  - `ctx.navigate(url)`: §4.2（同一插件页面存在时也可从目录方法调用，见页面/域规则）。
  - `ctx.episodes.set(list)`: 校验数组 ≤200，每项 `{name 1..64,url 0..2048}`（**`url` 非空必须 http/https 且 ≤2048；空串仅显示不可跳转**）；失败 `invalid-list/too-many-episodes/invalid-item/invalid-name/invalid-url`；只有当前 `pageEpoch`、声明域内有效；上报成功后 TV 抽屉「选集」区更新；返回 true。
  - `ctx.qualities.set(list, currentIndex)`: 数组 ≤50，每项 `{name 1..64}`；`currentIndex` 有限数字取 floor，越界/无效为 -1；只有当前 epoch、声明域内有效；返回 true；抽屉选清晰度调用 `setQuality(ctx,index)`，`index` 以选择瞬间列表为准（插件若重报列表，旧 index 作废），超时 10s。
  - `ctx.http.request(url, opts)`: §6.3。
  - `ctx.storage.get/set`: 插件统一命名空间 `userdata/<id>/storage.json`（player 与 catalog 共用，键非空≤128 无 CRLF，值任意可 JSON 序列化；配额 1MB/16MB）；并发 set 整文件写入为 **last-writer-wins**（不做键级锁合并，插件需自行避免并发写同一 key）。
  - `ctx.log(...args)`: §6.4。
- `episodes/qualities` push/pull 规则：同 epoch 内抽屉第一次打开且无数据且声明了能力 → 拉取一次（pull）；push 可随时到达；先到先得（已有非空列表时忽略后到的 pull）；导航 epoch 变化清空；旧 epoch 上报丢弃。

### 6.2 Catalog 方法（同一 `script` 的目录方法，动态分组）

- 导出方法签名 `export async function <method>(ctx, params)`，返回 `{items:[...]}`；`methods` 声明的方法才可被 `provider.method` 或 `provider.searchMethod` 调用。
- 分组内搜索：`provider.searchMethod` 指向 `methods` 中的方法；宿主把 `provider.params` 与 `{keyword}` 合并后调用，结果按频道项规则校验但不写动态缓存。Web 分组页提供搜索输入，调用 `GET /browser/catalog/search`。
- **`ctx` 就是 §6.1 的同一个统一 ctx**（同一对象、全套工具，不裁剪）：`ctx.env`（页面字段反映当前同插件页面，若已打开；`ctx.env` 每次调用获得独立 env facade：调用相关字段 `mode/method/group/params` 在调用创建时固定只读快照，页面字段由 getter 实时读取）、`ctx.http.request`（Cookie 按统一声明域）、`ctx.dom`/`ctx.video`/`ctx.navigate`/`ctx.episodes.set`/`ctx.qualities.set`、`ctx.storage`、`ctx.log` 全部可用。运行时按页面/域状态判定：
  - **目录调用默认只读页面**（见 §4.1）：`dom.query/queryAll/text/attr/wait` 与 `video` 只读可用；`navigate`/`dom.click`/`video.play/pause/seek`/`episodes.set`/`qualities.set` 默认 `not-allowed-in-catalog`，只有 `plugin.json.catalogEffects[]` 声明才允许；
  - 当前有同一插件的 BrowserActivity 页面且 Page Agent 就绪：目录方法可以读取/操作当前页面（如 `ctx.env.pageUrl/host`、`ctx.dom.*`、`ctx.video()`）后决定返回的频道列表（用户场景：先查看页面 xxx 内容再动态生成目录）。
  - 无页面/页面不属于该插件/Page Agent 未就绪：页面类工具 reject `page-not-ready`；页面域名不在声明域：页面类工具 `out-of-scope`（`ctx.env` 脱敏）；目录方法应捕获后改用 `ctx.http.request`/`ctx.storage`/`ctx.log` 完成。
  - 由于同一上下文可交错执行：目录方法不能假设 `ctx.env.mode`/页面字段在 `await` 后不变；不要与页面能力共享未约定的可变模块级状态（共享工具函数/缓存可以用，但需自行处理并发/epoch）。
- 目录调用触发来源（Web/TV 刷新）可能没有页面；需要页面内容的动态分组应设计为有页面时增强、无页面时允许回退或返回 `[]`。
- 返回值校验（宿主严格校验，不信任返回值）：
  - 必须是对象且 `items` 为数组；≤500 项；总 JSON ≤2MB。
  - 每项必须对象；`name` 非空 ≤120；`url` 字符串 http/https ≤2048；`loginUrl` 空或 http/https；`autoNextSelector` 空或 ≤256 且选择器黑名单字符校验（见 §4.2）；`site` 空或 ≤64。
  - 任意非法项导致整次失败（`invalid-item` 等），不更新缓存；重复 URL 归一化去重；宿主自动补 `pluginId/category`（不信任插件返回值中的额外字段）。

### 6.3 `ctx.http.request`（统一 ctx，所有调用可用）

- `opts`: `{method='GET', headers={}, pageHeaders=[], body='', timeout=15000}`；`pageHeaders` 显式指定要从当前 WebView 同站请求头记录器附加的头名（默认不带）；记录器由 onPage 请求头采集，页面导航/路由变化/频道切换时整体替换，不暴露给 JS、不落盘、不写日志；`cookie` 可由 CookieManager 补充；method 白名单 `GET/HEAD/POST/PUT/DELETE/PATCH`；headers ≤64 项、key ≤128、value ≤8192，禁止 CRLF；禁止 headers：`host,content-length,connection,upgrade,transfer-encoding,cookie`（cookie 由原生按域注入）；timeout 1000..60000。
- 传输规则：
  - GET/HEAD：HttpFetcher（仅 http/https；SSRF 公网地址校验每跳重定向；IDN；gzip；跨 host 重定向剥离 Cookie/Authorization/Proxy-Authorization）；HEAD 返回真实状态码与空 body。
  - 非 GET：HttpURLConnection（不自动跟随重定向；200..399 为 `ok:true`，其它 `ok:false`+`error:"HTTP <status>"`；目标必须公网 http/https；请求体 ≤4MB、响应 ≤8MB；不返回响应头）。
  - Cookie/页面头：仅当 `opts.pageHeaders` 显式列出、目标与当前页面同站（eTLD+1）且均在声明域内时，才从页面请求头记录器（cookie 可回退 CookieManager）附加；否则不带并写 `page-header-missing` 警告日志（只含头名/目标 host）。插件不能直设 Cookie 头，也无法读取记录器。
  - 限流：全局并发 ≤4，每插件 ≤30 次/分钟（超限 `rate-limited`）。**`ctx.http.request` Promise 总是 resolve 响应对象** `{ok,status,body,error,code,text(),json()}`：网络失败/超时/限流/非 2xx 时 `ok:false` + `error`/`code`；`json()` 解析失败 reject `invalid-json`（不再写「或 reject，由宿主决定」）。
  - 重定向最多 5 跳；SSRF 检查与当前项目 HttpFetcher 规则一致（私网/环回/链路本地/CGNAT/IPv6 ULA/映射）；DNS rebinding 残余风险声明。
- 日志脱敏：只记录脱敏 URL（scheme+host+path，去 userinfo/query/fragment）、method、status、耗时、响应大小；不记录 Cookie/Authorization/请求响应体。
- 内存注意：8MB 响应体经 UTF-16 String / JSON / QuickJS 序列化可能有 3–4 倍内存峰值，插件应避免同时保留多份大响应（Phase 0 在 armeabi-v7a 实测内存峰值）。

### 6.4 日志与调试 API

- `ctx.log(...args)`：字符串原样，非字符串 JSON.stringify（失败 String），空格连接，≤2000 字符；写入 DebugLogStore（mode/pluginId/version/pageEpoch/ctxEpoch 标记）及每个 context 环形 200 条；不抛出。
- 调试事件统一 schema（详见 §8）：包含 pluginId、mode（player|catalog）、scriptSha256（入口/模块映射）、phase、event、cap/tool、code、message、stack、pluginFrames（帧含 `{module:"src/foo.js",line,column,fn,sha256}`，只认当前插件包内模块；行列准确）、callSiteFrames、lastCallSite、durationMs、脱敏后的 env 信息。
- 不丢栈：页面/video 事件回调、定时器回调、Promise 未处理拒绝、getter 抛错、非 Error reject、默认回退异常、宿主桥异常全部记录；同步死循环/超时标 `execution-timeout` 并记录最后调用点或标无栈。

## 7. 动态频道（groups 统一模型 + Catalog）

- 每个 `groups[]` 都是二级页签；没有静态/动态两套顶层数组；`groupKey = pluginId:groupId`。
- 静态 group：`channels` 直接展示；动态 group：`vods` 来自缓存（§5.2）。
- 缓存 `filesDir/browser/cache/<pluginId>/<groupId>.json`：`{version, pluginId, groupId, method, fetchedAt, ttlSec, items:[...]}`，原子写；**卸载/禁用/清除数据(`clearData`)/删除仓库时清理**；插件更新时**保留缓存并标 `stale=true`**（避免更新瞬间白屏；stale 在真值表中视为过期，见下）。
- **刷新触发唯一真值表（Web 与 TV 共用同一判定函数 `shouldRefresh(group, now, manual)`）**：
  - `manual=true`（用户点刷新/force）→ 必刷；
  - 无缓存（`fetchedAt==0` 或缓存文件不存在）→ 刷；
  - 有缓存且 `stale=true`（插件更新后）→ 按已过期处理（即使 TTL 未到）：`refreshOnOpen=true` 刷；`false` 不自动刷（继续用旧缓存，只在手动/无缓存时刷）；
  - 有缓存且未过期：`now - fetchedAt <= ttlSec*1000`（TTL 内）→ **不刷**（无论 refreshOnOpen）；
  - 有缓存且已过期：`refreshOnOpen=true` → 刷；`refreshOnOpen=false` → 不自动刷（继续用旧缓存，只在手动/无缓存时刷）；
  - `ttlSec=0` 表示恒过期（即 0 永远满足过期条件，配合 refreshOnOpen 决定是否自动刷）。
  - Web：点击二级分组页签时按上述判定，需要刷 → 显示加载态，调用 `POST /browser/catalog/refresh`，成功替换频道网格，失败保留旧缓存+错误条+重试按钮。Web 顶部搜索只覆盖已加载的静态+缓存动态频道（不自动为搜索拉取所有分组）；分组内搜索在 `provider.searchMethod` 存在时显示搜索框，调用 `GET /browser/catalog/search`（不写缓存）。
  - TV：打开抽屉并选中分组/左右切到动态分组时按同一判定，需要刷 → 抽屉内显示「正在刷新…」占位行，后台调用同一个 CatalogManager；完成后 `rebuildDrawerPreserveSelection()` 刷新并保持当前分组页签/焦点；失败保留旧列表+错误提示行；切走/关闭后晚到结果只更新缓存不改变当前抽屉。
  - Web/TV 通知：Web/TV 通过轮询 `GET /browser/menu` 获取最新菜单；刷新中的 `fetching/stale/fetchedAt/lastError` 状态通过 `GET /browser/catalog/status` 获取（本版实现），不要求推送通道（Web 刷新接口直接返回新 items）。
- `CatalogManager`（**进程单例**，QuickJsRuntimeHost/DebugLogStore 同为进程单例）：
  - 单飞：同 pluginId+groupId 并发调用共享一个 Promise；不同分组/插件总并发 ≤2。
  - 调用该插件 context 的目录方法 method(ctx, params)（传入同一个统一 ctx；若此时同一插件页面已打开，方法可通过 ctx 查看/操作页面；无页面时页面工具 page-not-ready，可走 http/storage），超时 15s；校验后写缓存；过期 token（手动刷新/version 变化）丢弃晚到结果；失败保留旧缓存并记录 `lastError`（code+message 摘要）。
  - 刷新判定见上方唯一真值表；超时/失败按 §3.4 处理。
  - 取消/上下文销毁时 reject `context-destroyed`。
- HTTP 接口：
  - `POST /browser/catalog/refresh {pluginId, groupId, force?}` → `{code:'ok', groupId, items, fetchedAt, stale:false}` 或 `{code:'error', msg, code, stale, items?}`；Web 超时 ≥30s。
  - `GET /browser/menu` 已含 `dynamic/fetchedAt/stale/error/vods`。
  - `GET /browser/catalog/status?pluginId=&groupId=`（本版实现）：`{code:0, fetching, stale, fetchedAt, lastError}`。
  - `GET /browser/catalog/search?pluginId=&groupId=&wd=`（本版实现）：`{code:'ok', pluginId, groupId, keyword, items}` 或 `{code:'error', msg, error?}`；仅 `provider.searchMethod` 非空的分组可搜索，不写动态缓存。
- 动态频道打开：`/browser/open {url,name,pluginId,groupKey?}` → 与静态频道一致；BrowserActivity 按 `pluginId` 取插件 context（同一 ctx）执行页面能力，并在统一声明域加入该 URL 的 host。

## 8. 调试与源码定位

- QuickJS 直接编译包内各 `.js`/`.mjs` 模块（模块名 `plugin://<id>@<version>/<包内相对路径>`），栈帧天然 `模块路径:行:列`；无 srcdoc/sourceURL 偏移。入口/依赖模块的错误、动态 import 失败都能定位到对应模块行号。
- 每个模块按原始字节记录 SHA-256（本地模块集合 `modules: {relpath: sha256}`，远程模块集合 `remoteModules: {url: sha256}`，写入调试事件与 `plugins.json`/缓存元数据）；远程模块栈帧模块名为完整 URL。源码接口按模块返回 `{file? , module?, source, version, sha256, matches, remote?}`；`matches=false` 时 UI 提示“源码已变化，行号可能失效”，不可静默用新行高亮旧事件。
- 采集点：模块编译/顶层运行错误、声明-实现自检、context 创建/销毁/重建、兼容失败（apiVersion/minKernel）、Page Agent 注入成功/失败/CSP/加载错误（onReceivedError/HttpError/SslError/RenderProcessGone/onConsoleMessage `[tvKernel]`）、握手/onPageLoaded/pickVideo 超时/结果、能力调用/回退原因（`fallbackReason` 枚举，见 §3.4：no-context/incompatible/not-declared/not-implemented/not-ready/timeout/plugin-error/navigation-interrupted/default-failed；与错误码一一对应）、工具错误码、DOM wait 超时、request 状态/耗时、navigate 拒绝、episodes/qualities 校验失败、storage 限额、JSON 解析失败、定时器回调异常、video 事件回调异常。
- DebugLogStore（进程单例，HTTP 服务无 BrowserActivity 也可用）：内存环形 1000 条+关键错误独立保留（避免被 ctx.log 刷屏挤出）；每插件限速/同事件折叠；单条消息/栈长度上限（2–8KB，帧数上限）；跨线程同步；日志中 URL 脱敏、清洗 CR/LF/控制字符；不记录 Cookie/Authorization/请求体/响应体/页面文本全文。
- 接口：
  - `GET /browser/debug?since=&pluginId=&mode=player|catalog&level=&limit=`：增量 `{now, nextSince, truncated, active:{url,pluginId,mode,version,scriptSha256,contextState,ready,pageEpoch,ctxEpoch,compat,lastError,capStats,fallbackStats}, logs:[...]}`。
  - `GET /browser/debug/source?pluginId=&file=<包内相对路径>[&sha256=<事件中的哈希>]`：id 正则校验、路径规范化后必须在插件根目录内且只允许 `.js`/`.mjs` 模块（禁止任意路径/绝对路径/`..`/symlink）；读取当前模块返回 `{file, source, version, sha256, matches}`；`Cache-Control:no-store`、`X-Content-Type-Options:nosniff`。
  - `GET /browser/debug/source?pluginId=&module=<urlencoded 完整远程URL>[&sha256=<事件中的哈希>]`：仅允许该插件 `plugin.json.remoteModules` 中声明且已缓存的远程模块（URL 规范化精确匹配），从远程模块缓存读取源码，返回 `{module, source, version, sha256, matches, remote:true}`；未声明/未缓存返回错误，绝不代理读取任意 URL/文件。
  - `POST /browser/debug/clear`：按范围清理。
- Web 插件管理页新增「调试」页签：当前运行状态卡、错误红条（含 `模块相对路径:行:列` + 错误码 + 回退原因）、日志时间线过滤、点击栈帧按 `file`+`sha256` 打开源码行高亮（源码不匹配时提示）、增量轮询 1–2s、复制/导出诊断包；全部文本安全渲染（禁 v-html，转义控制字符）。

## 9. 存储、仓库、安装与更新

### 9.1 存储布局

```
filesDir/browser/
  plugins.json                  # 仓库、已装插件、启用/顺序
  repositories/<repoId>.json    # 仓库清单快照
  plugins/<id>/
    plugin.json
    <script 与 import 的模块>.js/.mjs # 路径由 script/import 决定（支持子目录）
    assets/...                  # 可选静态数据（本期不作为模块代码）
  userdata/<id>/
    storage.json                 # player 与 catalog 共用
  cache/<pluginId>/<groupId>.json
  cache/<pluginId>/remote-modules/<sha256(normalizedUrl)>.js  # 远程模块源码缓存
  cache/<pluginId>/remote-modules/index.json                   # {entries:{url:{file,fetchedAt,size,sha256,declaredSha256}}}
  plugin_update/<id>.tmp/       # 安装临时目录（唯一）
```
- 远程模块缓存：仅声明 URL 可写入；按 URL 规范化哈希命名；`index.json` 记 fetchedAt/sha/大小；每插件缓存 ≤20MB（LRU 淘汰）；TTL 用 `remoteCacheTtlSec`（默认 86400，**0=每次 context 创建全量重新下载，不用缓存/不做 304**）；预取校验失败不覆盖旧缓存，旧缓存仍有效（若声明 sha 则旧缓存必须匹配声明 sha）时可离线使用并记 `remote-cache-stale-used`；插件更新保留远程缓存（按声明 sha 校验，旧 sha 不匹配的缓存不会被使用）；卸载插件/清除数据(`clearData`)/禁用时删除该插件远程缓存；缓存不计入 userdata 配额。远程拉取不发 Cookie/Authorization、仅 HTTPS、每跳重定向校验且最终 URL 必须为已声明 URL、SSRF 公网校验。

- `plugins.json`: `{version:1, repositories:[{id,name,url,addedAt,lastFetchedAt,lastError}], plugins:[{id,repositoryId,sourceUrl,version,enabled,installedAt,updatedAt,modules:{relpath:sha256},remoteModules:{url:sha256}}]}`；同锁读改写 + tmp+rename；启动恢复 `.bak/.tmp`（`.bak` 与 `<id>` 同时存在删 `.bak`；缺 `<id>` 则回滚）。
- userdata 更新不覆盖；卸载默认保留（可选 deleteData）；`compareVersions(新 minUserdataVersion, 旧 minUserdataVersion) > 0`（语义版本比较）且 userdata 存在 → 标记 `userDataOutdated`，Web 提示清除数据；`clearData` 删 storage.json 和动态/远程缓存（校验 id）。

### 9.2 仓库清单

```json
{ "version": 1, "name": "仓库名", "desc": "", "plugins": [
  { "id": "demo", "name": "Demo", "version": "2.0.0", "desc": "", "icon": "https://...",
    "manifest": "plugins/demo/plugin.json",
    "files": [
      { "path": "src/plugin.js", "url": "plugins/demo/src/plugin.js" },
      { "path": "src/lib/http.js", "url": "plugins/demo/src/lib/http.js" },
      { "path": "assets/config.json", "url": "plugins/demo/assets/config.json" }
    ] }
] }
```
- 清单 ≤2MB，plugins ≤500（超出截断），icon 仅 https；`manifest` 默认 `plugins/<id>/plugin.json`（相对仓库 base 或绝对 http(s)）。`files[]` 列出要安装的全部**本地**文件（含入口与所有本地 import 模块；远程模块由 plugin.json.remoteModules 在运行时预取缓存，不在 files/zip 中；path 为插件包内相对路径，url 可省略则相对仓库 base 的 `plugins/<id>/<path>`；每项可带 `sha256` 作完整性校验）；若省略 `files`，仅安装 manifest 与入口脚本（不允许依赖多文件模块或 assets）。
- 仓库 URL 由用户手动添加；不内置官方仓库；拉取失败保留旧快照 + lastError；`refresh` 后才更新快照。
- 安装/更新：同仓库新版本 `compareVersions >` 才更新（同版本需卸载重装）；跨来源同 id 拒绝并提示「切换来源」（`switchSource=true` 显式切换）；下载 manifest/脚本必须 2xx，失败不覆盖旧插件；**更新**：销毁旧 context、保留 enabled/userdata 与动态/远程缓存（动态缓存标 `stale=true`，远程缓存按声明 sha 校验后复用）；**卸载/禁用**：清理 context 与动态/远程缓存；目录替换 tmp→.bak→新目录；`checkUpdates` 先刷新各仓库再比较；同仓库/本地清单 URL/zip 安装。
- 本地安装（**静态 import 依赖校验统一**：zip 与单插件清单 URL 安装共用同一实现：安装期对全部本地 `.js`/`.mjs` 做静态 import 提取（含 `export ... from`），目标必须是包内存在且（若声明 `files`）在 `files` 中的模块；发现未声明/不存在文件即安装失败 `import-not-found`/`import-not-declared`；动态 `import()` 的计算 specifier 无法静态校验，作为运行期错误处理）：
  - zip（主）：≤20MB 总量、单文件 ≤5MB、条目 ≤500、压缩比 ≤100×、禁 symlink/绝对路径/`..`/路径穿越、必须含合法 `plugin.json`；本地代码模块 `.js`/`.mjs` 每文件 ≤2MB、模块数 ≤100、JS 总字节 ≤10MB；zip 必须包含入口脚本及 `plugin.json.files`（若声明）列出的全部文件；**远程模块不从 zip 读取，也不打进插件包**（由 remoteModules 运行时预取缓存）；assets 单文件 ≤5MB/总 20MB/≤100 个；返回整体/各文件 sha256（至少返回包 `sha256` 与模块映射）供核对；临时解压目录唯一。
  - 单插件清单 URL（辅）：manifest ≤2MB；按入口脚本与 `plugin.json.files` 相对 manifest URL 下载全部模块（每文件 ≤2MB、模块数 ≤100、总量 ≤10MB；不下载 assets）；**若入口存在相对 import 但未在 `files` 声明依赖/未声明 files，则安装直接失败（缺模块）**；同 id 跨来源需先卸载（无 switchSource）。
  - `assets/` 仅 zip/仓库携带；仓库 assets 下载上限单文件 5MB/总 20MB/≤100 个（assets 不作为模块代码）。

## 10. UI 与交互

### 10.1 Web（Vue3 + Element Plus 现有页面）

- **网页视频页**：
  - 一级分类页签（横向）+ 二级分组页签（横向）；下方频道网格/列表（固定高度滚动）；搜索框（当前已加载频道，≤200 显示）；每频道卡片显示名称/来源插件；有 `loginUrl` 显示「登录」按钮。
  - 动态分组：选中页签时按 §7 触发刷新，显示加载/错误/重试/空态；刷新后更新列表；不阻塞切页签。
  - 点击频道：`POST /browser/open {name,url,pluginId,groupKey}`；自动连播复选框（localStorage，传 autoNext）。
  - 删除旧「任意网址打开」、旧自定义频道 JSON 配置、手工 Cookie 视图（保留「清除登录态」按钮，`/browser/cookieClear {url?}` 留空清全部）。
- **插件管理页**：仓库源（添加/删除/刷新/lastError）、目录（安装/更新/来源冲突切换/更新按钮）、已安装列表（启停/排序/更新/卸载含删除数据/清除数据/API不兼容/用户数据过期提示）、本地安装（zip 上传 + 清单 URL 安装）、检查更新；新增 **调试** 页签（§8）。
- 所有接口错误用 toast/alert 明确提示，不使用 v-html。

### 10.2 电视端（BrowserActivity）

- 无首页/入口；只能从 Web 点击频道（或 /browser/open）打开；返回键退出（历史栈回退否则 finish）。
- WebView 加载页面；Page Agent 注入；默认自动全屏（CSS 全屏优先）、自动播放；按键：
  - MENU/TAB：打开/收起抽屉（长按重复忽略）。
  - 抽屉打开：UP/DOWN 线性移动焦点（分区标题不可聚焦；不回绕）；LEFT/RIGHT 切换当前分类页签（在分类行/频道行）或分组页签（在分组行）；OK 选择（清晰度→setQuality、选集→playEpisode、频道→切台并收起）；BACK 收起抽屉。
  - 抽屉关闭：DPAD_CENTER/ENTER → `ok()`（先尝试插件能力，失败默认）；MEDIA_PLAY_PAUSE→togglePlay；MEDIA_PLAY/PAUSE→play/pause；MEDIA_FF/REW→seek(±10)；MEDIA_NEXT/PREVIOUS→next/prev；BACK 先退出全屏/自定义全屏，再历史回退/退出。
- 抽屉两级页签：一级分类 + 二级分组（当前分类下）；下方只显示当前分组的频道（不再平铺所有频道）；清晰度/选集分区在频道之上（无数据不显示）；动态分组打开时显示刷新中占位，完成重建保持焦点。
- 切台：按频道 `pluginId` 切换插件 context（不同插件销毁旧 context、清空上报数据；同插件保留同一 context/ctx）；页面加载后创建/复用 context 并调用 `onPageLoaded`；历史栈记录 `{url, pluginId}`，BACK 回退时按记录恢复插件。
- 登录：频道有 `loginUrl` 时 Web 的登录按钮打开该 URL（同插件 context）；登录页仍经过 Page Agent，Cookie 由 WebView 自然持久化；不提供手动 Cookie API（决策：删除手工 `POST /browser/cookie`；仅 token 型登录且页面不自行写 Cookie 的站点将无法同步登录态，属已声明限制，需页面登录流程自行 set-cookie）。

## 11. 安全边界与残余风险

- 插件代码不在 WebView 内：无 `window.parent`、无 DOM、无 `addJavascriptInterface`、无文件/进程/网络原生对象；只有宿主白名单函数；ES Module 加载器强制：本地仅包内相对路径 `.js`/`.mjs`（规范化/禁越界/symlink），远程仅 `remoteModules` 显式声明的 https URL（预取+sha/公网/重定向/大小校验，禁 Cookie/自定义头）；禁用 std/os、WebAssembly、Worker/SharedArrayBuffer/Atomics。
- **ReDoS / 原生长调用风险（watchdog 兜底）**：QuickJS interrupt 只轮询主解释循环，RegExp 灾难性回溯（libregexp `lre_exec`）与部分原生长调用可能不轮询 interrupt，导致 quickjs-host 线程停滞；缓解：Phase 0 验证并（若需要）给 libregexp 打 interrupt 轮询补丁 + 独立 watchdog 线程（quickjs-host 停滞超硬上限 10s → 标记毒化、整体重建 JSRuntime、在途调用返回 `runtime-restarted`、UI 状态保留）；仍属残余风险。
- **Page Agent 伪造链**：页面脚本可伪造 DOM 内容 → 插件据此生成 `episodes/qualities` → TV 抽屉点击触发 `playEpisode`/`setQuality`；缓解：`episodes.set` 校验 url 必须 http/https（空串不可跳转）且仅当前 `pageEpoch`、声明域内有效；内核 `playEpisode` 回退跳转走与 `ctx.navigate` 相同校验（http/https + 统一声明域，域外不跳转并记 `out-of-scope` 事件）；`setQuality` 只调插件能力不直接操作页面；残余风险如实声明。
- 远程模块风险（如实声明）：远程代码与插件同权限（插件调用宿主 API 时等同插件自身权限）；CDN 内容可能变化/供应链风险；manifest 必须显式声明并推荐精确版本 URL + `sha256` 固定，未声明 sha 时按实际字节记录哈希供审计/缓存比对；未签名插件风险由用户自担；离线时仅能使用通过校验的旧缓存。
- 宿主按 JSContext 归属 pluginId；不依赖自报 id；context 之间不共享对象；测试确认无法读取其它 context 数据。
- 共享 JSRuntime 残余：全局堆 64MB + 单调用 CPU 中断 + 超时销毁 context；单个插件大量分配/同步死循环可能影响其它插件或触发整 VM 重启（UI 状态保留，调用失败返回 `runtime-restarted`/`execution-timeout`）；不提供单插件严格内存隔离。
- Page Agent 主世界残余：页面脚本可观察/伪造 DOM/video 事件与结果（页面本就能操作自己的 DOM/video）；Page Agent 无网络/存储/调试/原生桥；原生校验 callId/epoch/形状/大小；插件需容忍；后续可探测 isolated world。
- 网络：SSRF 公网校验/DNS rebinding 残余、重定向跨 host 剥离敏感头、Cookie 仅统一声明域、限流、日志脱敏；目录方法与页面能力的 Cookie 都来自 CookieManager 且仅声明域。
- 源码/安装：局域网 Web 无鉴权（既有模型，用户已确认）；插件未签名风险由用户自担；zip slip/symlink/大小/压缩比/路径穿越校验；source 接口只暴露已安装插件包内 `.js`/`.mjs` 模块（路径规范化白名单+哈希）；`plugins.json`/缓存原子写。
- 调试：错误事件可能含插件代码/页面 URL；URL 脱敏、日志清洗控制字符、栈只解析当前插件文件；诊断包导出提示审核。

> **实现状态记录（2026-12-28）**：当前代码已完成静态验证：全量 Java javac 0 error、JNI C 源 host clang 语法通过、Bootstrap/Page Agent JS `node --check` 通过；**尚未在 Android NDK/真机验证**。已实现：QuickJS-NG 模块加载/多文件与远程模块、统一 ctx 工具集、Page Agent、动态目录缓存/TTL、调试日志与 Web 调试页、catalogEffects 只读门控、上下文 LRU 上限 8、全局请求并发 ≤4、16MB 存储总配额、调用截止时间 `execution-timeout`、远程模块最终 URL 校验、安装期静态 import 校验。未完成/残余：watchdog 与 runtime 重建、CPU 1s 独立预算与命中销毁 context、闲置 5 分钟定时回收、远程模块预取并发 ≤4、zip symlink 平台级检测、Phase 0 真机验证项。

## 12. 依赖、构建与 Phase 0 验证

- 新增 QuickJS-NG 原生依赖：采用 **vendored QuickJS-NG + `:quickjs` NDK/CMake 模块**（不依赖第三方 AAR；上游锁定 quickjs-ng `f7a7f07`，`QJS_VERSION 0.19.0`）。构建参考 `/workspace/NCO-AL00/cocoon` 的 Android NDK/CMake 做法，但按 QuickJS-NG 源文件与 API 调整：
  - 源文件：`quickjs.c`、`libregexp.c`、`libunicode.c`、`dtoa.c`（QuickJS-NG 无 Bellard 版的 `cutils.c`/`libbf.c`）；编译宏 `_GNU_SOURCE`、`QJS_VERSION` 由 `quickjs.h` 提供；CMake 3.22、C11。
  - NDK：`26.1.10909125`，CMake `3.22.1`，`-DANDROID_STL=none`；库模块 `quickjs/build.gradle` 使用 `externalNativeBuild.cmake`，ABI 至少 `armeabi-v7a`（TCL 电视）与 `arm64-v8a`、`x86_64`（模拟器/新设备）；CI 安装 `cmake;3.22.1`、`ndk;26.1.10909125` 并缓存 `.cxx`。minSdk 21 需验证；如遇 bionic `ELF64_ST_VISIBILITY` 类问题，按 cocoon 经验用 `st_other & 0x03` 兼容宏处理。
  - JNI 宿主边界：`QuickJsNative`（JNI + `JavaVM`/全局 host 回调引用）+ 单线程 `QuickJsRuntimeHost`；JS 同步调用与宿主 Java 回调都必须在同一 quickjs-host 线程，禁止 UI 线程同步等待；native→Java 回调使用 `PushLocalFrame/PopLocalFrame`，避免局部引用表溢出。
  - 中断/微任务：`JS_SetInterruptHandler` 按字节码计数回调，配合单调用预算；`JS_ExecutePendingJob` 在每次宿主 resolve/定时器后泵送并限制预算，防止 await 微任务死循环；watchdog 见 §3.2。`JS_SetModuleLoaderFunc2` 按 QuickJS-NG 实际 API 实现（与 Bellard 版 `JS_SetModuleLoaderFunc` 不同）。
  - APK 体积增量（4 ABI 约数 MB）、16KB page 对齐、minSdk 21 兼容性实测。
- Phase 0 真机（TCL Android 11 armeabi-v7a）验证项：单 JSRuntime 多 JSContext 隔离；ES Module 命名导出与多文件相对 import（静态/动态 `import()`、循环依赖、缺失模块错误、`export ... from`）；远程模块 manifest 声明 + 宿主异步预取 + 同步 loader 从预取缓存加载（静态/动态 import、远程内部相对 import、未声明 URL 拒绝、http 拒绝、重定向非法、sha 不匹配、超时/大小超限、离线旧缓存、缓存清理与 LRU）；模块加载器路径规范化越界拦截；Promise/async/await；定时器；`setTimeout` 回调异常栈；同步死循环 interrupt；内存上限与 OOM 重启；栈 `plugin://id@version/相对路径:行:列`（含 import 模块帧）精度；模块数/大小限额；context 创建/销毁/重建；启动耗时/内存峰值；**watchdog 演练（quickjs-host 停滞触发重建 `runtime-restarted` 且 UI 保留）**；**ReDoS/RegExp 回溯与 interrupt 是否在 libregexp 生效**；同 context 并发 catalog 调用 + 页面事件 + 能力调用交错（env 快照隔离）；页面先于 context 就绪时 `onPageLoaded/pickVideo` 补发；未处理拒绝/Promise rejection 捕获；armeabi-v7a 32 位 64MB 堆 + WebView 内存实测；CI 编译。
- CI：当前只装 android-36/build-tools，补充 `cmake;3.22.1`、`ndk;26.1.10909125`（缓存 `quickjs/.cxx`）；保持现有签名/artifact 流程。

## 13. 实施阶段与验收

1. **Phase 0**：QuickJS-NG 依赖/ABI/构建 spike + 真机验证（见 §12），产出验证记录后再写实施计划。
2. **Phase 1 内核 + 清单 v2 基础**：`:quickjs` 模块 + `QuickJsRuntimeHost`（runtime/context/queue/timers/interrupt/memory/restart/watchdog）+ `NativeHostBridge` + `Page Agent` + `BrowserActivity` 移除旧 iframe/BOOTSTRAP/KERNEL 注入并接入 player 会话/抽屉两级页签（d6e6c85 已有基础）；**同时实现 PluginStore v2 的 manifest v2 解析/校验 + 静态 `groups[]` 菜单合并（`groupKey`）**，使内核有菜单可用（Phase 1 依赖已就绪，不依赖 Phase 3）。
3. **Phase 2 动态目录**：`CatalogManager`（进程单例）+ 动态 `provider` 刷新接口 + 缓存/TTL/单飞/真值表 + Web/TV 加载态 + 远程模块预取/缓存；PluginStore 补动态 provider 字段、脚本哈希、zip 安全、assets、本地/仓库更新、缓存清理。
4. **Phase 3 调试**：DebugLogStore（进程单例）/接口/源码接口（file/module）/Web 调试页 + 声明-实现自检/回退原因/准确栈。
5. **Demo 与文档**：重写 demo（**单入口 plugin.js 同时导出 player 能力与 catalog 方法示例**）与 `docs/browser-plugin-docs.md`（完整 QuickJS 单入口 SDK：字段/API/错误码/示例/限制/统一 ctx）；旧 iframe 文档标历史并删除过期内容。
6. **验收测试矩阵**：
   - QuickJS 隔离：插件 A 无法访问插件 B 对象/存储；死循环被中断且不影响后续调用；OOM 恢复。
   - Player：打开通道→自动全屏/自动播放/播放控制/选集/清晰度/暂停抵抗/连播；能力回退原因正确；切换插件/切台/历史回退插件切换正确。
   - Catalog/动态：无 BrowserActivity 时后台刷新动态分组；无缓存/过期/refreshOnOpen 真值表（TTL 内不刷、refreshOnOpen=false 过期不自动刷）；单飞/失败保留旧缓存/晚到丢弃；Web/TV 页签加载态与焦点；目录调用默认只读页面（click/navigate/video 控制返回 `not-allowed-in-catalog`，声明 catalogEffects 后可用）。
   - 统一 ctx 并发：同插件 catalog 调用与页面能力/事件交错时，各自 `ctx.env.mode/method/params` 快照不串台；页面字段实时更新；`pageEpoch`/`ctxEpoch` 校验；context 晚于页面就绪时 onPageLoaded 补发、重建后重放（幂等）。
   - 安全边界：episodes.set 非 http(s) url 拒绝、空串不可跳转；playEpisode 回退域外不跳；watchdog 在 ReDoS/停滞时重建 runtime 返回 `runtime-restarted`；Page Agent 事件限速/折叠。
   - 调试/模块：语法/运行时/异步/video 回调/工具错误/缺失模块/循环 import 的准确 `模块相对路径:行:列` 或远程 URL:行:列；`declared-not-implemented`/`implemented-not-declared` 事件与 fallbackReason 枚举一致；`/browser/debug/source?file=` 路径校验与 `/browser/debug/source?module=` 仅读已声明缓存；哈希匹配；声明-实现自检；源码变更提示；脱敏与 XSS 安全。
   - 远程模块：声明 CDN 模块可 import 并正确执行；未声明 URL import 失败 `import-not-declared`；sha 不匹配拒绝且不覆盖旧缓存；网络失败无缓存失败/有缓存使用旧缓存；http/重定向非法拒绝；卸载/清数据清缓存；远程缓存超限 LRU；远程模块拉取不携带 Cookie/Authorization。
   - 安装/更新：zip 安全（路径穿越/symlink/压缩比/大小）、跨来源冲突、同版本/升级、回滚、禁用/卸载/清数据、ABI 覆盖。
   - 回归：无旧 iframe 代码残留（grep `BOOTSTRAP_JS`、`KERNEL_RUNTIME_JS`、`__tvBrowserPlugin`、`.srcdoc`）；TV 抽屉两级页签替换后可用。

## 14. 设计决定（本版已定，无旧兼容）

1. 引擎锁定 **QuickJS-NG**；一个 JSRuntime（共享 VM）+ 每插件一个独立 JSContext；同一 `script` 模块同时导出 player 能力与 catalog 方法；**同一 ctx 对象**（player/catalog 作为调用模式，`ctx.env` 为每次调用独立快照 facade：mode/method/params 创建时固定只读，页面字段 getter 实时；模块级变量共享，调用可交错须插件自行处理并发）；context 之间不共享 global。
2. 单入口多文件 ES Module：`plugin.json.script` 为包内相对路径（默认 plugin.js），同一入口导出 capabilities ∪ methods（互斥命名）；支持包内相对 `import`/`export from`/动态 `import()` 与 `remoteModules[]` 声明的 https CDN 模块（预取缓存后由同步 loader 加载；远程内部相对 import 必须同样声明；远程不可 import 本地；每 context 独立缓存、模块数/大小限额、远程 sha/大小/公网/重定向校验）；无全局插件对象；`plugin.json.files`/仓库 `files[]` 声明全部本地模块文件。
3. `plugin.json`: `categories[] + groups[]`；group 二选一静态 `channels` 或动态 `provider`；频道项扁平字段；`apiVersion: 2`、`minKernel` 兼容规则见 §5.1（不兼容降级但不卸载）；旧字段全部废弃。
4. 单一插件 context + **同一个统一 ctx**（同一对象、全套工具：env/http/dom/video/navigate/episodes/qualities/storage/log）；目录方法与页面能力共用 ctx；页面类工具按当前同插件页面/声明域在调用时门控（无页面 `page-not-ready`，域外 `out-of-scope`），不再有 CatalogContext 裁剪；**目录调用默认只读页面**（写类工具 `not-allowed-in-catalog`，需 `catalogEffects[]` 声明）；`ctx.env` 调用快照 + 页面字段实时 getter。
5. 动态频道由 CatalogManager 后台刷新，缓存文件 `cache/<pluginId>/<groupId>.json`，失败保留旧缓存。
6. 调试覆盖 API/生命周期/回退/栈/源码哈希；**本版实现 Web 调试页（Phase 3）**；不内置电视 HUD（后续可选）。
7. 不实现：旧 iframe 插件、旧 manifest、官方仓库、assets 作为模块代码加载、裸模块导入/未声明远程模块导入、migrations、跨插件共享数据。
