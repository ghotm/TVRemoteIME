> **历史文档（已废弃）**：整体设计已由 `docs/browser-plugin-quickjs-design.md`（QuickJS 全新设计）取代；保留本文仅作决策过程/调试细节参考，不再作为实施依据。

> ⚠️ 运行时已改为 QuickJS；源码行号映射不再需要 srcdoc 换算，调试要求整合进 `docs/browser-plugin-quickjs-design.md` §8，本文件保留完整调试验收细则。

# 插件调试与问题定位规划（修订版，评审 REVISE 后）

目标：插件出问题时，用户/开发者从 Web「调试」页定位到**具体插件代码位置（main.js:行:列）与根因**。

> 独立评审（oracle 余额不足改派）结论：REVISE。核心问题：当前 srcdoc 拼接方式下 `window.onerror` 行号是 srcdoc 物理行而非 main.js 行；语法错误无栈；CSP/注入/加载失败/工具失败/异步回调错误会丢；source 接口与源码哈希未闭环。本版按评审重写。

## Phase 0（必须先做）：行号映射可行性验证与固化

- 新增调试夹具插件 `docs/demo-plugins/debug-fixture`（含运行时错误、语法错误、未闭合块注释、`</script>` 字符串、Promise/定时器/事件回调错误、ctx 工具失败），在目标设备 **WebView 83.0.4103.120** 实测（Chromium 仅作参考）。
- 对比两种注入方案并固化：
  - **方案 A（推荐）**：`srcdoc` 仅放固定 BOOTSTRAP；插件源码以 JSON/base64 安全传入，在 Bootstrap 内用 `eval` 或动态 `<script>` 执行，并附 `//# sourceURL=tvplugin://<encodeURIComponent(id)>@<encodeURIComponent(version)>/main.js`。源码第一行即 main.js 第 1 行（前置 sourceURL 时记录固定偏移 1 并在展示时扣除）；避免 HTML 拼接/`escapeForSrcdoc` 改变列号。
  - **方案 B**：保留内联 `<script>`，但必须保存 `pluginScriptStartLine` 与首行 `firstLineColumnOffset`，将 `window.onerror` 的 `lineno/colno` 统一换算；`Error.stack` 帧可用时优先；语法错误无栈时使用换算后的 `onerror`；插件源码用 Base64/JSON 传输，禁止经 `escapeForSrcdoc` 原地改写列号。
- 约束：`//# sourceURL` 前必须有换行；版本号经 encodeURIComponent/校验（禁止 `/ @ 换行 引号`）；语法错误（第 1 行、未闭合块注释/字符串、源码含 `</script>`）必须在 `filename=tvplugin://...` 下可定位行号。
- 验收测试在目标 WebView 83 真机与 Chromium 各跑一遍；不通过不改注入实现。

## 1. 统一诊断事件模型

调试事件结构（所有路径统一）：
```json
{"seq":0,"time":1700000000000,"level":"error|warn|info|debug","source":"plugin|kernel|native|page",
 "pluginId":"...","version":"...","scriptSha256":"...","instanceId":"...","navEpoch":3,
 "channelUrl":"https://host/path","phase":"install|inject|iframe|handshake|onPageLoaded|capability|tool|navigation|network|page",
 "event":"script-runtime-error|script-parse-error|tool-error|capability-fallback|...",
 "cap":"ok","tool":"dom","code":"not-found","message":"...","durationMs":12,
 "stack":"...","pluginFrames":[{"file":"tvplugin://.../main.js","line":12,"column":8,"fn":"load"}],
 "callSiteFrames":[...],"lastCallSite":null,"detail":{}}
```
- 所有能力/工具调用记录 `callId`、耗时、阶段、结果/迟到结果（超时后成功或失败也要记）；`pluginFrames` 过滤只认当前事件绑定的 `pluginId/version/sha256` 的 `tvplugin://` 帧；旧 epoch 事件只进历史时间线，不显示在当前插件红条。
- 回退原因枚举：`no-plugin`/`incompatible`/`not-declared`/`not-implemented`/`not-ready`/`no-frame`/`timeout`/`plugin-error`/`navigation-interrupted`/`default-failed`；超时记录最后一次工具调用点，无则明确 `无栈（可能同步阻塞/渲染进程冻结）`。
- 声明/实现一致性自检纳入 MVP：握手后枚举 `window.__tvBrowserPlugin` 可枚举函数（try/catch，防 getter/Proxy）与 `plugin.json.capabilities` 比对，提示「声明未实现」「实现未声明」。

## 2. 错误采集（不丢栈、不吞错）

- Bootstrap 入口先保存原生引用（`Error`/`Promise`/`addEventListener`/`postMessage`/`setTimeout`），用 `addEventListener('error', ..., true)`、`unhandledrejection`、`securitypolicyviolation` 监听（不依赖可被插件覆盖的 `window.onerror`）。
- 能力调用 catch：记录 `cap`、`err.name/message/stack/code`；非 Error 抛出标 `non-error-rejection` 并保留原值摘要（无栈明确标注）；`handleInvoke` 读 getter 异常、插件对象访问异常不得吞。
- `ctx.*` 包装层：用保存的 `Error` 在调用点抓栈（独立 debug 字段，不污染 args）；工具失败时原生把 `pluginFrames` 附着到返回错误并记调试事件。DOM/video/report 工具在主页面 `KERNEL_RUNTIME_JS` 处理，必须由主页面经主页面→原生调试通道统一上报，不能只改 NativeToolBridge。
- 不吞错点：`ctx.video().on` 回调 catch、`post()` 失败（`post-failed`，不可克隆对象立即 reject 而非等 70s 超时）、`runFallback()` 空 catch（记录 `default-failed`）、Bootstrap 自身异常。`tool()` 超时错误带 `code='tool-timeout'` 和 `callSiteFrames`。
- 主页面新增与原生 `DebugLogStore` 的调试通道（经 `__tvNativeTool` 新方法或专用接口，校验 instanceId/epoch）；`klog`、`injectPageScripts` 异常、`createFrame` 失败、默认回退异常、`WebViewClient.onReceivedError/onReceivedHttpError/onReceivedSslError/onRenderProcessGone`、`WebChromeClient.onConsoleMessage`（过滤 `[tvKernel]`、CSP/JS 错误）全部入统一日志。
- 页面 CSP 阻止 srcdoc：Bootstrap 不执行时主页面依靠 iframe load/握手计时器报 `inject-csp-blocked/script-not-executed`；Bootstrap 内 `securitypolicyviolation` 上报（报告 API 可用时）。
- 超时/同步死循环：只承诺报告最后一次工具调用点，不能承诺定位到挂起行（设计 R4 已知渲染进程冻结）。

## 3. 生命周期与握手诊断

- 状态机事件：`install-start/ok/fail`、`compat-check(ok|api-incompatible|minKernel-incompatible)`、`inject-start/ok/error`、`iframe-created/load/error`、`bootstrap-hello`、`plugin-object-present|missing`、`script-parse-error`、`script-runtime-error`、`handshake-timeout`、`onPageLoaded-start/ok/error/timeout`、`pickVideo-result`。
- 脚本语法错误/顶层运行时错误时当前后续脚本仍会执行 `__tvBootStart()`，不能把握手成功当脚本成功：握手回调里检测 `window.__tvBrowserPlugin` 是否存在，缺失立即产 `script-load-failed/object-missing` 并回退内核默认；`apiVersion/minKernel` 不兼容时在创建 iframe 前记录明确兼容状态（不可只显示 ready:true）。
- `injectPageScripts` 的 `evaluateJavascript` 加回调捕获 JS 异常；页面 404/断网/SSL 错误/渲染进程崩溃均产事件。

## 4. 工具/能力诊断细则

- DOM：记录 op、selector/target 句柄、结果（`query` 返回 null 记 `not-found`；`wait` 超时记 `wait-timeout` 而不是成功返回 null 静默）、错误码（invalid-selector/not-found/stale-handle/too-many-waits/timeout）；不记录页面文本全文（只长度/前 60 字）。
- request：记录脱敏 URL（去 userinfo/query/fragment，仅 scheme+host+path）、method、status、耗时、错误码（传输失败/4xx/5xx/限流/JSON 解析失败）；不记录 Cookie/Authorization/请求体/响应体。
- navigate：记录脱敏目标与拒绝原因（invalid-url/out-of-scope）；`payload-too-large`/`invalid-args`/`unknown-tool`/`storage` 限额/`episodes`/`qualities` 校验失败均产事件。
- 脱敏统一函数也用于 `channelUrl/pageUrl`、错误消息/栈中 URL；`ctx.log` 标「插件原始日志」，限制大小/速率、分页查看，导出前提示审核。

## 5. 源码一致性与源码接口

- 加载时按**原始 main.js 字节**计算 SHA-256 写入 `K.plugin.scriptSha256` 与所有调试事件；插件更新后事件仍绑定旧 sha，源码不一致要显示「当前源码已变化，行号可能失效」，不得静默高亮新文件。
- `GET /browser/debug/source?id=<id>`：只允许固定 `main.js`（不接受 file 参数或严格白名单），pluginId 正则校验、路径白名单读取（禁用/已卸载插件也可读取已安装磁盘文件或明确不可用提示）、限行范围/大小；响应 `{source,version,sha256,matches}` + `Cache-Control: no-store` + `X-Content-Type-Options: nosniff`。
- 诊断包导出含事件时绑定的 `version/sha256`，或明确只含当前源码哈希。

## 6. 存储、接口与 Web 调试页

- 新增单例 `DebugLogStore`（静态/进程级，HTTP 服务在 BrowserActivity 未打开时也可访问）：内存环形 1000 条 + 事件序列号；错误/回退/生命周期事件独立保留，避免被 `ctx.log` 刷屏挤出；每插件速率限制、相同事件折叠计数、单条消息/栈上限（2–8KB、帧数上限）；跨线程同步。落盘轮转（1MB×2）放 Phase 2，不在 UI 线程写文件。
- 接口：
  - `GET /browser/debug?since=<seq>&pluginId=&level=&limit=` → `{now, nextSince, truncated, active:{url,channel,pluginId,version,instanceId,navEpoch,ready,compat,scriptSha256,injectState,handshakeMs,pluginObjectPresent,lastError,capStats,fallbackStats}, plugins:[...], logs:[...]}`；增量游标 `since/nextSince`，环形覆盖时 `truncated=true`，避免全量返回。
  - `GET /browser/debug/source?id=<id>`（见 5）。
  - `POST /browser/debug/clear`（按范围：logs/pluginId/all）。
- Web 插件管理页新增「调试」页签：当前插件状态卡（加载/兼容/握手/脚本哈希/能力回退统计）、日志时间线（过滤/级别/插件）、错误红条（事件+`main.js:行:列`+错误码+回退原因）、点击栈帧看源码行、增量轮询 1–2s、复制/下载诊断包。**全部文本渲染（textContent/v-text），禁 v-html；清洗 CR/LF/控制字符/长度；栈解析严格匹配当前事件插件 id/version/sha，不能拿栈中 URL 拼请求**。
- 可选电视端调试 HUD 放 Phase 2。

## 7. 分期（修正一致性矛盾）

- **Phase 0**：夹具 + WebView 83 实测固化行号映射方案与注入实现（方案 A 或 B）。
- **MVP**：固定行号换算；Bootstrap 统一错误/调用点事件（含异步/回调/不吞错）；主页面事件桥 + 原生 `DebugLogStore`；生命周期/CSP/加载/兼容/回退原因；声明/实现自检（纳入 MVP）；`/browser/debug`（增量）+ `/browser/debug/source`（哈希）；Web 调试页（文本安全渲染、栈帧源码、过滤、导出诊断包）。
- **Phase 2**：落盘轮转、DOM 可达性检测、一键「测试当前频道」采集 10–30s 报告、电视端调试 HUD、更强脱敏预览。

## 8. 最低验收测试矩阵（目标 WebView 83 真机 + Chromium 复核）

1. 运行时错误、语法错误（第 1 行、未闭合块注释、源码含 `</script>`）→ 显示真实 `main.js:行:列`，点击源码高亮正确，不随 Bootstrap 行数偏移。
2. `setTimeout`、Promise 未处理拒绝、`ctx.video().on` 回调、getter 抛错、非 Error reject → 均产生调试事件；无栈场景明确标注无栈，不静默吞掉。
3. `ctx.dom.query(null)`、合法选择器未命中、等待超时、`click(null)`、request 4xx/网络超时/JSON 解析失败、episodes/qualities 非法、storage 限额、postMessage/payload-too-large → 错误码、方法、调用点行、耗时齐全，无正文/Cookie/value 泄漏。
4. 脚本语法错误/顶层抛错/apiVersion 不兼容/minKernel 不兼容/CSP 阻止/iframe 加载失败/页面 404 或断网 → 分别显示明确原因，不能统一显示「握手超时」；ready 状态与原因一致；回退内核默认仍可用。
5. 未声明调用、声明未实现、实现未声明、超时、回退函数自身抛错 → 各自原因和次数可统计；超时显示最后一次工具调用点或明确无栈。
6. 插件更新/切台后旧 epoch 错误不污染当前红条；source 哈希不匹配提示；路径穿越 id/file 请求被拒绝。
7. 日志含 HTML/CRLF/ANSI/超长文本及高频刷屏 → Web 无 XSS、有点数上限/限流、错误不被普通日志完全挤出，增量轮询无重复/漏读。
