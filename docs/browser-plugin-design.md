> **历史文档（已废弃）**：整体设计已由 `docs/browser-plugin-quickjs-design.md`（QuickJS 全新设计）取代；保留本文仅作决策过程/调试细节参考，不再作为实施依据。

> ⚠️ 运行时部分已被 `docs/browser-plugin-quickjs-design.md`（全面 QuickJS 版）取代；本文件保留作为设计决策与安全审查历史记录。

# 网页视频「插件体系」整体设计（已定稿）

> 状态：**已定稿**（2026-12-28；按第 10 节 6 步实施）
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
| 能力（capability） | 插件声明实现的方法：`ok` `play` `pause` `togglePlay` `seek` `next` `prev` `fullscreen` `episodes` `playEpisode` `qualities` `setQuality` 等；未声明则用内核默认逻辑（清晰度默认逻辑=不提供分区）。 |
| 内核（Kernel） | 程序内置的最小能力：默认播放控制/全屏/连播逻辑、工具 API、原生按键桥、WebView 壳。 |
| 工具 API（`__tvTool`） | 内核提供给插件的唯一访问通道：跨域请求、DOM 查询/点击、video 控制、导航、选集/清晰度上报等。 |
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
  - 同仓库且仓库版本 > 已装版本 → 允许（即正常更新）；同版本按 7.1 视为无更新，不提供强制重装（先卸载再安装）；
  - 不同仓库/来源 → **拒绝并提示**「该插件已由来源 A 安装（vX），如要改用当前来源请先卸载」，用户可显式选择「切换来源」：直接覆盖安装记录（`repositoryId`/`sourceUrl` 改为新来源，版本/更新时间更新），此后只有新来源可更新该插件，旧来源不再参与；
  - 不做「后装覆盖先装」「版本高者胜」的隐式竞争；加载顺序不决定归属，安装时就确定。

### 3.2 `userdata/<pluginId>/`（用户数据保留）

- 插件可读写自己的用户数据目录（通过工具 API，如 `tool.storage.get/set`），内核存到 `userdata/<pluginId>/`。
- 插件**更新/覆盖**只替换 `plugins/<pluginId>/`，**不动 `userdata/<pluginId>/`**——用户配置（如 Cookie、偏好、上次选集）得以保留。
- 卸载插件时：`/browser/plugins` 的卸载请求带 `deleteData` 参数（默认 `false`，保留 `userdata/<pluginId>/`）；Web 端提供「同时删除用户数据」勾选框（默认不勾）；保留的数据在重新安装后可直接恢复。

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
      "manifest": "bilibili/plugin.json",   // 相对仓库 URL 解析；也接受绝对 http(s) URL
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
- **不内置官方仓库**：程序不预置任何订阅源，用户手动添加仓库 URL 或本地安装；Demo 插件源码与可直接上传的 zip 放在仓库 `docs/demo-plugins/`（不随 APK 内置、不提供官方仓库地址）。
- **本地安装（两条路径都提供）**：
  1. **插件包 zip**（主路径）：`plugin.json + main.js + assets/...` 打包成 zip，Web 端上传，解压校验后落 `plugins/<id>/`（`repositoryId: "local"`）；
  2. **单插件清单 URL**：直接填 `plugin.json` 地址（不经仓库清单），内核按清单内 `script`/`assets` 地址下载安装。

### 4.1.1 安全校验规格（本地安装与仓库拉取共用）

- **插件 id 字符集**：`[a-z0-9-_.]`，长度 ≤64，禁止 `.`/`..`/以 `-` 开头（防 `plugins/<id>/` 路径穿越，`id: "../../data"` 直接拒绝）。
- **zip 安装校验**（主路径）：
  1. 条目名规范化（解 `../`、`./`）后**必须仍位于解压目标目录内**（Zip Slip 防护）；
  2. **拒绝符号链接条目**；
  3. 解压总量 ≤20MB、单文件 ≤5MB、条目数 ≤500、压缩比 >100× 的条目拒绝（zip 炸弹防护）；
  4. zip 内必须含合法 `plugin.json`（结构校验同 5 节，id 与 1 规则一致）；
  5. **完整性**：本期不实现 `sha256` 字段校验（仓库清单与 `plugin.json` 不定义 `sha256`；仓库下载依赖 HTTPS 传输完整性）；本地 zip 上传只做结构/大小校验，并在 Web 端显示计算出的 SHA-256 摘要供用户核对。
- **仓库清单拉取规格**：清单本体 ≤2MB、插件条目 ≤500（超出截断并提示）；icon URL 仅 https；manifest/script/assets 地址解析相对仓库 base，仅 http/https；拉取超时/大小上限沿用 `HttpFetcher`（8s/8MB 兜底）。
- **安装落盘**：先写 `plugin_update/<id>.tmp/` 全量校验，通过后按 7.3 的原子替换流程进 `plugins/<id>/`。

## 5. 插件清单 `plugin.json` 与能力声明（第 1、2、4 点）

```json
{
  "id": "bilibili",
  "name": "哔哩哔哩",
  "version": "1.2.0",
  "apiVersion": 1,
  "categories": [ { "tag": "bili", "name": "哔哩哔哩" } ],
  "channels": [
    { "name": "B站首页", "url": "https://www.bilibili.com", "category": "bili" },
    { "name": "番剧", "url": "https://www.bilibili.com/anime/", "category": "bili" }
  ],
  "capabilities": ["ok", "fullscreen", "episodes", "playEpisode", "qualities", "setQuality", "next", "prev"],
  "defaults": { "autoNext": true }          // 可选字段；autoNext 缺省 true（/browser/open 显式传 autoNext 时以传参为准）
}
```

- **一个网站/平台一个插件**；插件自己声明提供哪些**频道**（`channels`）、**分类**（`categories`）、可选**能力**（`capabilities`）。
- **不设 `match` 字段、不做多插件仲裁**：插件只通过它声明的频道进入——点频道时内核已经知道归属插件，**只注入该插件一个 iframe**，并在整个页面会话内保持（页面跳转/重定向到其它域名也仍是它，见 6.1.3）；「任意网址打开」功能已删除（有插件扩展后不再需要）。
- 频道可以带自己的 `options`（固定支持三个字段：`site`、`loginUrl`、`autoNextSelector`；旧 `js` 自定义脚本场景不再支持，由插件能力替代）。
- `version` 语义化版本（`1.2.0`），内核按数值比较判断「有更新」。
- `apiVersion` 为内核契约版本，内核据此兼容。

### 5.1 能力契约（插件脚本 `main.js`）

插件脚本在沙箱中执行，注册声明对象：

```js
window.__tvBrowserPlugin = {           // 插件脚本唯一注册方式（内核不提供 definePlugin 等其它入口）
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
  episodes: async (ctx) => { return [{ name: '第1集', url: '...' }]; },   // 自绘选集菜单（也可用 ctx.episodes.set 主动推送/更新）
  playEpisode: async (ctx, ep) => { ... },
  qualities: async (ctx) => { return [{ name: '1080P 蓝光' }, { name: '720P' }]; },  // 自绘清晰度分区（也可用 ctx.qualities.set 主动推送/更新）
  setQuality: async (ctx, index) => { ... },   // 用户在抽屉选中清晰度后由内核回调，插件用 ctx.dom 完成页面切换并重报高亮
  onPageLoaded: async (ctx) => { ... }      // 可选生命周期
};
```

- **能力清单以 `plugin.json` 的 `capabilities` 为准**（原生据此决定是否把该按键/事件派发给插件）；`window.__tvBrowserPlugin` 对象只提供运行时实现。若 capabilities 声明了但对象缺少对应方法 → 视为未实现，回退内核默认并记日志；对象有方法但 capabilities 未声明 → 不调用。
- **未声明的方法 → 内核默认逻辑**（点页面播放按钮→video 兜底、CSS 全屏、按钮文本启发式等）。
- **重握手**：iframe 就绪后插件向内核自报一次实例 id 完成握手，之后内核才受理该 iframe 的能力消息（见 6.1.2 导航生命周期）。
- **`episodes`/`playEpisode`（选集）**：插件用 `ctx.episodes.set(list)` 上报选集列表（`list` 为 `[{name, url}]`，≤200 项、`name` ≤64 字符、`url` ≤2048 字符；超限拒绝整次调用并返回错误、不静默截断），或实现 `episodes(ctx)` 供内核拉取——**抽屉在某个 nav epoch 内首次打开且尚无上报数据时，内核调用一次 `episodes(ctx)` 拉取；push 与 pull 谁先到以谁为准**（两通道同构规则，qualities 相同）；整页导航后上报数据清空（见 6.1.2）。用户在抽屉选中某集后内核回调 `playEpisode(ctx, ep)`（`ep` 为上报列表中的该项）。
- **`qualities`/`setQuality`（清晰度）**：插件用 `ctx.qualities.set(list, currentIndex)` 上报清晰度选项与当前项（`list` 为 `[{name}]`，≤50 项、`name` ≤64 字符；超限拒绝整次调用并返回错误、不静默截断；也可实现 `qualities(ctx)` 供内核拉取——规则与 episodes 相同：某 nav epoch 内抽屉首次打开且尚无上报数据时调用一次，push/pull 先到者生效；网络自动降档后可再次 set 更新高亮）；电视端抽屉出现「清晰度」分区（仅插件上报/可拉取到列表时显示）。用户选中某项后内核回调 `setQuality(ctx, index)`（`index` 以选择瞬间已上报列表为准；插件重报后旧 index 作废），插件自行用 `ctx.dom` 点击页面清晰度菜单完成切换。**内核默认逻辑不做清晰度启发式**（各站菜单结构差异大，启发式不可靠；未适配时不显示该分区）。
- **「打开页面自动设置清晰度」由插件实现**（内核不代劳、无 `defaults.quality` 之类声明字段）：推荐模式——用户在抽屉选过清晰度后，插件用 `ctx.storage` 记住该选择；下次 `onPageLoaded` 时插件用 `ctx.dom.wait` 等到清晰度菜单出现，执行自己的切换逻辑（等价于调用自身的 setQuality 实现），完成后 `ctx.qualities.set` 上报实际生效的高亮项。用户本次主动选择永远优先于自动设置。
- **`pickVideo`（主 video 判定）**：页面可能有多个 `<video>`（广告、预览、播放器、弹窗视频），内核默认规则是「取面积最大且可见的 video」；插件可通过声明 `pickVideo(ctx)` 覆盖：返回 **CSS 选择器字符串**，或 `ctx.dom.query(selector)` / `ctx.dom.queryAll(selector)` 得到的句柄，内核据此选中主 video 并用于全部 video 控制与事件回调。未声明或返回无效 → 回退内核默认规则。
- 插件方法抛异常/超时：记日志并回退内核默认，不影响播放。
- 工具对象 `ctx`（见 6）是插件访问页面/网络的唯一途径。

### 5.2 一个插件适配多个网站：`ctx` 环境信息 + 按站点路由

插件可以声明多个网站（如 xx1、xx2）的频道，**能力方法不知道「当前在哪个站」也没关系——内核在每次调用时把当前页面环境放进 `ctx.env`**，插件内部按 `env` 路由即可：

```js
// 内核每次调用能力方法时构造的 ctx（示意）：
ctx = {
  env: {
    pageUrl:    'https://www.xx1.com/play/123',   // 声明域内为当前页面完整真实 URL（含 path/query/hash，随页面跳转/重定向实时更新）；声明域外（如跳到 accounts.xx3.com 的登录页）脱敏为 'https://accounts.xx3.com/'（见 6.1.3）
    prevUrl:    'https://www.xx1.com/',           // 上一个页面 URL（首次为空）；声明域外同样脱敏为 scheme://host/
    host:       'www.xx1.com',                    // 当前页面域名（解析自 pageUrl）
    plugin:     { id: 'demo-multi', version: '1.0.0' },
    channel:    { name: 'xx1剧场', url: '...', category: 'xx1' },  // 当前频道（插件只经由频道打开，始终有值；会话内固定，跳转后不变）
    channelKey: 'demo-multi:https://www.xx1.com/theater'  // 频道稳定标识：内核按「插件id + ':' + 归一化频道URL」生成（会话内固定、跨会话稳定）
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
- 内核**总是**把 `env.pageUrl/host/prevUrl` 提供给每次调用——`pageUrl` 在**声明域内**是**当前页面的完整真实 URL**（含 path/query/hash，页面跳转、重定向、SPA 路由变化后内核同步更新，与 `host` 一起构成完整的路由依据；**声明域外脱敏为 `scheme://host/`，见 6.1.3**），插件据此知道「现在在哪、该做什么」（例如：列表页 vs 详情页 vs 播放页执行不同逻辑、按 query 里的集数 id 拉选集）；`prevUrl` 用于识别「从哪跳过来的」（如登录回来、从首页进入详情）；内核始终只注入当前频道所属的这一个插件（页面跳转到其它域名也不切换插件，见 6.1.3）；
- 更省事的写法：`plugin.json` 的 `channels[].options` 支持带 **站点标记**（如 `"site": "xx1"`），内核把它放进 `ctx.env.channel.site`，插件按 `ctx.env.channel.site` 分发（比解析 host 更稳）；
- 单插件多站点统一按上述 `ctx.env` 分发即可，不要求拆成多个插件（是否拆分由插件作者组织代码时自行决定，内核行为一致）；
- 能力方法对不认识的站点直接 `return null` / `throw`，内核回退默认逻辑，不会影响播放。

## 6. 作用域隔离与工具 API（第 4 点）

目标：插件脚本**不直接持有页面 `window`/`document`**，页面操作与网络请求必须经内核提供的工具完成。

### 6.1 隔离方案

- 插件脚本在**隔离 iframe**（`sandbox="allow-scripts"`，无 `allow-same-origin`，独立 `srcdoc`/blob）运行；**每个插件一个 iframe，插件之间也完全隔离**：不透明源之间浏览器禁止互相访问（DOM/Cookie/定向 postMessage），插件 A 无法触达插件 B 与页面本身。
- 插件对页面/原生的所有操作经 `postMessage` → 内核消息桥 → 原生/页面执行；结果回传。
- **身份校验（不依赖 token）**：
  - 内核为每个合法插件 iframe 在**原生侧登记唯一实例 id**（创建 iframe 时由原生分配并记录）；插件 iframe 收到的工具对象中携带该 id（由内核拼接 srcdoc 时写入，仅用于自报身份）；消息桥收到消息时**自报 id 必须与原生登记一致**才受理，非法 iframe/伪造 id 一律丢弃。
  - **明确降级声明（残余风险，如实记录）**：主页面脚本与内核桥同处一个 JS realm，理论上可以监听 `message` 事件、读取 iframe 元素的 `srcdoc` 属性，从而看到自报 id 与过境消息内容；但消息中的 id 会被原生登记表校验，且**原生侧为每个工具调用强制校验「调用方 iframe 是否为本插件实例 + 参数合法性 + 限流配额」**，因此页面即使伪造消息也只能冒用**当前页面上真实存在的插件实例**的身份做它本来就有权做的事（该插件实例本身的工具权限），不能越权访问其它插件、不能绕过限流/SSRF 校验、不能扩大参数白名单。页面本来就在内核桥的执行环境里（当前注入式实现同样如此），此残余风险不高于现状。
  - **token 不存在**：本设计**不引入任何注入到页面 realm 的密钥**；安全性由「原生侧登记 + id 自报校验 + 参数白名单 + 限流」保证，而非「插件看不到的 token」。本设计不引入任何签名机制；任何需要秘密的机制都必须把秘密保存在原生侧，永不进入页面 realm / srcdoc / 消息载荷。
- **原生 `JavascriptInterface` 的事实约束（如实描述）**：`addJavascriptInterface` 会注入到该 WebView 的**所有 frame（含沙箱 iframe）**——「不注入沙箱 iframe」在同 WebView 内嵌 iframe 方案下**做不到**。替代措施：
  - 原生桥（`__tvNativeTool`，含 `request`/`storage`/`log`/`navigate`/`episodes`/`qualities` 工具及 `toggleDrawer`）内部**自行校验协议白名单、SSRF 公网校验与限流**：并发 ≤4；**`addJavascriptInterface` 直调路径不带 frame 身份，原生侧无法按插件归属，只能做全局限频（如 ≤30 次/分钟）**。**每插件限频仅在带自报 id 的内核 postMessage 桥路径生效**。文档与实现均不得把直调路径写成「每插件限频」。恶意插件即使绕过内核桥直调原生桥，也拿不到超出白名单/配额的能力（全局配额兜底）。
  - 沙箱 iframe 中不注册任何**新的**高权限桥；现有页面内桥只服务内核默认逻辑（与现状一致）。
  - 本期以「iframe 沙箱 + 上述桥校验」作为最终隔离方案，不实现插件专用隐藏 WebView（残余风险见第 12 节）。
- 原生侧对每个插件调用做参数校验（URL 仅 http/https、请求走 `HttpFetcher` 的公网 SSRF 校验、DOM 操作限当前页面）。
- **选择器注入面（硬规则）**：选择器必须以 **JSON 数据参数**传递（原生侧用 `JSONObject.quote`/JSON 序列化后走数据通道交由 `document.querySelector` 执行），**绝不拼接进页面 JS 字符串**（否则选择器中的 `'`/`\` 可逃逸成页面 realm 的 JS 注入）。同时恢复字符白名单：选择器 ≤256 字符，禁止 `"`、`'`、`\`、`<`、`>`、`\r`、`\n`。
- **ctx 与 token 无关**：`ctx` 工具对象由内核在 iframe 内构造（拼接 srcdoc 时生成），插件只能调用其方法；**禁止把任何秘密存为 ctx 的属性**（`Object.getOwnPropertyNames(ctx)`/Symbol 键可枚举自有属性，属性存储即泄漏）——本设计因此不在 ctx 上放任何秘密（见上，无 token）。

### 6.1.1 Cookie 与网络请求的安全边界

- **删除 `ctx.cookie.get`**：WebView `CookieManager` 读出的 Cookie **不含 HttpOnly 限制**，允许插件读 Cookie 等于允许插件窃取用户已登录站点的会话凭据（配合 `ctx.request` 可直接外传）。
- **`ctx.request` 是否附带 Cookie（明确规则）**：
  - 仅当请求 URL 与**该插件任一已声明频道 `channels[].url` 或 `options.loginUrl` 同注册域**（eTLD+1 相同，如 `bilibili.com`；eTLD+1 判定内置 PublicSuffixList 处理 `co.uk`/`github.io` 等）**或命中 `plugin.json` 的 `domains[]` 显式声明**时，原生侧自动附加该域的 WebView Cookie（供调用平台接口拉选集/详情等登录态接口）——与页面级工具的声明域集合完全一致；
  - 其它域一律**不附带 Cookie**（纯匿名请求），防止插件冒用登录态访问第三方站。
  - `domains[]` 同时用于 `ctx.navigate`、`ctx.request` 的 Cookie 授权域与页面级工具（`ctx.dom`/`ctx.video`/`ctx.episodes.set`/`ctx.qualities.set`）的声明域集合（跨域 API 如 `api.y.com` 需显式列入）。
  - 该规则写入威胁模型：插件对「声明域」内的接口拥有与页面等价的登录态调用能力（这是插件适配平台 API 的必要能力）；对其它域仅是匿名 HTTP 客户端。
- `ctx.navigate` 仅允许跳转到**该插件声明的注册域**（该插件 channels[].url / loginUrl 的注册域 + `plugin.json` 的 `domains[]`，与当前页面域名无关，防钓鱼收集遥控器输入）；`plugin.json` 可选字段 `domains: ["xx1.com", "api.xx1.com"]`。
- `ctx.dom.wait` 并发 ≤4、`timeoutMs` 上限 30s；`ctx.storage` 每插件 ≤1MB、全部插件总量 ≤16MB（超限返回错误，不静默丢弃）；`ctx.log` 环形缓冲 ≤200 条。
- `ctx.request` 的 SSRF 校验存在 DNS rebinding TOCTOU 残余风险（校验与连接两次解析 DNS 之间可被 rebinding 穿透私网）——本期维持 `HttpFetcher` 现有校验实现（不做 IP 直连改造），如实记录为残余风险 R3。

### 6.1.2 iframe 生命周期（导航代数 nav epoch，落地关键）

- **iframe 随页面导航整体销毁**：沙箱 iframe 在主页面 DOM 内，`loadUrl`/跳转/SPA 整页导航后 iframe 连同插件运行时状态、未 resolve 的 Promise 全部消失。内核采用**导航代数（nav epoch）**机制：
  1. 内核维护 `epoch`（每次 `loadUrl`/整页导航完成递增；每个插件 iframe 创建时绑定当前 epoch）；
  2. 所有在途工具调用**绑定发起时的 epoch**；导航发生（新 epoch 开始）时，旧 epoch 的在途调用**立即失败**（Promise reject `navigation-interrupted`），内核桥不再受理旧 epoch 的消息；
  3. `onPageFinished`：确保当前频道所属插件的 iframe 存在（首次创建；整页导航后重建）→ 重握手 → 重放 `onPageLoaded(ctx)`；
  4. 页面内 SPA 路由变化（不触发 onPageFinished）不销毁 iframe，仅更新 `ctx.env`（pageUrl/prevUrl）。
- **上报数据生命周期（选集/清晰度，绑定 nav epoch）**：整页导航（epoch 递增）后内核清空已上报的 episodes/qualities 数据；重建后的抽屉首次打开时内核重新调用 `episodes(ctx)`/`qualities(ctx)` 拉取（插件若在 onPageLoaded 中主动 set，则以其为先）。切清晰度触发整页 reload 属正常路径，插件应在重握手/onPageLoaded 后重报。
- **同渲染进程边界（如实声明）**：沙箱 iframe 与主页面同属一个 WebView 渲染进程，插件脚本**死循环/同步长任务会冻结整个渲染进程**（含视频 UI 与按键响应），无法单独杀 frame。缓解：内核桥对每个能力调用整体超时（默认 5s，`setQuality` 放宽为 10s，无响应回退内核默认逻辑并记日志；插件不应在 `setQuality` 内依赖长 wait，等待类操作放 onPageLoaded/后台）；插件开发文档警告避免长同步循环；此为已声明残余风险。
- **按键延迟（如实声明）**：插件声明的按键路径为 原生→evaluateJavascript→iframe postMessage→插件 async→回传→内核执行，约 4 跳（低端电视单次 100~300ms）。缓解：**未声明能力的键走内核默认的同帧直调路径（现有 `window.__tvBrowser.*` 内联实现，不经 postMessage）**；只有插件声明的能力才走沙箱往返；本期不为声明能力提供同帧快捷路径（所有声明能力统一超时回退默认：默认 5s，`setQuality` 10s）。
- **主页面不暴露插件能力分发钩子（已实现现状，如实记录）**：主页面 realm 不再有 `window.__tvBrowserPlugin` 钩子；但内核运行时在主页面暴露 `window.__tvKernel`（握手/调用/工具结果/导航等）与 `window.__tvBrowser`（默认播放控制入口），供按键映射与默认控制使用。页面脚本理论上可调用这些对象、读取 `K.plugin.script` 或伪造 `toolResult`——因此主页面与内核桥同 realm 的窃听/伪造属于已声明残余风险（见 R1），**不能**被当作强隔离边界；内核仍禁止在主页面 eval 任何来自插件/页面的字符串——DOM 操作全部通过受控句柄，选择器作为 JSON 数据参数传递（`JSONObject.quote` 序列化，绝不拼接进 JS 源码）并经过字符白名单（见 6.1）。（注：沙箱 iframe 默认禁 autoplay 无碍——视频在主页面播放，插件只通过 `ctx.video()` 控制主页面 video。）

### 6.1.3 单插件注入（唯一插件，无仲裁）

- **每次只注入一个插件 iframe**：当前频道的归属插件（点击频道时由频道条目的 `pluginId` 确定），其余插件不进入页面（电视低端盒子内存/CPU 不可接受每页注入全部插件）。
- **插件生命周期 = 打开该频道到切换频道/退出浏览器**：期间页面跳转、重定向到任何域名、SPA 路由变化都继续使用同一个插件，不按 URL 重新选择插件；`ctx.env.pageUrl/host/prevUrl` 仍实时更新，供插件内部按站点路由（见 5.2）。
- **抽屉切台 → 按新频道归属插件切换**：用户在抽屉选择频道（`switchToChannel`）时以目标频道条目的 `pluginId` 为准——若与当前频道插件不同，销毁当前插件 iframe、按新频道所属插件重新创建并注入（nav epoch 递增，已上报的选集/清晰度数据清空，Cookie 规则与声明域门控按新插件重新计算）；若同一插件内切台则保持该插件（页面重载后 iframe 重建并重新握手）。切台后插件生命周期重新开始，直到再次切台或退出浏览器。
- **BACK 历史回退的插件归属**：历史栈每条记录 `{url, pluginId}`（加载该 URL 时当前生效的插件）；BACK 回退到上一条时恢复其 `pluginId`——若与当前不同，按切台同规则切换插件（销毁旧 iframe、按该 pluginId 重建注入、nav epoch 递增、清空选集/清晰度上报、按该插件重算门控/Cookie）。
- **不再存在多插件仲裁**：无 `match` 域名匹配、无「多命中取首个」规则；`plugins.json` 的 `plugins[]` 数组序仅决定 Web 插件列表与频道菜单的展示顺序（支持用户手动调整顺序）。
- **频道去重**：同一插件内频道按 URL 归一化（trim + 去尾部 /）去重，重复条目取第一个；不同插件声明相同 URL 时各自作为独立频道条目显示，点击哪个条目就注入哪个插件。
- **「任意网址打开」功能删除**：Web 端不再提供任意 URL 入口（有插件扩展后不再需要）。
- **页面级工具只在声明域内生效（跨域门控）**：`ctx.dom.*`、`ctx.video()`、`ctx.episodes.set`、`ctx.qualities.set` 仅当当前页面 `host` 命中该插件声明域集合（该插件 channels[].url / options.loginUrl 的注册域 eTLD+1 + `plugin.json` 的 `domains[]`）时执行；超出声明域时返回 `out-of-scope` 错误并回退内核默认逻辑；插件 iframe 不销毁、`onPageLoaded` 照常触发，页面回到声明域后恢复可用。用于阻断「用户跳转到其它站点（含登录页/第三方页）后插件读取跨站 DOM 并外传」。
- **域外 `env` 脱敏**：当前页面不在声明域时，`ctx.env.pageUrl` 与 `prevUrl` 只提供 `scheme://host/`（去掉 path/query/hash），`env.host` 照常；回到声明域后恢复完整 URL。

### 6.1.4 抽屉多分区（清晰度 / 选集 / 频道）焦点模型

- **分区与顺序**：抽屉内自上而下依次为「清晰度」→「选集」→「频道」（分区标题为不可聚焦的分组行）；无数据的分区不显示（频道分区始终存在）。
- **焦点移动**：整个抽屉是一个线性焦点列表，UP/DOWN 上下移动到相邻可选项，可自然跨过分区边界；到顶/底停住不回绕。抽屉打开时焦点默认落在当前播放频道所在行。
- **OK/ENTER**：作用于当前聚焦项并收起抽屉——清晰度项 → 回调 `setQuality(ctx, index)`；选集项 → 回调 `playEpisode(ctx, ep)`；频道项 → 切台并按新频道归属插件切换（见 6.1.3）。
- **BACK**：始终只收起抽屉（不退出全屏/浏览器）；抽屉收起后 BACK 才走 6.1.2 的「全屏退出 → 历史回退/退出」。MENU/TAB 在抽屉打开时同样为收起（沿用 toggleDrawer 行为）。

### 6.2 工具 API 清单（`ctx`）

| 工具 | 作用 |
|---|---|
| `ctx.request(url, opts)` | 跨域 HTTP（method/headers/body/timeout），Promise → `{ok,status,body,text(),json()}`；走原生 `HttpFetcher`（SSRF 公网校验/重定向/gzip/超时；并发 ≤4；经内核 postMessage 桥：每插件限频 ≤30 次/分钟；直调原生桥：仅全局限频） |
| `ctx.dom.query(selector)` / `queryAll(selector)` | 查询当前页面元素（返回受控句柄/描述） |
| `ctx.dom.click(selector)` / `dom.text(selector)` / `dom.attr(selector,name)` | 点击/取文本/取属性 |
| `ctx.dom.wait(selector, timeoutMs)` | 等待元素出现 |
| `ctx.video()` | 获取当前主 video 的控制句柄：`play/pause/seek(delta)/currentTime/duration/paused/ended` + 事件订阅；主 video 由插件 `pickVideo` 决定（未声明走内核默认「面积最大可见」） |
| `ctx.navigate(url)` | 页面内跳转（仅 http/https） |
| `ctx.episodes.set(list)` | 上报选集列表给原生「自绘选集菜单」（≤200 项，`name` ≤64、`url` ≤2048 字符；超限拒绝整次调用并返回错误，不静默截断） |
| `ctx.qualities.set(list, currentIndex)` | 上报清晰度选项与当前项给抽屉「清晰度」分区（`list` 为 `[{name}]`，≤50 项、`name` ≤64 字符；切换由能力 `setQuality` 完成，插件切换后重报更新高亮） |
| `ctx.storage.get(key)` / `set(key, value)` | 插件用户数据持久化（`userdata/<pluginId>/`；每插件 ≤1MB） |
| `ctx.log(...)` | 调试日志（Web 端可查看；环形缓冲 ≤200 条） |

> 注：**无 `ctx.cookie.get`**（Cookie 读取会话凭据，已删除，见 6.1.1）；`ctx.request` 的 Cookie 附带规则见 6.1.1。

- 所有工具调用均**异步 Promise** + 超时；插件无法绕过工具直接拿 `document`。
- 工具调用由内核桥转发到原生执行（原生侧校验参数/限流，见 6.1）；插件代码里只写 `ctx.xxx(...)`。
- `ctx.env` 在**每次能力方法调用与每次页面加载完成（onPageLoaded）时重建**：页面跳转/重定向/SPA 路由变化后，`pageUrl/prevUrl/host` 都是最新的值（声明域外 `pageUrl/prevUrl` 为脱敏后的 `scheme://host/`，见 6.1.3）。
- 工具返回的 DOM 句柄是「不透明句柄」（如 `{__handle: 'h1'}`），后续操作需带句柄（`ctx.dom.click(handle)` / `ctx.dom.text(handle)` 同样接受句柄），避免把页面对象暴露给插件。
- **句柄生命周期**：句柄绑定「元素快照（定位信息 + 生成时的 selector）」；SPA 重渲染/换源导致句柄悬空时，内核**按原始 selector 自动重解析一次**，仍失败则该句柄报错（插件应重新 query），不影响其它工具。
- **Chrome 83 基线（电视 WebView = com.android.webview 83.0.4103.120）**：插件脚本与工具对象**不依赖**以下 API（沙箱内不可用/受限）：`crypto.randomUUID`（Chrome 92+，用 `ctx.uuid()` 替代）、不透明源 iframe 的 `localStorage`/`sessionStorage`（直接抛 SecurityError，持久化一律走 `ctx.storage`）、`structuredClone`（Chrome 98+）、顶层 `await`。以上列入插件开发文档「禁用 API 清单」。

## 7. 更新与覆盖（第 3、4 点，重点规划）

1. **版本声明**：插件 `plugin.json` 有 `version`（语义化版本），仓库清单也列 `version`。内核比较 `仓库 version > 本地 version` 判定「有更新」（同版本视为无更新，不提供强制重装；确需重装可先卸载再安装）。
2. **检查更新**：Web 端「检查更新」→ 逐个仓库拉清单 → 对已安装插件比较版本 → 列出可更新项；支持全选更新。
3. **下载与原子覆盖（含崩溃恢复）**：
   - 下载到 `plugin_update/<id>.tmp/`（清单 + 脚本 + 资源，逐个校验成功）→ 校验通过后替换 `plugins/<id>/`；
   - **Android 上目录 rename 的实际情况**：`rename()` 到已存在非空目录会失败，实际流程为三步——`plugins/<id>` → `plugins/<id>.bak`；`plugin_update/<id>.tmp` → `plugins/<id>`；成功后删除 `.bak`。中间窗口插件目录缺失：**加载侧（BrowserActivity）以 `plugins.json` 的记录为准**，若发现目录缺失/损坏则当「插件暂不可用」回退内核默认逻辑，不崩溃；
   - **启动恢复扫描**：内核启动时扫描 `plugins/` 下孤儿 `.bak`/`.tmp`——`.bak` 存在且 `<id>` 缺失 → 回滚恢复（bak → id）；**`.bak` 与 `<id>` 同时存在**（步骤 2 成功后、步骤 3 删除前崩溃）→ 直接删除 `.bak`；`.tmp` 残留 → 直接清理；
   - 替换**不动 `userdata/<id>/`**（用户配置保留）；
   - 清单里删掉的文件/资源在下发版本中不再存在则随目录替换消失（新版本为准）；
   - 下载失败/校验失败：保持旧版本可用，记录错误；`updatedAt` 不变。
   - **plugins.json 并发写**：所有安装/更新/启停/卸载/排序接口与仓库快照写回**全程持同一把锁**（`synchronized`）做 read-modify-write，落盘沿用 tmp+rename 原子写（与 browser_menu 同模式）。
4. **版本约束与降级运行**：`apiVersion` 不兼容（内核不支持）→ **不整体禁用**：Web 端给出「该插件需内核 API vX 适配，已回退内核默认播放」的降级提示，插件脚本不注入（其频道数据仍生效，能力全部走内核默认）；内核支持**当前与前一个 apiVersion（N-1 兼容层）**。`minKernel` 字段可省略（缺省 0 = 不限制）；内核版本为程序内置整数常量（随发布递增，与 apiVersion 独立）；声明且当前内核版本低于它时按 apiVersion 不兼容处理（降级运行）。
5. **用户数据失效策略**：
   - 更新只替换 `plugins/<id>/`，`userdata/<id>/` 原样保留（插件必须自行保证新版本兼容旧数据结构，读取时做防御性缺省）；
   - **本期不实现 `migrations` 机制**（清单无 `migrations` 字段、不在隐藏 WebView 执行迁移脚本）；
   - 失效清理：卸载默认保留 userdata（勾选「同时删除用户数据」才删）；Web 插件管理提供每插件「清除该插件数据」；新版本声明 `minUserdataVersion` 且与本地数据版本不符时，Web 端提示用户「插件结构已变化，请清除该插件数据后重新配置」。
6. **离线**：已安装插件缓存本地可用；刷新仓库失败保留旧清单快照，仍可看到已安装插件。
7. **同 id 跨来源**：仓库 A 的 `bilibili` 已装 → 安装仓库 B 的 `bilibili` → **拒绝并提示切换来源**（见 3.1 冲突策略；不静默覆盖）；卸载只删本地（不影响仓库）。

## 8. 现有内置功能迁移（第 2 点：全部移除）

程序里彻底删除：
- `browser_channels.json`（808 频道 + 10 影视种子）→ 迁移为 Demo 插件 `demo-channels` 的资产（源码与可上传 zip 放 `docs/demo-plugins/`，不随 APK 内置），不再内置到代码。
- `page_browser.js` 的「频道/自定义配置」视图与自定义配置 JSON 编辑/上传/导出 → 改为 Web 端「插件管理」视图（仓库源/插件列表/安装更新启停/本地安装）+ 播放器页；**「任意网址打开」入口删除**（有插件扩展后不再需要）。
- **Cookie 登录态（已定）**：采用 WebView 天然记录——`CookieManager` 持久化 + `onPause` flush 已在内核；插件只需在频道声明 `loginUrl`，用户经 Web「登录」按钮打开登录页，登录后 Cookie 天然保存、同域自动携带；**删除手工「Cookie 同步」导入**；保留通用「清除登录态」（`/browser/cookieClear`）作为用户清理手段；登录期间临时开启三方 Cookie（`updateLoginMode`）保留在内核。
- `BrowserActivity` 内置的全屏/自动播放/连播默认逻辑 → 收进**内核默认逻辑**（插件未声明能力时使用），但默认逻辑本身也作为「内核能力」保留（不是频道数据）。
- `BrowserRequestProcesser` 的 `/browser/menu|open|cookie|cookieClear` 菜单管理部分 → 改为插件管理接口（`/browser/plugins/*`、`/browser/repos/*`）。

**保留的资料**（不进程序，只写进插件开发文档 `docs/browser-plugin-docs.md`）：
- 各视频网站已调研的全屏按钮/播放器容器选择器（央视网 `#_video_player` / `#player_fullscreen_player`、B站 `#bilibili-player-wrap` / `.bpx-player-ctrl-full`、爱奇艺 `#video` / `playerButtons_fullScreenBtn__R0GRr`、腾讯 `.txp_btn_fullscreen` / `.txp_videos_container`、优酷 `#ykPlayer` / `kui-toplayer-quanping`、芒果 `#mgtv-player-wrap` 等）。
- utao 的适配思路摘要（CSS 全屏 `.utv-video-full`、平台脚本 `_ctrlx.ok()` 点播放按钮、选集 API 抓取如 B站 bangumi `ep/list`、央视 DOM 列表）、跨域的选来源网址等。
- 开发文档写成「如何写一个插件」教程 + API 参考 + 示例。

## 9. Demo 插件（必须提供，第 4 点）

随仓库 `docs/demo-plugins/` 提供的 Demo（每个插件一个 zip，用户从 Web「插件管理 → 本地安装」上传；不随 APK 内置、无官方仓库）：
1. **demo-channels**（纯数据插件）：`plugin.json` 声明频道/分类，无脚本——演示「只声明频道/分类」。
2. **demo-bilibili**（脚本插件）：声明 B站频道 + `ok()`/`fullscreen()`/`episodes()`（用 `ctx.request` 调 B站接口）/`playEpisode()`/`qualities()`/`setQuality()`——演示能力声明 + 跨域请求 + 选集/清晰度菜单 + 打开页面自动应用上次清晰度（ctx.storage 记忆）。
3. **demo-generic**（通用插件）：用内置通用选择器（播放按钮、全屏按钮文本启发式、video 兜底）实现 `ok/play/pause/seek/next/prev`——演示「部分声明 + 其余回退内核默认」。

## 10. 实施拆分（确认后执行）

1. 内核：插件管理器（`plugins.json`、`plugins/<id>/`、`userdata/<id>/`、原子覆盖、版本比较、订阅源拉取）；接口 `/browser/repos`（增删/刷新）、`/browser/plugins`（安装/更新/卸载/启停/列表）、`/browser/installLocal`。
2. 沙箱运行时 + 工具 API 桥（iframe 沙箱、`__tvTool` 工具集、DOM/video 句柄、request 桥、storage、episodes 上报）。
3. 合并已启用插件的 categories/channels → Web 频道视图与电视端抽屉（原 `browser_channels.json` 逻辑移除）。
4. 自绘选集菜单（抽屉「选集」分区，插件 `episodes()`/`ctx.episodes.set` 上报、`playEpisode` 切换）与自绘清晰度分区（`qualities()`/`ctx.qualities.set` 上报、`setQuality` 切换；未上报不显示、内核不做启发式）；抽屉三分区焦点模型按 6.1.4（清晰度→选集→频道线性移动，OK 选择后收起，BACK 只收抽屉）。
5. Web「插件管理」页（订阅源、插件列表、安装/更新/启停/卸载、本地插件、更新检测）。
6. Demo 插件 + 插件开发文档（含已调研的各网站资料；现有内部 selector 资料写入文档，不进程序）。

## 11. 已确认的决策记录（本版全部拍板）

| # | 决策 | 结论 |
|---|---|---|
| D1 | 沙箱与隔离 | 插件跑在独立不透明源 iframe（`sandbox="allow-scripts"`），**插件之间也完全隔离**；只能经程序提供的工具 API（postMessage 桥）访问页面/原生/网络。防护（修订版）：原生侧登记插件 iframe 实例 id、消息自报 id 与登记一致才受理；**不引入注入页面的 token**（属性存储可被枚举泄漏，秘密只能存原生侧）；`addJavascriptInterface` 会注入所有 frame（如实接受），原生桥内部自行校验协议白名单 + SSRF + 限流/并发（**直调路径只能全局限频；每插件限频仅在带 id 的内核 postMessage 桥生效**）；选择器以 JSON 数据参数传递 + 字符白名单；参数长度上限；主页面 realm 与内核桥同 realm 的窃听/伪造为已声明残余风险（不高于现状注入式实现）。 |
| D2 | 工具 API | 固定为 `request` / `dom(query, queryAll, click, text, attr, wait)` / `video` / `navigate` / `episodes.set` / `qualities.set` / `storage` / `log` 八项（本期不增删）。 |
| D3 | 主 video 判定 | 内核默认「面积最大且可见的 video」；插件可声明 `pickVideo(ctx)` 自行返回选择器或句柄来指定主 video，未声明/无效回退默认。 |
| D4 | Cookie 登录态 | WebView 天然记录（`CookieManager` 持久化 + flush）；插件频道声明 `loginUrl` + Web「登录」按钮；**删除**手工 Cookie 同步导入；保留通用「清除登录态」；登录期间临时开三方 Cookie 留在内核。 |
| D5 | 插件仓库 | **不内置**官方订阅源，用户手动添加仓库 URL；支持插件包 zip 上传（主）与单插件清单 URL（辅）本地安装。 |
| D6 | 同 id 冲突 | 不静默覆盖：同仓库同源且新版本更高 → 更新；跨来源 → 拒绝并提示，用户可显式「切换来源」。 |
| D7 | 用户数据 | `userdata/<id>/` 更新不覆盖；本期不实现 `migrations`（插件自行兼容旧数据）；失效清理（卸载默认保留、可勾选删除、每插件「清除数据」、`minUserdataVersion` 不符提示重置）。 |
| D8 | 现有内置功能 | 全部移除（`browser_channels.json` 频道/分类种子、自定义配置视图、内置适配逻辑 → 迁入内核最小默认能力与 Demo 插件）；调研资料写进插件开发文档，不进程序。 |
| D9 | 命名 | 功能菜单名「网页视频」；插件清单 `plugin.json`，插件脚本 `main.js`，仓库清单见 4.1。 |
| D10 | 插件选择方式 | 不设 `match` 字段、不做多插件仲裁：点频道时已知归属插件，只注入该插件一个 iframe 并在当前频道生命周期内保持（页面跳转/重定向也不换）；「任意网址打开」功能删除；页面级工具 `ctx.dom/video/episodes/qualities` 仅在声明域内生效（域外 `out-of-scope`，`env.pageUrl/prevUrl` 脱敏为 `scheme://host/`）；抽屉切台到其它插件频道时按新频道 `pluginId` 切换插件；BACK 历史回退按历史条目的 `pluginId` 恢复插件。 |
| D11 | 单插件多站点路由 | 内核每次调用能力方法时提供 `ctx.env`（**pageUrl=声明域内为完整 URL 实时更新、域外脱敏为 `scheme://host/`；prevUrl、host**、channel{name,url,category,options.site}、channelKey）；插件按 env 分发实现；`channels[].options.site` 带站点标记进 `ctx.env.channel.site`；核心只要求单插件多站点按 env 分发（不要求拆插件）；能力对不认识站点返回 null/throw 回退内核默认。 |
| D12 | 清晰度控制 | 能力 `qualities` + `setQuality`，工具 `ctx.qualities.set(list, currentIndex)` 上报（`list` ≤50、`name` ≤64；push/pull 规则与 episodes 同构）；入口仅电视端抽屉「清晰度」分区（**Web 面板不提供清晰度界面**，仅按键通道发 MENU）；切换由插件 `setQuality` 用 `ctx.dom` 完成并重报更新高亮（回调超时 10s；`index` 以选择瞬间列表为准，重报后旧 index 作废）；**内核默认不做清晰度启发式**；「打开页面自动设置清晰度」同样由插件实现（onPageLoaded + ctx.dom.wait + ctx.storage 记忆用户偏好，用户主动选择优先），内核不设 defaults.quality 字段；`ctx.qualities.set` 受声明域门控（域外 `out-of-scope`）；抽屉三分区焦点模型见 6.1.4，选集/清晰度数据绑定 nav epoch（导航后清空，重建后抽屉首开重拉）。 |

> 实施按第 10 节 6 步依次进行；每步完成后按用户要求提交并由审查子代理复核。

## 12. 已声明残余风险与边界（如实记录，不隐瞒）

| # | 风险 | 说明 | 缓解 |
|---|---|---|---|
| R1 | 主页面 realm 与内核桥同 realm | 页面脚本可访问 `window.__tvKernel`/`window.__tvBrowser`、监听 message、读 iframe srcdoc/`K.plugin.script`，伪造 toolResult 或默认控制 | 原生登记表校验 instanceId；伪造消息只能冒用**当前页面已注入的插件实例（每次仅 1 个：当前频道所属插件）**的身份，无法访问其它插件数据，也绕不过白名单/限流/SSRF；主页面暴露为已知残余风险 |
| R2 | addJavascriptInterface 注入所有 frame | 沙箱 iframe 内也可见 `__tvNativeTool` 桥 | 原生桥内部白名单/SSRF/并发 ≤4 与**全局限频**（直调无法按插件归属）；每插件限频经内核桥；本期接受该风险，不实现独立插件 WebView |
| R3 | DNS rebinding TOCTOU | request 校验与连接两次 DNS 解析间可穿透私网 | 已知残余；本期维持现有校验（不做 IP 直连改造）；局域网威胁模型可接受 |
| R4 | 同渲染进程冻结 | 插件死循环冻结整个渲染进程（含视频 UI） | 能力调用超时回退默认（默认 5s，setQuality 10s）；插件文档警告；无法单独杀 frame |
| R5 | cookieClear 非 root Path Cookie | 现有 /browser/cookieClear 删不掉带 Path=/foo 的 Cookie | 现状如此，注释说明 |
| R6 | iframe 随导航销毁 | 每次导航 iframe 与运行时状态消失 | nav epoch + onPageFinished 重注入重握手（6.1.2） |
| R7 | 插件跨域持续注入 | 单插件在页面跳转到其它域名时仍驻留（可收到实时 `env.host` 与脱敏后的 `scheme://host/`，并发起匿名 request） | 页面级工具 `dom/video/episodes/qualities` 在声明域外一律 `out-of-scope` 拒绝（6.1.3），无法读取跨站页面内容；声明域内（含 domains[]）仍属授权范围；仅安装可信插件 |
