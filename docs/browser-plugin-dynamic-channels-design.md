# 插件动态频道（Dynamic Channels）设计草案（待拍板，不实施）

> 状态：设计讨论稿；未改代码。等用户确认方案/范围后再写实施计划与实现。
> 目标场景：插件不仅能提供 `plugin.json` 里的静态频道，还能在用户点开某个**二级页签（分组）**时，按需刷新该分组当前的频道列表（频道名 + 播放网址）。

## 1. 现状（先对齐）

- `plugin.json`：`categories[{tag,name}]` + `channels[{name,url,category,options}]`，全部静态。
- `PluginStore.getMergedMenu()`：每个插件按 `category` 分组 → `data[]` 里每个组 = 一个二级页签，`vods[]` = 静态频道。
- 电视端 `BrowserActivity` 抽屉（d6e6c85）：一级页签 = 分类，二级页签 = 分组，下方 = 该组频道；左右键切换页签，上下选频道。
- Web 端 `page_browser.js`：分类/分组侧栏 + 频道网格。
- **关键约束**：插件脚本目前只在 `BrowserActivity` 打开了某个频道页面后，由内核创建 sandbox iframe 注入执行（`BOOTSTRAP_JS` + `main.js`，随页面导航销毁重建）。**没有“频道页面之外的插件运行环境”**，所以“点二级页签时让插件脚本返回频道列表”不能直接复用当前 iframe。

## 2. 需求拆解

1. 插件声明“动态分组”作为二级页签：`pluginId + category + groupId` 唯一。
2. 用户点二级页签时动态获取频道列表（Web 端与电视端抽屉一致），而不是只显示安装时静态写死的 `channels[]`。
3. 支持刷新（点页签即刷新 / TTL 过期 / 手动刷新）、加载中、失败重试、空列表、上下线变化、缓存。
4. 频道项与静态频道同构：`{name,url,loginUrl?,autoNextSelector?,site?}`，打开方式完全复用现有 `/browser/open`（带 `pluginId`，换插件/注入逻辑不变）。
5. 动态来源可以是有限几种，不要为每种网站改内核代码（由插件声明/实现）。
6. 安全与限额：SSRF、域名白名单、Cookie、超时、数量/大小上限、防抖与并发、错误不泄漏敏感信息。
7. 失败不能卡住菜单：加载失败显示原因 + 重试；不自动跳到错误频道；不影响静态频道与已有播放。
8. 兼容旧插件（无动态分组时行为不变）。

## 3. 两种可行方案（先评估，后选）

### 方案 A：声明式 HTTP 动态源（推荐作为 MVP）

插件在 `plugin.json` 声明动态分组的 JSON 数据源与字段映射，**由 TV 服务端（Java）直接拉取/解析**，不运行插件 JS。

```json
"dynamicChannels": [
  {
    "id": "live-mobile",
    "name": "移动直播",
    "category": "live",
    "ttlSec": 300,
    "refreshOnOpen": true,
    "source": {
      "type": "http",
      "url": "https://api.example.com/channels?token=...",
      "method": "GET",
      "headers": { "Accept": "application/json" },
      "itemsPath": "data.list",
      "nameField": "name",
      "urlField": "url",
      "loginUrlField": "",
      "autoNextSelectorField": "",
      "siteField": "",
      "maxItems": 500
    }
  }
]
```

- 服务端复用 `HttpFetcher`（SSRF/重定向/8MB/超时），用现有 JSON 解析取 `itemsPath`，映射成频道项。
- 结果按 `pluginId+groupId` 内存缓存（TTL）+ 可选磁盘缓存；Web 端点 `GET /browser/dynamicChannels?pluginId=&groupId=&refresh=1`；电视抽屉直接调用同一服务（不走本机 HTTP）或复用该端点。
- 刷新时机：点二手页签时若 `refreshOnOpen=true` 或缓存过期 → 后台刷新并显示旧缓存+“刷新中”；也可以每次点都刷新（可配置）。
- Cookie：仅当 source URL host 命中插件声明域且开启 Cookie 时，读取 WebView `CookieManager` 的 Cookie 作为请求头发送（只发声明域，不落日志）。
- 可行：**高**（服务端已有 HttpFetcher/JSON 能力；不引入新 WebView；Web 与 TV 天然一致；实现量小、可快速实机验证）。
- 局限：需预先知道 API 与 JSON 结构，不支持需要登录跳转/JS 签名/分页加载的网站；复杂站点需要后续脚本能力。

### 方案 B：插件脚本能力 `listChannels(ctx)`（完整动态，但需要“无页面运行时”）

插件在 `main.js` 声明能力（例如 `channels` / `listChannels`），由内核在**专门的插件运行时宿主**中执行并返回列表。

```js
window.__tvBrowserPlugin = {
  capabilities: ["listChannels"],
  async listChannels(ctx, params) {
    // params: { groupId, category, refresh, prev? }
    const res = await ctx.request("https://api.example.com/list?cate=" + params.groupId);
    const data = await res.json();
    return data.list.map(x => ({ name: x.name, url: x.url, loginUrl: x.loginUrl || "" }));
  }
};
```

- 运行时形态：TV 进程内新增一个隐藏的 `PluginRuntimeHost` WebView（系统 WebView），加载本地 host 页（复用现有内核运行时/BOOTSTRAP 的公共部分），按需为动态分组创建*一个* sandbox iframe 执行插件脚本；`ctx` 只开放 `request/storage/log`（无 `dom/video/navigate/episodes/qualities`，没有频道页面）；`ctx.env.mode='channels'`，`channel/group` 信息替代 `pageUrl`；超时（如 15s）与结果校验同静态频道规则；执行完销毁 iframe。
- 何时可用：Web 端点与 TV 抽屉都调用同一 `DynamicChannelService`（主线程创建隐藏 WebView + 回调）；即使 BrowserActivity 未打开也能拉列表。
- 刷新/缓存/取消语义同方案 A；结果缓存 TTL + 失败保留旧缓存（标 stale）。
- 可行：**中**（需要把现在 `BrowserActivity` 内部的 `BOOTSTRAP/KERNEL_RUNTIME` 抽成可复用内核、隐藏 WebView 生命周期与现有插件 iframe 隔离、线程/回调、WebView 83 兼容与内存开销；安全上要确保无页面上下文时工具面收缩、限额与 Cookie 规则明确）。
- 局限/风险：多一个隐藏 WebView 占内存（低端电视需实测）；插件脚本错误/超时需可诊断（与调试规划对接）；未打开过插件频道时也能运行，因此插件脚本加载失败要有状态与错误展示；需要后续开发文档补充 `listChannels` 契约。

### 方案 C：复用当前频道页面 iframe（仅“当前已打开频道时”可刷新当前插件）

点二级页签时向当前页面 iframe 调能力。**不可行作为主方案**：二级页签在还没打开该插件频道时就要展示，且抽屉可能在不同插件间切换；没有当前页面就没有该插件 iframe，命中率低、语义不清。仅可作为 Phase 2 的补充（例如“刷新当前频道的同分组列表”）。

### 方案对比

| 维度 | A 声明式 HTTP | B 插件脚本 listChannels |
|---|---|---|
| 覆盖范围 | JSON API 类站点 | 任意需要 JS/登录态/计算 |
| 实现复杂度 | 低（服务端+2 个 UI） | 中高（隐藏 WebView + 内核抽取） |
| 依赖 | 仅 HttpFetcher/JSON | WebView 83、内存/生命周期 |
| Web/TV 一致性 | 天然一致 | 一致（同一服务） |
| 需要登录 Cookie | 可选基础支持 | ctx.request 同现有 Cookie 规则 |
| 出错可诊断 | 服务端日志/错误码 | 需接入调试事件（插件栈） |
| 建议 | **MVP 先行** | **Phase 2（或用户明确要脚本刷新时再做）** |

**推荐**：先做方案 A（`dynamicChannels` 声明式 HTTP + 缓存/刷新 + TV/Web 二级页签加载态/错误重试），同时把数据结构和接口设计成可扩展（`source.type: "http" | "plugin"`），预留方案 B 的 `"plugin"` 类型；Phase 2 再补脚本宿主。若用户要求“一开始就支持复杂脚本站点”，则直接按 B 设计（工作量更大）。

## 4. 数据与接口设计（两方案共用）

### 4.1 plugin.json 扩展

```json
"dynamicChannels": [
  {
    "id": "string (必填, [a-z0-9_-], ≤64)",
    "name": "二级页签显示名",
    "category": "对应 categories[].tag 或新分类",
    "ttlSec": 300,
    "refreshOnOpen": true,
    "source": {
      "type": "http",
      "url": "https://...",
      "method": "GET",
      "headers": {},
      "itemsPath": "",
      "nameField": "name",
      "urlField": "url",
      "loginUrlField": "",
      "autoNextSelectorField": "",
      "siteField": "",
      "maxItems": 500
    }
  }
]
```

- 校验：`id` 唯一（同插件）；`name` ≤80；`category` 必须在 `categories`（或自动补齐）；`source.url` http/https 且 host 必须在 `domains[]` 或同插件声明域；`headers` 白名单（禁 Cookie/Authorization 手写，禁 CRLF）；`method` 仅 GET/POST；`maxItems` ≤500；`ttlSec` 0..86400；`source.type` 暂支持 `http`，`plugin` 预留给 Phase 2。
- 静态 `channels[]` 仍保留；在同一个 `category` 下既有静态 group 又有动态 group 时，二级页签按插件顺序显示（动态页签带“动态”标记）。

### 4.2 合并菜单输出

`getMergedMenu()` 的 `data[]` 组条目增加：

```json
{
  "tag": "pluginId-category",
  "name": "分组名",
  "category": "live",
  "pluginId": "demo",
  "dynamic": true,
  "dynamicId": "live-mobile",
  "vods": []
}
```

静态组不变。Web/TV 以组上的 `dynamic` 区分“进入即拉取”的二级页签。

### 4.3 动态拉取接口

`GET /browser/dynamicChannels?pluginId=<id>&groupId=<dynamicId>&refresh=1`

响应（成功）：

```json
{
  "code": 0,
  "pluginId": "demo",
  "groupId": "live-mobile",
  "cached": false,
  "stale": false,
  "fetchedAt": 1700000000000,
  "items": [
    {"name":"CCTV-1","url":"https://...","loginUrl":"","autoNextSelector":"","site":""}
  ]
}
```

失败：`{code:"error", msg:"...", stale:true, items:[旧缓存]}`（有缓存时任务失败返回旧缓存 + 错误提示；无缓存返回空列表 + 错误）。错误码：`disabled-plugin`/`unknown-group`/`fetch-timeout`/`ssrf-blocked`/`http-error`/`parse-error`/`too-many-items`/`invalid-item`/`capability-missing`/`plugin-error`/`rate-limited`。
- 端点仍校验插件已启用、groupId 属于该插件；响应 `Cache-Control: no-store`。
- 服务端/服务内并发：同一 `pluginId+groupId` 同时只跑一个拉取（single-flight）；再次请求合并等待；超时（http 10s；plugin 15s）；历史结果按 TTL 缓存；插件更新/卸载/禁用清缓存。
- 输入校验与静态频道一致：name ≤120 非空、url http/https、去重（归一化 URL）、截断到 maxItems；不合法的项跳过并计数，整包无效报错。

## 5. 交互设计

### 5.1 电视端抽屉

- 二级页签（分组行）中动态分组显示“动态”标识；初次打开抽屉或左右切到动态二级页签：
  1. 立即显示缓存（如有）并高亮“刷新中…”行；或空分组显示“正在加载频道…”。
  2. 若 `refreshOnOpen=true` 或 TTL 过期 → 后台请求（不阻塞左右/上下键）；请求期间仍可切其他页签。
  3. 成功：替换该页签频道行；若当前选中频道仍在列表则保持焦点/高亮，否则定位首行；列表上限由服务端截断。
  4. 失败：显示“加载失败：原因（HTTP 404 / 超时 / 插件错误）” + “按 OK 重试”行；有旧缓存则显示旧列表并标注“缓存可能过期”。
  5. 快速左右切换时用请求代号/epoch 丢弃过期返回（仅最后一次选中页签的结果可落到 UI）。
- 动态频道行点击行为同静态频道（走现有 `switchToChannel` / `openUrl` + 换插件逻辑）；`currentPluginId` 由频道项的 `pluginId` 决定。
- 打开抽屉默认定位当前频道所在页签；若所在页签是动态的，按上述刷新规则处理。

### 5.2 Web 端「网页视频」

- 二级分组列表里动态分组带标记；点击分组时显示加载中 → 频道网格；提供“刷新”按钮（等于 `refresh=1`）；错误时显示原因 + 重试；旧缓存显示过期提示。
- 搜索：仅过滤当前已加载的动态分组结果；不自动遍历所有动态分组（避免一次触发很多网络请求）；如需搜索全部，后续加“搜索时按需拉取所有动态组（并发≤2，超时缓存）”。
- 不增加新的顶层页面，复用现有频道视图的布局/模式。

## 6. 安全、限额与失败处理

- 仅 http/https；请求走 `HttpFetcher`（SSRF 公网校验、重定向剥离敏感头、每跳校验、8MB 上限、超时）；不允许 `file://`/内网（若未来要内网源需显式开关，不在本次范围）。
- source/headers 只能由插件声明；禁止手写 `Cookie`/`Authorization` 头；同一 hosts 的 Cookie 规则沿用现有插件声明域（只给声明域附带 WebView Cookie）。
- 结果数据按不可信处理：长度/数量上限、字段校验、丢弃非法项、截断；前端纯文本渲染（禁 v-html）；URL 校验后才可点击。
- 错误消息脱敏（不输出 Cookie/token/完整 query）；日志接入调试规划（事件：`dynamic-start/ok/error/cached/stale`，记录原因、耗时、插件 id、组 id、条数，不记录正文）。
- 失败不影响播放与其它静态频道；不以异常/空列表覆盖现有播放页面。

## 7. 可行性评估结论

- **方案 A 完全可行**：改动集中在 `PluginStore`（校验/合并菜单）、TV 侧 `DynamicChannelService`（HttpFetcher+JSON 解析+缓存+单飞）、`BrowserRequestProcesser`（新 GET 端点）、`BrowserActivity` 抽屉（动态页签与加载态）、`page_browser.js`（Web 分组刷新）。无需新 WebView，风险低，建议先做。
- **方案 B 可行但有工程成本**：需要把现嵌在 `BrowserActivity` 的 Bootstrap/Kernel 运行时抽成共享内核，新增隐藏 `PluginRuntimeHost` WebView 及生命周期/权限缩减（仅 request/storage/log）与诊断接入；还要在目标 WebView 83 上实测内存与稳定性。可作为 Phase 2，或用户明确需要复杂站点时直接做。
- 共同需要：调整现有“二级页签由静态频道分组派生”的结构，允许“无静态频道的动态组”成为二级页签；动态列表必须在没有当前频道 iframe 时也能加载（方案 A 天然满足，方案 B 依赖宿主）。
- 不在本次范围：动态一级分类（只做动态二级分组；一级分类仍来自 `categories`）、任意网址、动态列表分页加载、跨插件动态搜索、内网地址、向 Web 暴露任意请求代理。

## 8. 待用户拍板的问题

1. **实现范围**：先做方案 A（声明式 HTTP，简单快速）再评估方案 B；还是直接做方案 B（插件脚本能力，满足复杂站点但工作量大）？
2. **刷新策略**：点二级页签就每次刷新（`refreshOnOpen=true` 手动可覆盖），还是按 `ttlSec` 缓存过期才刷新？默认建议“点页签时若 TTL 过期则刷新，同时任何页签有手动刷新入口”；用户可选择“每次点击都刷新”。
3. **动态来源配置位置**：放在 `plugin.json` 顶层 `dynamicChannels[]`（本次设计）还是允许 `channels[]` 项直接内嵌 `dynamic` 字段？（推荐顶层，结构清晰、好校验）
4. **搜索范围**：搜索只过滤已加载分组的缓存（推荐）还是搜索时自动拉取所有动态分组？
5. **方案 B 预留**：是否现在就在 schema 中保留 `source.type="plugin"` 占位（不影响 MVP 实现），还是等实际做 B 时再加？

> 以上确认后再输出实施计划（含具体文件/接口/测试）并实现。当前未改任何业务代码。
