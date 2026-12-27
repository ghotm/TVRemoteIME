# 网页视频「插件体系」整体设计（草案，未实施）

> 状态：**规划草案**（待确认，未写任何代码）
> 日期：2026-12-27
> 范围：TVRemoteIME「网页视频」（BrowserActivity / BrowserRequestProcesser / page_browser.js）重构为「插件驱动」体系

## 1. 背景与目标

当前网页视频功能（`browser_channels.json` 种子 808 频道 + 10 影视、`page_browser.js` 的频道/自定义配置/Cookie 三视图、`BrowserActivity` 的播放/全屏/连播/插件钩子）是「代码内置」的：频道、分类、适配 JS 都混在程序里。

本次规划改为**插件体系**：

- 程序只做「插件容器」：插件安装/更新/启停/作用域隔离/播放器壳/按键桥。
- 网页视频的**全部频道、分类、适配逻辑**都从插件获得（**现有内置功能全部移除**；已调研的资料整理为插件开发文档的参考资料，不放进程序）。
- 插件可通过**订阅源（插件仓库）**安装，用户自选要装哪些插件。
- 插件带**独立资源**（JSON 数据/资产），并有**作用域隔离**：插件不能直接拿页面作用域，只能通过程序提供的**工具 API** 访问。
- 插件有**版本号**，支持更新；更新覆盖时保留用户配置数据。

## 2. 术语

| 术语 | 含义 |
|---|---|
| 插件（Plugin） | 一个网站/平台的适配单元：元数据 + 脚本 + 可选资源。如「哔哩哔哩」「央视网」「通用 IPTV」。 |
| 插件仓库（Repository / Subscription） | 一个 JSON 清单，声明自己有哪些插件及插件资源地址。用户添加后可从其安装插件。 |
| 插件清单（plugin.json） | 插件的元数据与能力声明：id、名称、版本、分类、频道、能力列表等。 |
| 能力（capability） | 插件声明实现的方法：`ok` `play` `pause` `togglePlay` `seek` `next` `prev` `fullscreen` `episodes` `playEpisode` 等；未声明则用内核默认逻辑。 |
| 内核（Kernel） | 程序内置的最小能力：默认播放控制/全屏/连播逻辑、工具 API、原生按键桥、WebView 壳。 |
| 工具 API（`__tvTool`） | 内核提供给插件的唯一访问通道：跨域请求、DOM 查询/点击、video 控制、导航、选集上报等。 |
| 沙箱（Sandbox） | 插件脚本的运行环境，与页面/原生作用域隔离。 |

## 3. 存储布局（电视端 `filesDir/`）

```
browser/
  plugins.json                 # 程序持久化的全局状态（见 3.1）
  repositories/                # 订阅源缓存（拉取后的仓库清单快照，便于离线查看/更新检测）
    <repoId>.json
  plugins/
    <pluginId>/
      plugin.json              # 插件清单
      main.js                  # 插件脚本
      assets/...               # 插件独立资源（JSON 数据、片段等）
    <pluginId>.disabled 之类不需要——启停状态存 plugins.json
  userdata/
    <pluginId>/                # 插件用户数据（持久化，更新不覆盖）
      config.json / 自定义数据
  plugin_update/
    <pluginId>.tmp/            # 更新下载临时目录（原子替换用）
```

### 3.1 `plugins.json`（程序唯一持久化状态，第 2 点要求）

```json
{
  "version": 1,
  "repositories": [
    { "id": "repo-xxx", "name": "官方插件仓库", "url": "https://.../browser_plugins.json", "addedAt": 1700000000000, "lastFetchedAt": 0, "lastError": "" }
  ],
  "plugins": [
    {
      "id": "bilibili",
      "repositoryId": "repo-xxx",      // 或 "local"（手动上传安装）
      "sourceUrl": "https://.../bilibili/plugin.json",   // 安装时用的清单地址（更新用）
      "version": "1.0.0",
      "enabled": true,
      "installedAt": 1700000000000,
      "updatedAt": 1700000000000
    }
  ]
}
```

- 只存「我有哪些插件订阅源、装了哪些插件、各自启停与版本」。
- 插件本体在 `browser/plugins/<id>/`，可视为「缓存/安装产物」，缺失或损坏可按 `sourceUrl` 重新拉取。
- **同名 `id` 冲突（已定策略：拒绝静默覆盖，常规做法）**：安装时若 id 已存在——
  - 同仓库且新版本 ≥ 已装版本 → 允许（即正常更新）；
  - 不同仓库/来源 → **拒绝并提示**「该插件已由来源 A 安装（vX），如要改用当前来源请先卸载」，用户可显式选择「切换来源」（旧来源该插件标记 replaced，不再自动更新）；
  - 不做「后装覆盖先装」「版本高者胜」的隐式竞争；加载顺序不决定归属，安装时就确定。

### 3.2 `userdata/<pluginId>/`（用户数据保留）

- 插件可读写自己的用户数据目录（通过工具 API，如 `tool.storage.get/set`），内核存到 `userdata/<pluginId>/`。
- 插件**更新/覆盖**只替换 `plugins/<pluginId>/`，**不动 `userdata/<pluginId>/`**——用户配置（如 Cookie、偏好、上次选集）得以保留。
- 卸载插件时：默认保留 `userdata/<pluginId>/`（可选项「同时删除用户数据」），再次安装可恢复。

## 4. 插件仓库（订阅源，第 3 点）

### 4.1 仓库清单 JSON

```json
{
  "version": 1,
  "name": "示例插件仓库",
  "desc": "...",
  "plugins": [
    {
      "id": "bilibili",
      "name": "哔哩哔哩",
      "version": "1.2.0",
      "desc": "B站网页视频适配",
      "icon": "https://.../bilibili.png",
      "manifest": "bilibili/plugin.json",   // 相对仓库 URL 的 base，或绝对 URL
      "script": "bilibili/main.js",
      "assets": ["bilibili/data.json"]
    }
  ]
}
```

- 用户 Web 端：添加仓库 URL → 刷新 → 展示插件列表（未安装 / 已安装 / 有更新 `version 比较`）→ 勾选安装 / 更新 / 卸载 / 启停。
- 也可直接填**单插件**清单 URL 安装（不经仓库）。
- 同 id 插件来自不同仓库时**不覆盖**：拒绝并提示先卸载或显式切换来源（见 3.1 冲突策略）。
- 仓库拉取失败（网络/超时）保留上次缓存快照并给出错误提示（`lastError`）。
- **不内置官方仓库**（已定）：程序不预置订阅源，用户手动添加；Demo 插件随文档/发布页提供地址。
- **本地安装（已定，两种）**：
  1. **插件包 zip**（推荐主路径）：`plugin.json + main.js + assets/...` 打包成 zip，Web 端上传，解压校验后落 `plugins/<id>/`（`repositoryId: "local"`）；
  2. **单插件清单 URL**：直接填 `plugin.json` 地址（不经仓库清单），内核按清单内 `script`/`assets` 地址下载安装。

### 4.1.1 安全校验规格（本地安装与仓库拉取共用）

- **插件 id 字符集**：`[a-z0-9-_.]`，长度 ≤64，禁止 `.`/`..`/以 `-` 开头（防 `plugins/<id>/` 路径穿越，`id: "../../data"` 直接拒绝）。
- **zip 安装校验**（主路径）：
  1. 条目名规范化（解 `../`、`./`）后**必须仍位于解压目标目录内**（Zip Slip 防护）；
  2. **拒绝符号链接条目**；
  3. 解压总量 ≤20MB、单文件 ≤5MB、条目数 ≤500、压缩比 >100× 的条目拒绝（zip 炸弹防护）；
  4. zip 内必须含合法 `plugin.json`（结构校验同 5 节，id 与 1 规则一致）；
  5. （可选增强）`sha256` 用于**仓库逐文件校验**（下载 manifest/script/assets 时与清单中 sha256 比对）；本地 zip 上传没有完整性锚点（只做结构/大小校验，Web 端显示计算出的摘要供用户核对）——两条路径不混用。
- **仓库清单拉取规格**：清单本体 ≤2MB、插件条目 ≤500（超出截断并提示）；icon URL 仅 https；manifest/script/assets 地址解析相对仓库 base，仅 http/https；拉取超时/大小上限沿用 `HttpFetcher`（8s/8MB 兜底）。
- **安装落盘**：先写 `plugin_update/<id>.tmp/` 全量校验，通过后按 7.3 的原子替换流程进 `plugins/<id>/`。

## 5. 插件清单 `plugin.json` 与能力声明（第 1、2、4 点）

```json
{
  "id": "bilibili",
  "name": "哔哩哔哩",
  "version": "1.2.0",
  "apiVersion": 1,
  "match": ["bilibili.com"],                // 可选：URL 匹配规则（自定义网址打开时，自动判断用哪个插件）
  "categories": [ { "tag": "bili", "name": "哔哩哔哩" } ],
  "channels": [
    { "name": "B站首页", "url": "https://www.bilibili.com", "category": "bili" },
    { "name": "番剧", "url": "https://www.bilibili.com/anime/", "category": "bili" }
  ],
  "capabilities": ["ok", "fullscreen", "episodes", "playEpisode", "next", "prev"],
  "defaults": { "autoNext": true }          // 可选：插件建议的默认行为
}
```

- **一个网站/平台一个插件**；插件自己声明提供哪些**频道**（`channels`）、**分类**（`categories`）、可选**能力**（`capabilities`）。
- **`match`（可选）的用途**：正常从前端频道菜单点频道打开时，WebView 本来就知道「是哪个插件的哪个频道」，**不需要 `match`**。`match` 只用于「**任意网址打开**」或登录后跳转/重定向到新页面时：当前 URL 不来自频道清单，内核要用 `match` 的域名规则判断应该用哪个插件的适配脚本（多个命中时按插件顺序取第一个）。不需要该能力的插件可以不写 `match`，此时任意网址打开只走内核默认逻辑。
- 频道可以带自己的 `options`（如 `loginUrl`、`autoNextSelector`、`js` 场景迁移为插件能力）。
- `version` 语义化版本（`1.2.0`），内核按数值比较判断「有更新」。
- `apiVersion` 为内核契约版本，内核据此兼容。

### 5.1 能力契约（插件脚本 `main.js`）

插件脚本在沙箱中执行，注册声明对象：

```js
window.__tvBrowserPlugin = {           // 或内核注入的 definePlugin(...)
  apiVersion: 1,
  ok: async (ctx) => { await ctx.dom.click('.bpx-player-ctrl-play'); },
  play: async (ctx) => { ... },
  pause: async (ctx) => { ... },
  togglePlay: async (ctx) => { ... },
  seek: async (ctx, delta) => { ... },     // 快进/快退（秒，±10）
  next: async (ctx) => { ... },
  prev: async (ctx) => { ... },
  fullscreen: async (ctx) => { ... },
  pickVideo: (ctx) => {                    // 可选：插件决定哪个才是「主 video」
    return '#bilibili-player video';        // 选择器 / 元素 id / ctx.dom.queryAll 得到的句柄
  },
  episodes: async (ctx) => { return [{ name: '第1集', url: '...' }]; },   // 自绘选集菜单
  playEpisode: async (ctx, ep) => { ... },
  onPageLoaded: async (ctx) => { ... }      // 可选生命周期
};
```

- **能力清单以 `plugin.json` 的 `capabilities` 为准**（原生据此决定是否把该按键/事件派发给插件）；`window.__tvBrowserPlugin` 对象只提供运行时实现。若 capabilities 声明了但对象缺少对应方法 → 视为未实现，回退内核默认并记日志；对象有方法但 capabilities 未声明 → 不调用。
- **未声明的方法 → 内核默认逻辑**（点页面播放按钮→video 兜底、CSS 全屏、按钮文本启发式等）。
- **重握手**：iframe 就绪后插件向内核自报一次实例 id 完成握手，之后内核才受理该 iframe 的能力消息（见 6.1.2 导航生命周期）。
- **`pickVideo`（主 video 判定）**：页面可能有多个 `<video>`（广告、预览、播放器、弹窗视频），内核默认规则是「取面积最大且可见的 video」；插件可通过声明 `pickVideo(ctx)` 覆盖：返回 **CSS 选择器字符串**，或 `ctx.dom.query(selector)` / `ctx.dom.queryAll(selector)` 得到的句柄，内核据此选中主 video 并用于全部 video 控制与事件回调。未声明或返回无效 → 回退内核默认规则。
- 插件方法抛异常/超时：记日志并回退内核默认，不影响播放。
- 工具对象 `ctx`（见 6）是插件访问页面/网络的唯一途径。

### 5.2 一个插件适配多个网站：`ctx` 环境信息 + 按站点路由

插件可以声明多个网站（如 xx1、xx2）的频道，**能力方法不知道「当前在哪个站」也没关系——内核在每次调用时把当前页面环境放进 `ctx.env`**，插件内部按 `env` 路由即可：

```js
// 内核每次调用能力方法时构造的 ctx（示意）：
ctx = {
  env: {
    pageUrl:    'https://www.xx1.com/play/123',   // 当前页面完整真实 URL（含 path/query/hash，随页面跳转/重定向实时更新）
    prevUrl:    'https://www.xx1.com/',           // 上一个页面 URL（首次为空）
    host:       'www.xx1.com',                    // 当前页面域名（解析自 pageUrl）
    plugin:     { id: 'demo-multi', version: '1.0.0' },
    channel:    { name: 'xx1剧场', url: '...', category: 'xx1' },  // 当前频道（从频道菜单打开时有值）
    channelKey: 'xx1-theater',                    // 频道稳定标识（插件自定义或内核按 URL 生成）
    route:      'channel' | 'custom' | 'redirect' // 打开来源：频道点击/任意网址/跳转重定向
  },
  request: ..., dom: ..., video: ..., ...         // 工具 API（见 6.2）
};

// 插件侧：按 env 路由到各站点的实现
window.__tvBrowserPlugin = {
  apiVersion: 1,
  ok: async (ctx) => {
    if (ctx.env.host.includes('xx1.com')) {
      await ctx.dom.click('.xx1-play-btn');
    } else if (ctx.env.host.includes('xx2.com')) {
      await ctx.dom.click('.xx2-play');
    } else {
      throw new Error('unsupported site');        // 回退内核默认逻辑
    }
  },
  pickVideo: (ctx) => {
    if (ctx.env.host.includes('xx2.com')) return '.xx2-player video';
    return null;                                  // null → 内核默认规则（面积最大）
  },
  episodes: async (ctx) => {
    if (ctx.env.host.includes('xx1.com')) {
      var d = await ctx.request('https://api.xx1.com/ep/' + id(ctx));
      return d.json().map(e => ({ name: e.name, url: e.url }));
    }
    return null;                                  // null → 无选集菜单
  }
};
```

**要点**：
- 内核**总是**把 `env.pageUrl/host/prevUrl` 提供给每次调用——`pageUrl` 是**当前页面的完整真实 URL**（含 path/query/hash，页面跳转、重定向、SPA 路由变化后内核同步更新，与 `host` 一起构成完整的路由依据），插件据此知道「现在在哪、该做什么」（例如：列表页 vs 详情页 vs 播放页执行不同逻辑、按 query 里的集数 id 拉选集）；`prevUrl` 用于识别「从哪跳过来的」（如登录回来、从首页进入详情）；这是通用方案，不依赖 `match`；
- 更省事的写法：`plugin.json` 的 `channels[].options` 支持带 **站点标记**（如 `"site": "xx1"`），内核把它放进 `ctx.env.channel.site`，插件按 `ctx.env.channel.site` 分发（比解析 host 更稳）；
- 也可以**干脆拆成两个插件**（`xx1-site`、`xx2-site`），各自声明各自的能力——插件间本来就隔离，这是最干净的组织方式；单插件多站点适合「同一套代码、不同域名选择器」的场合；
- 能力方法对不认识的站点直接 `return null` / `throw`，内核回退默认逻辑，不会影响播放。

## 6. 作用域隔离与工具 API（第 4 点）

目标：插件脚本**不直接持有页面 `window`/`document`**，页面操作与网络请求必须经内核提供的工具完成。

### 6.1 隔离方案

- 插件脚本在**隔离 iframe**（`sandbox="allow-scripts"`，无 `allow-same-origin`，独立 `srcdoc`/blob）运行；**每个插件一个 iframe，插件之间也完全隔离**：不透明源之间浏览器禁止互相访问（DOM/Cookie/定向 postMessage），插件 A 无法触达插件 B 与页面本身。
- 插件对页面/原生的所有操作经 `postMessage` → 内核消息桥 → 原生/页面执行；结果回传。
- **身份校验（不依赖 token）**：
  - 内核为每个合法插件 iframe 在**原生侧登记唯一实例 id**（创建 iframe 时由原生分配并记录）；插件 iframe 收到的工具对象中携带该 id（由内核拼接 srcdoc 时写入，仅用于自报身份）；消息桥收到消息时**自报 id 必须与原生登记一致**才受理，非法 iframe/伪造 id 一律丢弃。
  - **明确降级声明（残余风险，如实记录）**：主页面脚本与内核桥同处一个 JS realm，理论上可以监听 `message` 事件、读取 iframe 元素的 `srcdoc` 属性，从而看到自报 id 与过境消息内容；但消息中的 id 会被原生登记表校验，且**原生侧为每个工具调用强制校验「调用方 iframe 是否为本插件实例 + 参数合法性 + 限流配额」**，因此页面即使伪造消息也只能冒用**当前页面上真实存在的插件实例**的身份做它本来就有权做的事（该插件实例本身的工具权限），不能越权访问其它插件、不能绕过限流/SSRF 校验、不能扩大参数白名单。页面本来就在内核桥的执行环境里（当前注入式实现同样如此），此残余风险不高于现状。
  - **token 不存在**：本设计**不引入任何注入到页面 realm 的密钥**；安全性由「原生侧登记 + id 自报校验 + 参数白名单 + 限流」保证，而非「插件看不到的 token」。任何需要秘密的机制（如未来加签名）都必须把秘密保存在原生侧，永不进入页面 realm / srcdoc / 消息载荷。
- **原生 `JavascriptInterface` 的事实约束（如实描述）**：`addJavascriptInterface` 会注入到该 WebView 的**所有 frame（含沙箱 iframe）**——「不注入沙箱 iframe」在同 WebView 内嵌 iframe 方案下**做不到**。替代措施：
  - 原生桥（`__tvNativeRequest`/`__tvNativeTouch` 等）内部**自行校验协议白名单、SSRF 公网校验与限流**：并发 ≤4；**`addJavascriptInterface` 直调路径不带 frame 身份，原生侧无法按插件归属，只能做全局限频（如 ≤30 次/分钟）**。**每插件限频仅在带自报 id 的内核 postMessage 桥路径生效**。文档与实现均不得把直调路径写成「每插件限频」。恶意插件即使绕过内核桥直调原生桥，也拿不到超出白名单/配额的能力（全局配额兜底）。
  - 沙箱 iframe 中不注册任何**新的**高权限桥；现有页面内桥只服务内核默认逻辑（与现状一致）。
  - 若实施阶段发现需要彻底隔离，可升级为「插件专用隐藏 WebView」（独立渲染实例，天然不与页面共享桥），作为二期强化项。
- 原生侧对每个插件调用做参数校验（URL 仅 http/https、请求走 `HttpFetcher` 的公网 SSRF 校验、DOM 操作限当前页面）。
- **选择器注入面（硬规则）**：选择器必须以 **JSON 数据参数**传递（原生侧用 `JSONObject.quote`/JSON 序列化后走数据通道交由 `document.querySelector` 执行），**绝不拼接进页面 JS 字符串**（否则选择器中的 `'`/`\` 可逃逸成页面 realm 的 JS 注入）。同时恢复字符白名单：选择器 ≤256 字符，禁止 `"`、`'`、`\`、`<`、`>`、`\r`、`\n`。
- **ctx 与 token 无关**：`ctx` 工具对象由内核在 iframe 内构造（拼接 srcdoc 时生成），插件只能调用其方法；**禁止把任何秘密存为 ctx 的属性**（`Object.getOwnPropertyNames(ctx)`/Symbol 键可枚举自有属性，属性存储即泄漏）——本设计因此不在 ctx 上放任何秘密（见上，无 token）。

### 6.1.1 Cookie 与网络请求的安全边界

- **删除 `ctx.cookie.get`**（原 6.2 可选项取消）：WebView `CookieManager` 读出的 Cookie **不含 HttpOnly 限制**，允许插件读 Cookie 等于允许插件窃取用户已登录站点的会话凭据（配合 `ctx.request` 可直接外传）。
- **`ctx.request` 是否附带 Cookie（明确规则）**：
  - 仅当请求 URL 与**当前频道/`loginUrl` 同注册域**（eTLD+1 相同，如 `bilibili.com`；eTLD+1 判定内置 PublicSuffixList 处理 `co.uk`/`github.io` 等）**或命中 `plugin.json` 的 `domains[]` 显式声明**时，原生侧自动附加该域的 WebView Cookie（供调用平台接口拉选集/详情等登录态接口）；
  - 其它域一律**不附带 Cookie**（纯匿名请求），防止插件冒用登录态访问第三方站。
  - `domains[]` 同时用于 `ctx.navigate` 与 `ctx.request` 的 Cookie 授权域（跨域 API 如 `api.y.com` 需显式列入）。
  - 该规则写入威胁模型：插件对「声明域」内的接口拥有与页面等价的登录态调用能力（这是插件适配平台 API 的必要能力）；对其它域仅是匿名 HTTP 客户端。
- `ctx.navigate` 仅允许跳转到**当前注册域或该插件 `plugin.json` 显式声明的域名集合**（防钓鱼收集遥控器输入）；`plugin.json` 可选字段 `domains: ["xx1.com", "api.xx1.com"]`。
- `ctx.dom.wait` 并发 ≤4、`timeoutMs` 上限 30s；`ctx.storage` 每插件 ≤1MB、全部插件总量 ≤16MB（超限返回错误，不静默丢弃）；`ctx.log` 环形缓冲 ≤200 条。
- `ctx.request` 的 SSRF 校验存在 DNS rebinding TOCTOU 残余风险（校验与连接两次解析 DNS 之间可被 rebinding 穿透私网）——如实记录为已知残余风险（局域网威胁模型下可接受；后续可改为「解析 IP 直连」彻底消除）。

### 6.1.2 iframe 生命周期（导航代数 nav epoch，落地关键）

- **iframe 随页面导航整体销毁**：沙箱 iframe 在主页面 DOM 内，`loadUrl`/跳转/SPA 整页导航后 iframe 连同插件运行时状态、未 resolve 的 Promise 全部消失。内核采用**导航代数（nav epoch）**机制：
  1. 内核维护 `epoch`（每次 `loadUrl`/整页导航完成递增；每个插件 iframe 创建时绑定当前 epoch）；
  2. 所有在途工具调用**绑定发起时的 epoch**；导航发生（新 epoch 开始）时，旧 epoch 的在途调用**立即失败**（Promise reject `navigation-interrupted`），内核桥不再受理旧 epoch 的消息；
  3. `onPageFinished`：按当前 URL 懒注入相关插件 iframe（见下）→ 重握手 → 重放 `onPageLoaded(ctx)`；
  4. 页面内 SPA 路由变化（不触发 onPageFinished）不销毁 iframe，仅更新 `ctx.env`（pageUrl/prevUrl）。
- **同渲染进程边界（如实声明）**：沙箱 iframe 与主页面同属一个 WebView 渲染进程，插件脚本**死循环/同步长任务会冻结整个渲染进程**（含视频 UI 与按键响应），无法单独杀 frame。缓解：内核桥对每个能力调用整体超时（默认 5s，无响应回退内核默认逻辑并记日志）；插件开发文档警告避免长同步循环；此为已声明残余风险。
- **按键延迟（如实声明）**：插件声明的按键路径为 原生→evaluateJavascript→iframe postMessage→插件 async→回传→内核执行，约 4 跳（低端电视单次 100~300ms）。缓解：**未声明能力的键走内核默认的同帧直调路径（现有 `window.__tvBrowser.*` 内联实现，不经 postMessage）**；只有插件声明的能力才走沙箱往返；高频操作（seek）允许插件返回「选择器/策略」由内核同帧执行（后续优化项）。
- **主页面不暴露插件分发接口**：重构后主页面 realm **不再有** `window.__tvBrowserPlugin` 或任何插件能力分发对象（现有注入式实现的 `window.__tvBrowserPlugin` 钩子随内置功能一并移除）；内核**禁止**在主页面 eval 任何来自插件/页面的字符串——DOM 操作全部通过受控句柄，选择器作为 JSON 数据参数传递（`JSONObject.quote` 序列化，绝不拼接进 JS 源码）并经过字符白名单（见 6.1）；页面脚本无法劫持插件能力。（注：沙箱 iframe 默认禁 autoplay 无碍——视频在主页面播放，插件只通过 `ctx.video()` 控制主页面 video。）

### 6.1.3 懒注入与多插件仲裁

- **懒注入（性能硬约束）**：每次页面加载**只注入与当前 URL 相关的插件**——命中规则：当前频道归属的插件（频道点击时已知）+ `match` 命中当前 URL 的插件，**同时最多 1~2 个**；其余插件不进入页面（电视低端盒子内存/CPU 不可接受每页注入全部插件）。
- **多插件同频道/同域仲裁（定死规则）**：
  - 顺序 = `plugins.json` 的 `plugins[]` 数组序（即安装序）；
  - 同一频道 URL 被多个插件声明 → **数组序第一个生效**，Web「插件管理」端展示冲突提示，允许用户**手动调整插件顺序**（拖动排序写回 plugins.json）；
  - `match` 多命中（任意网址打开）→ 同样按数组序取第一个；
  - 同一插件内频道去重按 URL 归一化（trim + 去尾部 /），重复条目取第一个。

### 6.2 工具 API 清单（`ctx`）

| 工具 | 作用 |
|---|---|
| `ctx.request(url, opts)` | 跨域 HTTP（method/headers/body/timeout），Promise → `{ok,status,body,text(),json()}`；走原生 `HttpFetcher`（SSRF 公网校验/重定向/gzip/超时；并发 ≤4；经内核 postMessage 桥：每插件限频 ≤30 次/分钟；直调原生桥：仅全局限频） |
| `ctx.dom.query(selector)` / `queryAll(selector)` | 查询当前页面元素（返回受控句柄/描述） |
| `ctx.dom.click(selector)` / `dom.text(selector)` / `dom.attr(selector,name)` | 点击/取文本/取属性 |
| `ctx.dom.wait(selector, timeoutMs)` | 等待元素出现 |
| `ctx.video()` | 获取当前主 video 的控制句柄：`play/pause/seek(delta)/currentTime/duration/paused/ended` + 事件订阅；主 video 由插件 `pickVideo` 决定（未声明走内核默认「面积最大可见」） |
| `ctx.navigate(url)` | 页面内跳转（仅 http/https） |
| `ctx.episodes.set(list)` | 上报选集列表给原生「自绘选集菜单」 |
| `ctx.storage.get(key)` / `set(key, value)` | 插件用户数据持久化（`userdata/<pluginId>/`；每插件 ≤1MB） |
| `ctx.log(...)` | 调试日志（Web 端可查看；环形缓冲 ≤200 条） |

> 注：**无 `ctx.cookie.get`**（Cookie 读取会话凭据，已删除，见 6.1.1）；`ctx.request` 的 Cookie 附带规则见 6.1.1。

- 所有工具调用均**异步 Promise** + 超时；插件无法绕过工具直接拿 `document`。
- 工具调用由内核桥转发到原生执行（原生侧校验参数/限流，见 6.1）；插件代码里只写 `ctx.xxx(...)`。
- `ctx.env` 在**每次能力方法调用与每次页面加载完成（onPageLoaded）时重建**：页面跳转/重定向/SPA 路由变化后，`pageUrl/prevUrl/host` 都是最新的真实值。
- 工具返回的 DOM 句柄是「不透明句柄」（如 `{__handle: 'h1'}`），后续操作需带句柄（`ctx.dom.click(handle)` / `ctx.dom.text(handle)` 同样接受句柄），避免把页面对象暴露给插件。
- **句柄生命周期**：句柄绑定「元素快照（定位信息 + 生成时的 selector）」；SPA 重渲染/换源导致句柄悬空时，内核**按原始 selector 自动重解析一次**，仍失败则该句柄报错（插件应重新 query），不影响其它工具。
- **Chrome 83 基线（电视 WebView = com.android.webview 83.0.4103.120）**：插件脚本与工具对象**不依赖**以下 API（沙箱内不可用/受限）：`crypto.randomUUID`（Chrome 92+，用 `ctx.uuid()` 替代）、不透明源 iframe 的 `localStorage`/`sessionStorage`（直接抛 SecurityError，持久化一律走 `ctx.storage`）、`structuredClone`（Chrome 98+）、顶层 `await`。以上列入插件开发文档「禁用 API 清单」。

## 7. 更新与覆盖（第 3、4 点，重点规划）

1. **版本声明**：插件 `plugin.json` 有 `version`（语义化版本），仓库清单也列 `version`。内核比较 `仓库 version > 本地 version` 判定「有更新」（同版本视为无更新，可强制重装）。
2. **检查更新**：Web 端「检查更新」→ 逐个仓库拉清单 → 对已安装插件比较版本 → 列出可更新项；支持全选更新。
3. **下载与原子覆盖（含崩溃恢复）**：
   - 下载到 `plugin_update/<id>.tmp/`（清单 + 脚本 + 资源，逐个校验成功）→ 校验通过后替换 `plugins/<id>/`；
   - **Android 上目录 rename 的实际情况**：`rename()` 到已存在非空目录会失败，实际流程为三步——`plugins/<id>` → `plugins/<id>.bak`；`plugin_update/<id>.tmp` → `plugins/<id>`；成功后删除 `.bak`。中间窗口插件目录缺失：**加载侧（BrowserActivity）以 `plugins.json` 的记录为准**，若发现目录缺失/损坏则当「插件暂不可用」回退内核默认逻辑，不崩溃；
   - **启动恢复扫描**：内核启动时扫描 `plugins/` 下孤儿 `.bak`/`.tmp`——`.bak` 存在且 `<id>` 缺失 → 回滚恢复（bak → id）；**`.bak` 与 `<id>` 同时存在**（步骤 2 成功后、步骤 3 删除前崩溃）→ 直接删除 `.bak`；`.tmp` 残留 → 直接清理；
   - 替换**不动 `userdata/<id>/`**（用户配置保留）；
   - 清单里删掉的文件/资源在下发版本中不再存在则随目录替换消失（新版本为准）；
   - 下载失败/校验失败：保持旧版本可用，记录错误；`updatedAt` 不变。
   - **plugins.json 并发写**：所有安装/更新/启停/卸载/排序接口与仓库快照写回**全程持同一把锁**（`synchronized`）做 read-modify-write，落盘沿用 tmp+rename 原子写（与 browser_menu 同模式）。
4. **版本约束与降级运行**：`apiVersion` 不兼容（内核不支持）→ **不整体禁用**：Web 端给出「该插件需内核 API vX 适配，已回退内核默认播放」的降级提示，插件脚本不注入（其频道数据仍生效，能力全部走内核默认）；内核支持**当前与前一个 apiVersion（N-1 兼容层）**；`minKernel` 可选字段。
5. **用户数据失效策略（已定三层）**：
   - 默认：更新只替换 `plugins/<id>/`，`userdata/<id>/` 保留（插件应防御性读取，字段缺失有默认值）；
   - 可选：插件声明 `migrations: [{ from: "1.x", run: "migrate.js" }]`，内核在更新后首次加载按版本顺序在**专用隐藏 WebView**（无页面导航、不会被页面加载打断）中执行迁移（仅可访问该插件自己的 storage），完成后落完成标记（`userdata/<id>/migrated_<version>`），避免「迁移到一半被导航打断」；
   - 失效清理：卸载默认保留 userdata、可勾选删除；Web 插件管理提供每插件「清除该插件数据」；新版本声明 `minUserdataVersion` 与本地数据版本不符且无迁移脚本 → 提示用户「插件结构已变化，是否重置该插件数据」。
6. **离线**：已安装插件缓存本地可用；刷新仓库失败保留旧清单快照，仍可看到已安装插件。
7. **同 id 跨来源**：仓库 A 的 `bilibili` 已装 → 安装仓库 B 的 `bilibili` → **拒绝并提示切换来源**（见 3.1 冲突策略；不静默覆盖）；卸载只删本地（不影响仓库）。

## 8. 现有内置功能迁移（第 2 点：全部移除）

程序里彻底删除：
- `browser_channels.json`（808 频道 + 10 影视种子）→ 迁移为**内置 Demo 插件**的资产（如 `demo-channels-cn` 插件，或随官方插件仓库发布），不再内置到代码。
- `page_browser.js` 的「频道/自定义配置」视图与自定义配置 JSON 编辑/上传/导出 → 改为 Web 端「插件管理」视图（仓库源/插件列表/安装更新启停/本地安装）+ 播放器页。
- **Cookie 登录态（已定）**：采用 WebView 天然记录——`CookieManager` 持久化 + `onPause` flush 已在内核；插件只需在频道声明 `loginUrl`，用户经 Web「登录」按钮打开登录页，登录后 Cookie 天然保存、同域自动携带；**删除手工「Cookie 同步」导入**；保留通用「清除登录态」（`/browser/cookieClear`）作为用户清理手段；登录期间临时开启三方 Cookie（`updateLoginMode`）保留在内核。
- `BrowserActivity` 内置的全屏/自动播放/连播默认逻辑 → 收进**内核默认逻辑**（插件未声明能力时使用），但默认逻辑本身也作为「内核能力」保留（不是频道数据）。
- `BrowserRequestProcesser` 的 `/browser/menu|open|cookie|cookieClear` 菜单管理部分 → 改为插件管理接口（`/browser/plugins/*`、`/browser/repos/*`）。

**保留的资料**（不进程序，只写进插件开发文档 `docs/browser-plugin-docs.md`）：
- 各视频网站已调研的全屏按钮/播放器容器选择器（央视网 `#_video_player` / `#player_fullscreen_player`、B站 `#bilibili-player-wrap` / `.bpx-player-ctrl-full`、爱奇艺 `#video` / `playerButtons_fullScreenBtn__R0GRr`、腾讯 `.txp_btn_fullscreen` / `.txp_videos_container`、优酷 `#ykPlayer` / `kui-toplayer-quanping`、芒果 `#mgtv-player-wrap` 等）。
- utao 的适配思路摘要（CSS 全屏 `.utv-video-full`、平台脚本 `_ctrlx.ok()` 点播放按钮、选集 API 抓取如 B站 bangumi `ep/list`、央视 DOM 列表）、跨域的选来源网址等。
- 开发文档写成「如何写一个插件」教程 + API 参考 + 示例。

## 9. Demo 插件（必须提供，第 4 点）

随程序或官方仓库提供的 Demo：
1. **demo-channels**（纯数据插件）：`plugin.json` 声明频道/分类，无脚本——演示「只声明频道/分类」。
2. **demo-bilibili**（脚本插件）：声明 B站频道 + `ok()`/`fullscreen()`/`episodes()`（用 `ctx.request` 调 B站接口）/`playEpisode()`——演示能力声明 + 跨域请求 + 选集菜单。
3. **demo-generic**（通用插件）：用内置通用选择器（播放按钮、全屏按钮文本启发式、video 兜底）实现 `ok/play/pause/seek/next/prev`——演示「部分声明 + 其余回退内核默认」。

## 10. 实施拆分（确认后执行）

1. 内核：插件管理器（`plugins.json`、`plugins/<id>/`、`userdata/<id>/`、原子覆盖、版本比较、订阅源拉取）；接口 `/browser/repos`（增删/刷新）、`/browser/plugins`（安装/更新/卸载/启停/列表）、`/browser/installLocal`。
2. 沙箱运行时 + 工具 API 桥（iframe 沙箱、`__tvTool` 工具集、DOM/video 句柄、request 桥、storage、episodes 上报）。
3. 合并已启用插件的 categories/channels → Web 频道视图与电视端抽屉（原 `browser_channels.json` 逻辑移除）。
4. 自绘选集菜单（抽屉「选集」分区，插件 `episodes()` 上报、`playEpisode` 切换）。
5. Web「插件管理」页（订阅源、插件列表、安装/更新/启停/卸载、本地插件、更新检测）。
6. Demo 插件 + 插件开发文档（含已调研的各网站资料；现有内部 selector 资料写入文档，不进程序）。

## 11. 已确认的决策记录（本版全部拍板）

| # | 决策 | 结论 |
|---|---|---|
| D1 | 沙箱与隔离 | 插件跑在独立不透明源 iframe（`sandbox="allow-scripts"`），**插件之间也完全隔离**；只能经程序提供的工具 API（postMessage 桥）访问页面/原生/网络。防护（修订版）：原生侧登记插件 iframe 实例 id、消息自报 id 与登记一致才受理；**不引入注入页面的 token**（属性存储可被枚举泄漏，秘密只能存原生侧）；`addJavascriptInterface` 会注入所有 frame（如实接受），原生桥内部自行校验协议白名单 + SSRF + 限流/并发（**直调路径只能全局限频；每插件限频仅在带 id 的内核 postMessage 桥生效**）；选择器以 JSON 数据参数传递 + 字符白名单；参数长度上限；主页面 realm 与内核桥同 realm 的窃听/伪造为已声明残余风险（不高于现状注入式实现）。 |
| D2 | 工具 API 首批 | `request` / `dom(query, queryAll, click, text, attr, wait)` / `video` / `navigate` / `episodes.set` / `storage` / `log`（实施前可增删）。 |
| D3 | 主 video 判定 | 内核默认「面积最大且可见的 video」；插件可声明 `pickVideo(ctx)` 自行返回选择器或句柄来指定主 video，未声明/无效回退默认。 |
| D4 | Cookie 登录态 | WebView 天然记录（`CookieManager` 持久化 + flush）；插件频道声明 `loginUrl` + Web「登录」按钮；**删除**手工 Cookie 同步导入；保留通用「清除登录态」；登录期间临时开三方 Cookie 留在内核。 |
| D5 | 插件仓库 | **不内置**官方订阅源，用户手动添加仓库 URL；支持插件包 zip 上传（主）与单插件清单 URL（辅）本地安装。 |
| D6 | 同 id 冲突 | 不静默覆盖：同仓库同源且新版本更高 → 更新；跨来源 → 拒绝并提示，用户可显式「切换来源」。 |
| D7 | 用户数据 | `userdata/<id>/` 更新不覆盖；可选 `migrations` 沙箱内迁移；失效清理（卸载可选删、每插件「清除数据」、`minUserdataVersion` 不符提示重置）。 |
| D8 | 现有内置功能 | 全部移除（`browser_channels.json` 频道/分类种子、自定义配置视图、内置适配逻辑 → 迁入内核最小默认能力与 Demo 插件）；调研资料写进插件开发文档，不进程序。 |
| D9 | 命名 | 功能菜单名「网页视频」；插件清单 `plugin.json`，插件脚本 `main.js`，仓库清单见 4.1。 |
| D10 | `match` 字段 | 可选。频道菜单点击打开时插件已知，无需匹配；仅在「任意网址打开」或跳转/重定向到新页面时，按 `match` 域名规则选插件适配，未写 `match` 的插件只走内核默认逻辑。 |
| D11 | 单插件多站点路由 | 内核每次调用能力方法时提供 `ctx.env`（**pageUrl=当前真实完整 URL 实时更新、prevUrl、host**、channel{name,url,category,options.site}、channelKey、route）；插件按 env 分发实现；`channels[].options.site` 可带站点标记进 `ctx.env.channel.site`；也可拆多个插件。能力对不认识站点返回 null/throw 回退内核默认。 |

> 后续：确认本版文档后，输出实现计划（第 10 节 6 步拆分）并实施。

## 12. 已声明残余风险与边界（如实记录，不隐瞒）

| # | 风险 | 说明 | 缓解 |
|---|---|---|---|
| R1 | 主页面 realm 与内核桥同 realm | 页面脚本可监听 message、读 iframe srcdoc，看到自报 id 与过境消息 | 原生登记表校验 id；伪造消息只能冒用**当前页面已注入的插件实例（懒注入最多 2 个）**的身份，无法访问其它插件数据，也绕不过白名单/限流/SSRF |
| R2 | addJavascriptInterface 注入所有 frame | 沙箱 iframe 内也可见 `__tvNativeRequest` 等桥 | 原生桥内部白名单/SSRF/并发 ≤4 与**全局限频**（直调无法按插件归属）；每插件限频经内核桥；二期可升级独立插件 WebView |
| R3 | DNS rebinding TOCTOU | request 校验与连接两次 DNS 解析间可穿透私网 | 已知残余；局域网威胁模型可接受；后续可解析 IP 直连 |
| R4 | 同渲染进程冻结 | 插件死循环冻结整个渲染进程（含视频 UI） | 能力调用 5s 超时回退默认；插件文档警告；无法单独杀 frame |
| R5 | cookieClear 非 root Path Cookie | 现有 /browser/cookieClear 删不掉带 Path=/foo 的 Cookie | 现状如此，注释说明 |
| R6 | iframe 随导航销毁 | 每次导航 iframe 与运行时状态消失 | nav epoch + onPageFinished 重注入重握手（6.1.2） |
