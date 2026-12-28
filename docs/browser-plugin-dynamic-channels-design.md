# 插件动态频道（Dynamic Channels）设计草案（待拍板，不实施）

> 状态：设计讨论稿；未改业务代码。方案 A（声明式 HTTP 动态源）已否决，不再考虑。
> 目标：插件能在用户点开某个**二级页签（分组）**时动态刷新该分组当前频道列表；**定义仍在 `plugin.json`**，但把“列表获取”与“页面播放控制”彻底分离成两种扩展入口，避免开发者误以为列表脚本里能拿到播放时的页面/全局能力。

## 1. 问题与核心原则

现有插件只有一个入口 `main.js`，全局对象 `window.__tvBrowserPlugin`（能力 `ok/play/.../episodes/qualities/onPageLoaded`）和页面级 `ctx`（`env.pageUrl/dom/video/navigate/episodes/qualities`）。它只在**打开了某个频道页面后**由内核注入 sandbox iframe 执行。

若把 `listChannels` 直接加入同一对象/同一 `ctx`：
- 开发者会自然以为列表方法里也有 `ctx.dom/video/env.pageUrl`、`__tvBrowser` 计时器/选中状态等播放时上下文；实际没有页面 → 语义误导。
- 列表需要在“尚未打开任何频道”时执行（点二级页签时），而当前插件 iframe 根本不存在。
- 两套能力（页面操控 vs 目录查询）权限模型不同：页面运行时需要 DOM/video/navigate；列表运行时只需要网络/存储/日志，不该看到 DOM/video 工具。

**核心思路：两个独立入口点（entrypoint）+ 两个独立运行时 + 两套独立全局对象与上下文**。这类似浏览器扩展把声明分成 content script（注入页面）与 service worker（后台、无 DOM），两者通过消息通信；也类似油猴用 `@grant` 精确列出脚本可用权限（见第 2 节调研）。

## 2. 网络调研参考（已验证的一手资料）

1. **Chrome Manifest V3 扩展架构**（developer.chrome.com）
   - `manifest.json` 分别声明 **content scripts**（在宿主页面里、独立 JS 环境、只能直接访问 `dom/i18n/storage/runtime` 等少量 API）与 **service worker**（独立执行环境，**不能访问 DOM**，通过 message passing 与 content script 通信）；官方明确提醒 content scripts “less trustworthy”，应对其消息做校验/限权。
   - 结论：**入口点/运行环境按职责拆分、权限各自白名单、跨环境显式消息协议**，是成熟浏览器扩展的标准做法。
2. **Tampermonkey 用户脚本**（tampermonkey.net 文档）
   - 脚本头用 `@grant` 显式申请可用特权函数（`GM_*`/`GM.*`/`unsafeWindow` 等），未申请即不可用；`GM_xmlhttpRequest` 请求由后台转发，`@connect` 限定可访问域名；`@match/@exclude/@run-at` 等元数据决定作用域。
   - 结论：**按脚本/入口声明所需能力与域，而不是把所有能力放在一个全局对象上**，让开发者一眼看出当前脚本能做什么、不能做什么；特权能力走受控桥。
3. **Chrome URL/注入上下文隔离（isolated world）**：每个 content script 与页面、其它脚本各自独立环境；confirm 了“脚本独立沙箱 + 只通过消息/受控 API 访问宿主的模式”可行。

（TVBox/CatVod 的爬虫配置格式本次未能取得一手资料，不作为设计依据。）

## 3. 建议方案：`entrypoints` 双入口（player / catalog）

### 3.1 plugin.json 定义（向后兼容）

```json
{
  "id": "demo",
  "name": "Demo",
  "version": "1.2.0",
  "apiVersion": 1,
  "entrypoints": {
    "player": {
      "script": "main.js",
      "capabilities": ["ok", "togglePlay", "fullscreen", "episodes", "playEpisode", "quality", "setQuality"],
      "domains": ["www.example.com", "api.example.com"]
    },
    "catalog": {
      "script": "catalog.js",
      "methods": ["channels"],
      "domains": ["api.example.com"]
    }
  },
  "categories": [{ "tag": "live", "name": "直播" }],
  "channels": [{ "name": "固定频道", "url": "https://www.example.com/live", "category": "live" }],
  "dynamicChannels": [
    {
      "id": "live-mobile",
      "name": "移动直播",
      "category": "live",
      "ttlSec": 300,
      "refreshOnOpen": true,
      "provider": {
        "entry": "catalog",
        "method": "channels",
        "params": { "region": "cn" }
      }
    }
  ]
}
```

规则：
- **旧插件完全兼容**：没有 `entrypoints` 时，等价于隐式 `player = {script: "main.js", capabilities: 顶层 capabilities, domains: 顶层 domains}`；`channels/categories` 仍按旧规则工作；旧插件无需修改。
- `entrypoints.player`：沿用现有 `window.__tvBrowserPlugin`（也可提供别名 `window.__tvPlayerPlugin` 供新文档使用；为兼容旧插件不强制改名）；`ctx` 仍是 `PlayerContext`（`env.pageUrl/dom/video/navigate/episodes/qualities` + 现有 8 项工具）。
- `entrypoints.catalog`：**独立脚本文件**（建议 `catalog.js`，与 `main.js` 分开打包）；在该入口内 **没有** `window.__tvBrowserPlugin`、没有 `dom/video/navigate/episodes/qualities`、没有 `env.pageUrl`；只有新的全局对象 `window.__tvCatalogPlugin` 和 `CatalogContext`。
- `dynamicChannels[].provider` 只能引用 `entrypoints.catalog` 中 `methods` 声明过的方法（不允许指向 `player`）；每个动态分组是二级页签，可多个分组复用同一方法（通过 `params` 区分）。
- 脚本路径限插件目录内相对路径（禁止 `/` 开头、`..`、绝对路径），安装时校验文件存在与大小上限；`player`/`catalog` 的脚本/域/方法分别校验。
- 仓库清单条目增加可选 `catalogScript`（或沿用 `script` 作为 player、`catalogScript` 作为 catalog）；本地 zip 自动带 `catalog.js`；`assets/` 仍可用。

### 3.2 两套 SDK 契约（彻底分开）

#### Player 运行时（现有，不变）
- 全局：`window.__tvBrowserPlugin`（可加 `__tvPlayerPlugin` 别名）；只在打开频道页面的 WebView 沙箱 iframe 中执行。
- `ctx`：`env{pageUrl,prevUrl,host,plugin,channel,channelKey}`、`request/dom/video/navigate/episodes/qualities/storage/log`。
- 能力与超时沿用现有文档。

#### Catalog 运行时（新增，无页面上下文）
```js
// catalog.js —— 只做“目录/频道列表”，不是页面适配脚本
window.__tvCatalogPlugin = {
  apiVersion: 1,
  async channels(ctx, params) {
    const res = await ctx.http.request("https://api.example.com/live?region=" + encodeURIComponent(params.region || ""));
    const data = await res.json();
    return { items: data.list.map(x => ({ name: x.name, url: x.url, loginUrl: x.loginUrl || "", site: x.site || "" })) };
  }
};
```
- 全局只允许 `window.__tvCatalogPlugin`；调用签名 `method(ctx, params)`；返回 `{items:[{name,url,loginUrl?,autoNextSelector?,site?}]}` 或抛出异常（异常会映射为 `plugin-error` 错误）。
- `CatalogContext`（刻意比 PlayerContext 小，命名与页面工具区分）：
  - `ctx.env`：`{ mode: 'catalog', plugin: {id, version}, entry: 'catalog', group: { id, category, name }, method, params }`；**没有 pageUrl/host/channel**。
  - `ctx.http.request(url, opts?)`：与现有 request 语义相同（方法白名单、SSRF、超时、限流、8MB、gzip、IDN）；**只带声明域 Cookie**；返回 `{ok,status,body,error,text(),json()}`。不提供 `ctx.dom/ctx.video/ctx.navigate/ctx.episodes/ctx.qualities`。
  - `ctx.storage.get(key)/set(key,value)`：独立命名空间（`userdata/<pluginId>/catalog/...`），限额同现有（单插件总 1MB / 总 16MB）；不与 player 的 storage 冲突。
  - `ctx.log(...args)`：写入调试日志（标记 runtime=catalog）；受 200 条/大小上限。
- 超时：单次调用默认 15s（可后续扩展）；结果上限 500 项、name≤120、url 仅 http/https、去重、非法项丢弃；超限/非法整体拒绝并报错误码。
- 独立沙箱：`iframe sandbox="allow-scripts"` + 固定 Bootstrap，只注入 `BOOTSTRAP_CATALOG` + `catalog.js`；**不共享** Player 的 iframe/状态/全局；消息协议独立（`__tvCatalog`/`instanceId/epoch` 或一次调用一个 instance）。

### 3.3 运行宿主与生命周期（为什么需要独立宿主）

- 列表是在“未打开频道页面”时被点二级页签触发的，Player 的页面 iframe 不存在，因此需要一个不依赖当前页面的 **Catalog 运行宿主**：
  - 方案 H1：TV 进程内新增一个隐藏的 `PluginRuntimeHost` WebView（系统 WebView，加载本地 host 页），按调用创建/复用 catalog 沙箱 iframe；内存/生命周期独立管理；Web 端 `/browser/dynamicChannels` 与 TV 抽屉都通过同一个 `CatalogRuntime` 服务（主线程创建 WebView，回调/Callback 返回结果）。只在首次需要时懒创建。
  - 方案 H2：每次调用新开隐藏 WebView（更重，不推荐）；或 H3：复用当前 `BrowserActivity` WebView 的隐藏 iframe——但 BrowserActivity 未打开时不可用，只能覆盖“已打开浏览器”的情况，不能作为主方案。
- 推荐 H1：单例隐藏宿主 WebView + 每次调用隔离的 catalog iframe（调用完销毁或短 TTL 复用），与 Player 的 iframe 完全无关；调用队列串行/并发≤2（避免电视低内存压力），单个超时 15s；宿主加载失败/WebView 崩溃有状态与重试。
- 交互：点二级页签（TV/Web）触发 `CatalogRuntime.list(pluginId, groupId, {refresh})`；同一 `pluginId+groupId` 单飞（single-flight）+ TTL 缓存（`ttlSec`）+ 失败保留旧缓存（stale）；快速切页签用请求代号丢弃过期返回；加载/失败/重试/空列表 UI 同之前设计；频道打开复用现有 `/browser/open`（不用任何 catalog 全局）。

## 4. 调试与开发体验（与调试规划衔接）

- 调试日志事件增加 `runtime: "player" | "catalog"`、`entrypoint`、`method`；catalog.js 的行号映射独立（`sourceURL=tvplugin://<id>@<version>/catalog.js`），错误栈能定位到 catalog.js 行号；Player 栈定位 main.js 行号，二者不混。
- 开发文档拆成两章/两个 SDK 页面：**Player SDK（页面运行时）** 与 **Catalog SDK（目录运行时）**；分别列出全局对象、ctx 字段、可用工具、错误码、示例、禁止事项。明确“catalog 脚本拿不到 DOM/video/页面 URL；要播放控制请写 player 入口”。
- 类型提示：提供两份 `.d.ts`（`PlayerPlugin` / `CatalogPlugin`）或文档声明块；Demo 插件提供分别的 `main.js` 与 `catalog.js` 示例。
- 调试计划里的源码接口 `/browser/debug/source?id=&entry=player|catalog` 读取对应文件；哈希/版本绑定同样分别记录。

## 5. 可行性评估

- 设计可行性：**高**。两入口/双全局/双 ctx 只是把现有插件运行时的“脚本+上下文+工具面”参数化；Player 侧零破坏。Chrome 扩展 content script/service worker 与油猴 `@grant` 的成熟实践验证了“按职责拆入口 + 分权”的合理性。
- 工程成本：**中**（比单入口大）：
  1. PluginStore：`entrypoints` 校验、catalog 脚本文件安装/校验/哈希、`getMergedMenu` 输出动态分组、删除/更新/缓存清理；
  2. 共享内核抽取：把现嵌在 `BrowserActivity` 的 Bootstrap/Kernel 公共代码抽出，按入口传入不同全局名/允许工具白名单/超时/sourceURL；
  3. `PluginRuntimeHost` 隐藏 WebView（懒创建/销毁、主线程、可靠回调、崩溃重建、WebView 83 内存实测）；
  4. `CatalogRuntimeService`（单飞/TTL/旧缓存/取消）与 HTTP 端点、TV 抽屉二级页签动态加载/加载态/错误重试、Web 端分组刷新 UI；
  5. 调试事件/文档/Demo（`catalog.js`）。
- 主要风险：隐藏 WebView 的资源占用（需 TCL 电视实测）；后台 WebView 在 Android 11 挂起/进程回收策略（需前台服务/重试/缓存兜底）；catalog 与 player 脚本共享同一插件包时更新原子性；开发者需理解两个入口（文档与模板解决）。相对“混在 player 全局里”的方案，语义清晰、权限面更小、不会破坏现有 Player API。
- 不采用方案 A（声明式 HTTP）已决定。

## 6. 待拍板（确认后写实施计划）

1. 入口命名：`entrypoints.player` / `entrypoints.catalog` 是否合适？（备选：`provider`/`directory`；`catalog` 强调“频道目录”）
2. 是否接受 **两套全局对象**：`window.__tvBrowserPlugin`（player，旧）+ `window.__tvCatalogPlugin`（catalog，新），以及两套 ctx（`PlayerContext` / `CatalogContext`，catalog 只有 `http/storage/log/env`）？
3. 隐藏宿主采用 H1（单例懒创建隐藏 WebView + 调用隔离 iframe）是否可接受？（需在电视实测内存；若想先轻量，可先做 H3 仅支持已打开浏览器时刷新，但 Web 端无浏览器时不可用——不推荐）
4. `dynamicChannels[].provider.method` 与 `catalog.methods` 的返回结构 `{items:[...]}` 是否按此定？（还是直接返回数组 `[...]`）
5. catalog 的 storage 是否独立命名空间（推荐，避免覆盖 player 用户数据）？
6. 是否保留旧插件 top-level `capabilities` 兼容（推荐保留）？
