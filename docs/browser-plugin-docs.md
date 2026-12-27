# 网页视频插件开发文档（完整参考）

本文面向**插件开发者**，说明「网页视频」插件体系的全部字段、API、错误码、限制与行为。读完这份文档，你应该能独立写出一个插件：声明频道/分类、在电视 WebView 中被注入运行、控制播放/全屏/选集/清晰度、调用跨域接口、持久化用户数据，并在电视与手机 Web 面板上正常工作。

- 设计规格（为什么这样设计、安全模型）：`docs/browser-plugin-design.md`
- 本文（怎么用、每个 API 细节）：`docs/browser-plugin-docs.md`
- 可直接安装的示例包：`docs/demo-plugins/*.zip`

> 适用范围：内核 `KERNEL_API_VERSION = 1`、`KERNEL_VERSION = 1`（应用内常量）。电视端 WebView 基线为 Chrome 83（见第 13 节）。

---

## 目录

1. [快速开始](#1-快速开始)
2. [插件包结构](#2-插件包结构)
3. [仓库清单（订阅仓库格式）](#3-仓库清单订阅仓库格式)
4. [plugin.json 字段完整参考](#4-pluginjson-字段完整参考)
5. [插件脚本与能力（capabilities）](#5-插件脚本与能力capabilities)
6. [ctx 工具 API 完整参考](#6-ctx-工具-api-完整参考)
7. [域门控与安全边界](#7-域门控与安全边界)
8. [页面生命周期（env / navigation / epoch）](#8-页面生命周期env--navigation--epoch)
9. [电视端抽屉与遥控按键](#9-电视端抽屉与遥控按键)
10. [内核默认能力（未声明时做什么）](#10-内核默认能力未声明时做什么)
11. [版本、更新与用户数据](#11-版本更新与用户数据)
12. [错误码速查表](#12-错误码速查表)
13. [Chrome 83 兼容基线](#13-chrome-83-兼容基线)
14. [调试与常见问题](#14-调试与常见问题)
15. [示例插件与已调研站点资料](#15-示例插件与已调研站点资料)
16. [安装/管理接口（Web 面板与 HTTP）](#16-安装管理接口web-面板与-http)

---

## 1. 快速开始

1. 打包一个目录：根目录直接包含 `plugin.json`（必须），可选 `main.js`、`assets/`。
2. 压缩成 zip（zip 内根目录就是 `plugin.json`，不要多套一层文件夹也可以——按 zip 条目路径直接解到插件目录）。
3. 打开手机/电脑上的 Web 控制端 → 「网页视频」→「插件管理」→「本地安装」，选择 zip 上传。
4. 在已安装列表里确认插件为「已启用」；切到「频道」视图，插件声明的分类/频道会出现在菜单中。
5. 点击某个频道：电视端 BrowserActivity 打开该频道的 `url`，只注入**这个频道所属插件**的脚本（若 `apiVersion/minKernel` 不兼容，则不注入脚本，只保留频道数据并走内核默认能力）。
6. 电视端播放时可：
   - 遥控器 **菜单键（MENU）/ Tab** 呼出/收起侧边抽屉（清晰度 → 选集 → 频道三分区）
   - **OK/确定**：默认切播放/暂停（插件声明 `ok` 时走插件）
   - **媒体键**：播放/暂停、快进/快退 ±10 秒、上一集/下一集
   - **返回键**：先退出全屏（若处于全屏），再退历史，最后退出浏览器

最小可运行插件（纯数据，不需要脚本）：

```json
{
  "id": "my-channels",
  "name": "我的频道",
  "version": "1.0.0",
  "apiVersion": 1,
  "categories": [{ "tag": "cctv", "name": "央视" }],
  "channels": [
    { "name": "CCTV-13 新闻", "url": "https://tv.cctv.com/live/cctv13/", "category": "cctv" }
  ]
}
```

---

## 2. 插件包结构

```
my-plugin/
├── plugin.json   # 必须：插件清单
├── main.js       # 可选：脚本（声明 capabilities 时需要提供实现）
└── assets/       # 可选：随插件携带的静态资源（JSON 等）
    └── data.json
```

### 2.1 本地 zip 安装校验（硬限制）

| 项目 | 限制 | 失败表现 |
|---|---|---|
| 条目数 | ≤ 500 | 安装失败，返回错误信息 |
| 单文件大小 | zip 内单个文件 ≤ 5MB（因此 zip 里的 `main.js` 实际 ≤ 5MB；通过仓库清单/单插件 URL 安装时脚本下载上限 8MB） | 安装失败 |
| 解压总量 | ≤ 20MB | 安装失败 |
| 压缩比 | 单文件压缩比 > 100× 拒绝（防 zip bomb） | 安装失败 |
| 路径 | 拒绝 `../`、绝对路径、非法路径；全部条目必须落在插件目录内 | 安装失败 |
| 必需文件 | 根目录必须有 `plugin.json`，且能通过第 4 节校验 | 安装失败 |
| 符号链接 | 不支持（只写普通文件） | 不会创建链接 |
| SHA-256 | 本地 zip 安装成功后返回并展示摘要（供人工核对）；**不做签名的自动校验** | — |

### 2.2 安装后的目录（电视端 `filesDir/browser/`）

```
browser/
├── plugins.json                  # 唯一状态文件：repositories[] + plugins[]
├── repositories/<repoId>.json    # 仓库清单快照（含 lastError）
├── plugins/<pluginId>/           # 插件文件：plugin.json、main.js、assets/...
├── userdata/<pluginId>/          # 插件用户数据（storage.json），更新不覆盖
└── plugin_update/<pluginId>.tmp/ # 安装临时目录（重启自动清理/回滚）
```

- 同一 `id`：同仓库新版本可更新（版本号需更高；同版本也允许重装）；**跨来源（不同仓库/本地）会拒绝安装**，Web 面板会提示「切换来源」，确认后（`switchSource=true`）才覆盖。**注意：`switchSource` 目前只在仓库安装接口生效；本地 zip/单插件清单 URL 安装同 id 插件前需先卸载已安装版本。**
- 更新会原子替换 `plugins/<id>/`，失败回滚到 `.bak`；`userdata/<id>/` 不动。
- 卸载默认保留用户数据；Web 面板可勾选「同时删除用户数据」（`deleteData`）。
- 本地安装也支持「单插件清单 URL」：`POST /browser/installLocal` 传 `url`（http/https 指向 `plugin.json`）。

---

## 3. 仓库清单（订阅仓库格式）

仓库就是一个静态 JSON（如 `https://example.com/tvbox-plugins/repo.json`），用户手动添加（程序不内置官方仓库）。拉取限制：≤ 2MB；`plugins` 数组超过 500 条时只保留前 500 条（截断，不报错）；HTTP 非 2xx 视为拉取失败并记录 lastError，保留旧快照。

```json
{
  "version": 1,
  "name": "我的插件仓库",
  "desc": "可选描述",
  "plugins": [
    {
      "id": "demo-bilibili",
      "name": "哔哩哔哩",
      "version": "1.0.0",
      "desc": "B站适配",
      "icon": "https://example.com/icon.png",
      "manifest": "plugins/demo-bilibili/plugin.json",
      "script": "plugins/demo-bilibili/main.js",
      "assets": ["plugins/demo-bilibili/assets/data.json"]
    }
  ]
}
```

字段说明：

| 字段 | 说明 |
|---|---|
| `name` | 仓库名（缺省 `未命名仓库`），Web 列表显示 |
| `plugins[].id` | 必须符合插件 id 规则，否则该条目被忽略 |
| `plugins[].version` | 缺省 `0.0.0`，与已安装版本比较判断是否有更新 |
| `plugins[].icon` | 只接受 `https://`，http 会被丢弃 |
| `plugins[].manifest` | 相对仓库清单 URL 或绝对 http(s)；缺省按 `plugins/<id>/plugin.json` 解析 |
| `plugins[].script` | 相对/绝对路径；缺省按插件清单里的 `script` 或 `main.js` 解析 |
| `plugins[].assets` | 可选列表（保留字段）；**当前只有 zip 本地安装会携带 `assets/` 目录，仓库/清单 URL 安装只下载清单和脚本，不下载 assets** |

- 仓库清单里的相对路径都相对**仓库清单 URL**（`_baseUrl`）解析。
- 刷新失败会保留上次快照并把错误写入 `lastError`；不影响已安装插件运行。
- 仓库操作接口见第 16 节（`/browser/repos`）。

---

## 4. plugin.json 字段完整参考

校验由 `PluginStore.validateManifest` 完成；**校验失败会直接拒绝安装**并返回原因。未知字段会被忽略。

### 4.1 字段表

| 字段 | 类型 | 必填 | 默认 | 约束 / 说明 |
|---|---|---|---|---|
| `id` | string | 是 | — | 正则 `^[a-z0-9][a-z0-9._-]{0,63}$`；全局唯一；不能以 `-` 开头 |
| `name` | string | 是 | — | trim 后非空，≤ 80 字符 |
| `version` | string | 是 | — | trim 后非空，≤ 32；语义化比较（如 `1.2.0`） |
| `channels` | array | 是 | — | 数量 ≤ 3000；至少一个可用项（缺 `channels` 直接拒绝） |
| `categories` | array | 否 | 自动生成 | ≤ 64 项；每项 `{tag(非空≤64), name(≤80)}` |
| `apiVersion` | number | 否 | `1` | 1..1000；内核契约版本，当前只支持 `1` |
| `minKernel` | number | 否 | `0` | 0..1000；要求的内核最低 `KERNEL_VERSION`（当前 1） |
| `minUserdataVersion` | string | 否 | `""` | ≤ 32；更新后变化且已有 userdata 时 Web 提示「请清除数据」 |
| `desc` | string | 否 | `""` | 描述文案（不校验长度） |
| `capabilities` | array | 否 | `[]` | 必须是白名单子集，见第 5 节 |
| `domains` | array | 否 | `[]` | ≤ 50 项；追加声明域（主机/域名），见第 7 节 |
| `defaults` | object | 否 | — | **当前版本内核未读取**（保留字段）；自动连播由打开频道时的 `autoNext` 参数控制（Web 复选框，默认 true） |

### 4.2 channels[] 项

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `name` | string | 是 | 频道名，trim 非空 ≤ 120 |
| `url` | string | 是 | 必须是 `http://` 或 `https://` 的合法 URL |
| `category` | string | 否 | 分类 `tag`；为空归入 `default`；未在 `categories` 声明的 tag 会自动生成分类名 = tag |
| `options` | object | 否 | 见下表 |

`options`：

| 字段 | 类型 | 说明 |
|---|---|---|
| `site` | string | 站点标记，原样进入 `ctx.env.channel.site`，供单插件多站点路由使用 |
| `loginUrl` | string | 登录页 URL（http/https）；Web 频道卡片会出现「登录」按钮，点击后电视打开该页并同样注入本插件；其域名也计入声明域 |
| `autoNextSelector` | string | ≤ 256 字符；保留字段（内核自动连播默认用按钮文本启发式） |

### 4.3 分类与最终菜单

- 未声明 `category` 的频道进入 `default` 分类（Web 显示名 `default`）。
- 未在 `categories` 中定义的 tag 会自动补成 `{tag, name: tag}`。
- 不同插件可有相同 `category.tag`：Web 按「分类」聚合，分组显示为「分类名（插件名）」，点击频道时按频道自带 `pluginId` 注入对应插件。
- 同一插件内相同 URL 的频道：不同插件可以声明同一 URL；点击哪条频道就只用哪条所属插件。

### 4.4 版本兼容规则

- `apiVersion`：当前内核只接受 `1`（设计口径为当前 N=1，兼容 N-1 即 1）。不兼容时：**不注入脚本**，插件频道仍显示并可打开，但所有能力走内核默认逻辑；Web 插件管理显示红色「内核 API 不兼容，已回退默认」。
- `minKernel`：`minKernel > 1` 时按不兼容处理（同上）。
- `minUserdataVersion`：仅用于提示；安装/更新时若值变化且 `userdata/<id>/` 存在，标记 `userDataOutdated=true`，Web 提示「插件结构已变化，请清除该插件数据后重新配置」，需手动点「清除数据」。内核不自动执行迁移脚本（migrations 本期不实现）。

---

## 5. 插件脚本与能力（capabilities）

### 5.1 入口与运行环境

`main.js` 在隐藏的沙箱 iframe 中执行：

- iframe 属性：`sandbox="allow-scripts"`（不透明源，无同源权限），通过 `srcdoc` 注入：内建 BOOTSTRAP → 你的 `main.js` → 内核触发握手。
- 脚本必须注册全局对象 `window.__tvBrowserPlugin`（唯一入口）；**不要**在脚本顶层访问父页面 DOM、不要自行 `window.parent.postMessage` 发工具调用。一切页面/网络/存储访问只能通过内核注入的 `ctx`。
- 脚本不能使用 `localStorage/sessionStorage`（沙箱 iframe 中抛 SecurityError）、`crypto.randomUUID`、`structuredClone`、顶层 `await`（Chrome 83 基线，见第 13 节）。
- 生命周期：**每打开一个频道只注入该频道 `pluginId` 对应的插件**；页面在站内跳转/重定向/SPA 路由都不换插件；在电视抽屉切换到另一个频道的频道时，才会按新频道的 `pluginId` 切换插件（旧 iframe 销毁、新 iframe 重建）。`BACK` 返回历史记录时按该历史条目的 `pluginId` 恢复插件。
- 脚本里可以保留全局状态变量，它在当前页面的多次能力调用间持续存在；但整页导航后 iframe 会重建、全局状态重置（需要用 `ctx.storage` 持久化的请自行持久化）。

### 5.2 能力声明与调用规则

`capabilities` 取值为以下白名单之一：

`ok, play, pause, togglePlay, seek, next, prev, fullscreen, pickVideo, episodes, playEpisode, qualities, setQuality, onPageLoaded`

规则（很重要）：

1. **以 `capabilities` 为准**：数组里声明的能力，内核才会调用；实现了方法但没声明 = 永远不会被调用。
2. 声明了但没有对应函数 → 该次能力调用报告 `not-implemented`，内核自动回退默认逻辑并记日志。
3. 调用 `window.__tvBrowserPlugin[能力名](ctx, ...args)`；支持返回普通值或 Promise/async。
4. 抛异常 → `plugin-error`；超时（默认 **5 秒**，`setQuality` 为 **10 秒**）→ 内核回退默认逻辑。
5. 返回 `undefined` 对动作型能力视为成功（内核据此不回退）；返回其它值按各能力语义处理（见 5.3）。
6. 触发时机：`onPageLoaded` 在握手（hello）后调用一次；整页导航重建 iframe 后重新调用；SPA 路由变化只更新 `ctx.env`，不重调 `onPageLoaded`。

### 5.3 每个能力：签名、参数、返回、回退默认

> 所有能力第一个参数都是 `ctx`（见第 6 节）。`ctx.env` 在**每次调用前**由内核刷新。

#### `onPageLoaded(ctx)` → Promise<void>|void
页面加载完成（iframe 握手后）调用一次。适合在这里启动逻辑、拉取页面数据、恢复清晰度、上报选集等。若页面不在插件声明域内，仍会被调用，但 `ctx.env.pageUrl/prevUrl` 已脱敏且页面级工具会返回 `out-of-scope`。
```js
async onPageLoaded(ctx) {
  ctx.log('loaded', ctx.env.pageUrl);
  await ctx.dom.wait('video', 10000);
  await ctx.episodes.set(await collectEpisodes(ctx));
}
```

#### `ok(ctx)` → void
遥控器 **OK/确定**（`DPAD_CENTER`/`ENTER`，长按重复事件会被忽略）默认映射到播放/暂停。声明 `ok` 时内核调用你的实现；未声明或失败时走默认：优先点页面播放按钮选择器，失败再 `video.play()/pause()` 切换。
```js
async ok(ctx) { await ctx.dom.click('.bpx-player-ctrl-play'); }
```

#### `play(ctx)` / `pause(ctx)` / `togglePlay(ctx)` → void
分别对应媒体键「播放」「暂停」「播放/暂停」。默认实现控制主 video（`play/pause`，`togglePlay` 按当前 `paused` 切换）。插件可用页面自己的按钮或 `ctx.video()` 实现。

#### `seek(ctx, delta)` → void
`delta` 是**秒**（默认媒体键传入 +10 或 -10）。默认把主 video 的 `currentTime` 钳制在 `[0, duration]` 内加减。需要按平台逻辑步进的插件自行实现。

#### `next(ctx)` / `prev(ctx)` → void
下一集/上一集。默认：
- `next`：优先 `SEL_NEXT` 页面按钮选择器 → 按按钮文本（「下一集 / 下集 / 下一期 / 下一回 / next episode」）点击；**不再做 URL 数字递增**。
- `prev`：按按钮文本（「上一集 / 上集 / 前一集 / 上一话 / 上一期 / previous」）从后向前查找并点击。

#### `fullscreen(ctx)` → void
请求全屏。默认调用内核全屏引擎 `window.__tvFullscreen.try()`（CSS 伪全屏优先 → 页面全屏按钮 → 原生真实触摸 → requestFullscreen → 兜底）。一般插件无需覆盖。

#### `pickVideo(ctx)` → `string | {__handle:string} | null`
告诉内核「哪个 video 才是主视频」。可返回一个 CSS 选择器、`ctx.dom.query(...)` 得到的句柄，或 null（放弃，走默认）。
- 调用时机：握手后、以及导航/切换时。返回值持久绑定到当前页面（SPA 不改）；导航后清空。
- 默认：面积最大且可见的 video（否则面积最大的 video）。
- 无效/超时/失败回退默认。

#### `episodes(ctx)` → `Promise<Array<{name:string,url?:string}>>` 或通过 `ctx.episodes.set(list)` 主动推送
选集列表。两种方式二选一（先到的生效）：
- **push**：任何时候调用 `ctx.episodes.set(list)` 上报；
- **pull**：声明 `episodes` 能力；当抽屉第一次打开、当前 epoch 还没有任何选集数据时，内核调用一次 `episodes(ctx)`。
校验：数组 ≤ 200 项；每项必须是对象；`name` 字符串 1..64 字符；`url` 字符串长度 ≤ 2048（可为空字符串，表示只展示不可跳转）。任何一项不合法 → **整次拒绝**。
示例：
```js
async episodes(ctx) {
  const r = await ctx.request('https://api.bilibili.com/pgc/view/web/ep/list?ep_id=123', { headers: { 'User-Agent': 'Mozilla/5.0' } });
  if (!r.ok) return [];
  const data = await r.json();
  return data.result.episodes.map(e => ({ name: e.title, url: e.link || '' }));
}
```

#### `playEpisode(ctx, ep)` → void
用户在抽屉「选集」分区选择某一集时调用。`ep` 即你上报的 `{name, url}` 对象（内核原样传入）。默认实现：若 `ep.url` 非空则 `ctx.navigate(ep.url)`（同域/声明域）；否则无动作。
```js
async playEpisode(ctx, ep) {
  // 选择器不能包含引号（白名单见 6.3）；用属性存在性选择或按索引取项
  const items = await ctx.dom.queryAll('.episode-list a');
  const item = items[0] || null; // 实际项目中按列表顺序/文本匹配 ep
  if (item) await ctx.dom.click(item);
  else if (ep.url) await ctx.navigate(ep.url);
}
```
> 注意：选择器禁止 `" ' \ < > \r \n`，所以在拼选择器时不要直接插入未经处理的任意字符串；若页面 DOM 复杂，建议用属性索引/循环 `ctx.dom.queryAll` 后按 `ctx.dom.text(handle)` 匹配。

#### `qualities(ctx)` → `Promise<Array<{name:string}>>` 或通过 `ctx.qualities.set(list, currentIndex)` 上报
清晰度列表。校验：数组 ≤ 50 项；`name` 字符串 1..64。`currentIndex` 可选（有限数字向下取整；越界或非法 = -1）。push/pull 规则同 episodes：抽屉首次打开且无数据时，若声明了 `qualities` 会调用一次 `qualities(ctx)`。

#### `setQuality(ctx, index)` → void（超时 10 秒）
用户在抽屉「清晰度」分区选择某个清晰度时调用。`index` 以**用户选择瞬间**内核里的列表为准（若插件重报了列表，旧 index 作废，选择动作会用新列表的 index）。插件应：用 `ctx.dom` 点击页面清晰度菜单切换；切换成功后重新 `ctx.qualities.set(新列表, 新当前项)`。注意：切换清晰度可能引发整页刷新 → iframe 重建，`onPageLoaded` 会再次调用，需要在其中重新上报并高亮当前清晰度。

自动设置清晰度推荐模式（内核不提供默认清晰度逻辑，也不在 Web 面板提供清晰度界面）：
```js
async onPageLoaded(ctx) {
  const want = await ctx.storage.get('quality');
  if (!want) return;
  // 等页面清晰度菜单出现 → 点开 → 按文本匹配 want → 点击 → 重报 qualities.set(...)
}
async setQuality(ctx, index) {
  const list = /* 当前列表 */;
  const name = list[index].name;
  // 点击页面清晰度菜单选择 name ...
  await ctx.storage.set('quality', name); // 记住用户偏好
  await ctx.qualities.set(list, index);
}
```

### 5.4 返回值/异常速查

| 现象 | 含义 | 内核行为 |
|---|---|---|
| 能力未在 `capabilities` 声明 | 不会调用 | 直接走默认 |
| `not-declared` / `not-implemented` | 声明了但没实现或没声明 | 回退默认 + 日志 |
| `plugin-error` | 插件函数抛异常 | 回退默认 + 日志 |
| 超时 | 5s（`setQuality` 10s）内未完成 | 回退默认 + 日志 |
| 返回 `undefined`（动作型） | 成功 | 不回退 |
| 返回 `false` / 抛错（`pickVideo`） | 无效 | 回退默认 |

---

## 6. ctx 工具 API 完整参考

`ctx` 是插件访问外界（页面、网络、存储、导航）的**唯一途径**。每个插件 iframe 独立拥有一个 `ctx`；所有方法都返回 Promise，失败时 reject 的 `Error` 带 `code` 属性（Message 形如 `code: message` 或 `code`）。工具调用默认超时 **70 秒**（各方法内部会另设更短超时，见下）。

### 6.1 `ctx.env`（只读数据，每次调用前刷新）

```ts
interface Env {
  pageUrl: string;        // 当前页面完整 URL；页面不在声明域时脱敏为 scheme://hostname/
  prevUrl: string;        // 上一个页面 URL；首次为空
  host: string;           // 当前页面 hostname（小写）
  plugin: { id: string; version: string };
  channel: { name: string; url: string; category: string; site: string };
  channelKey: string;     // 插件 id + ':' + 归一化频道 URL
  // 注：没有 route 字段；用 pageUrl/host 判断当前页面
}
```

- 不要在 `ctx.env` 上挂载或依赖额外字段；它是内核每次重建的新对象。
- 单插件多站点：按 `ctx.env.channel.site`（最稳）或 `ctx.env.host` 分支；不认识的站点可以 `return null`/`throw` 让内核回退默认。
- 域外时 `pageUrl/prevUrl` 只保留 `protocol//hostname/`（防泄漏路径与查询参数）。

### 6.2 `ctx.request(url, opts?)`

在原生层发 HTTP 请求（绕开 CORS），并返回统一包装对象。

```ts
ctx.request(url: string, opts?: {
  method?: 'GET'|'HEAD'|'POST'|'PUT'|'DELETE'|'PATCH'; // 默认 GET
  headers?: Record<string,string>;                     // 键值必须字符串
  body?: string;                                       // 默认 ''
  timeout?: number;                                    // 毫秒，默认 15000；内部上限 60000
}): Promise<{
  ok: boolean;      // GET/HEAD: 请求成功；其它方法: 状态码 200..399
  status: number;   // HTTP 状态码；网络错误时 0
  body: string;     // 响应体文本
  error: string;    // 失败原因（成功为空串）
  text(): Promise<string>;
  json(): Promise<any>; // body 不是合法 JSON 时 reject
}>
```

限制与行为：
- **并发 / 频率**：全局并发 ≤ 4；同一插件 ≤ 30 次/分钟（超限错误 `rate-limited`「请求过于频繁」）。
- **方法白名单**：`GET/HEAD/POST/PUT/DELETE/PATCH`。
- **header**：最多 64 项；key ≤ 128、value ≤ 8192；禁止含 CRLF；黑名单 header：`host, content-length, connection, upgrade, transfer-encoding, cookie`（会被移除或拒绝）。
- **Cookie**：仅当请求 URL 与插件**声明域**匹配时，原生才附加对应 WebView Cookie；否则不带 Cookie（匿名请求）。插件无法读取 Cookie（没有 `ctx.cookie.get`）。
- **超时**：默认 15000ms，最大 60000ms。
- **GET/HEAD**：走原生 `HttpFetcher`（http/https、重定向每跳公网校验、gzip、IDN、SSRF 阻断私网/环回/链路本地/保留地址），响应体上限约 8MB；返回 `status` 实际值或 200（实现返回 {ok:true,status:200,body,charset}）。
- **POST 等**：原生 `HttpURLConnection`（不自动跟随重定向；同样走公网地址校验），返回实际状态；`ok = status ∈ [200,399]`；`Content-Type` 默认 `application/json; charset=utf-8`；body 上限 8MB。
- 不返回响应 header。
- 错误对象：传输失败 `{ok:false, status:0, error:'...'}`；被限流等直接 reject（`error.code` 如 `rate-limited`）。

示例：
```js
const r = await ctx.request('https://api.example.com/list?page=1', {
  method: 'GET',
  headers: { 'User-Agent': 'Mozilla/5.0', 'Referer': 'https://www.example.com/' },
  timeout: 10000
});
if (r.ok) {
  const data = await r.json();   // 解析失败会 reject
  // 或 const txt = await r.text();
}
```

### 6.3 `ctx.dom`

对页面 DOM 的受控访问（只在声明域内生效，域外返回 `out-of-scope`）。

```ts
ctx.dom.query(selector: string): Promise<{__handle:string} | null>
ctx.dom.queryAll(selector: string): Promise<Array<{__handle:string}>>
ctx.dom.click(target: string | {__handle:string}): Promise<boolean>
ctx.dom.text(target: string | {__handle:string}): Promise<string>  // textContent（null 返回空串）；目标不存在则 reject not-found
ctx.dom.attr(target: string | {__handle:string}, name: string): Promise<string | null>
ctx.dom.wait(selector: string, timeoutMs?: number): Promise<{__handle:string} | null>
```

**选择器规则（硬限制）**：字符串非空、长度 ≤ 256，**禁止字符** `"`、`'`、`\`、`<`、`>`、`\r`、`\n`（这些字符出现在选择器里直接 `invalid-selector`）。选择器只作为 JSON 数据传给原生/内核，不会被拼进 JS 字符串。

**句柄（handle）**：`{__handle:'hN'}`，代表一个 DOM 元素快照。可以传给 `click/text/attr`。SPA 重渲染导致元素脱离文档时，内核会按「原选择器 + 原索引」自动重新解析一次；仍找不到则返回 `stale-handle`。句柄只在当前页面/当前 epoch 有效，整页导航后清空。

**`ctx.dom.wait`**：每 250ms 轮询一次选择器，默认 10000ms，最大钳制 30000ms；并发等待数量 ≥ 4 时立即失败 `too-many-waits`；超时返回 `null`（不抛异常）；期间页面整页导航会失败 `navigation-interrupted`。

**错误码**：`invalid-selector`、`invalid-handle`、`stale-handle`、`not-found`、`click-failed`、`invalid-attr`（name 为空或 >64）、`too-many-waits`、`out-of-scope`、`navigation-interrupted`。

示例：
```js
await ctx.dom.wait('.episode-list', 15000);
const items = await ctx.dom.queryAll('.episode-list a');
for (const h of items) {
  ctx.log(await ctx.dom.text(h)); // text 返回字符串（null 返回空串）
}
await ctx.dom.click('#playNext');
```

### 6.4 `ctx.video()`

主视频控制。返回一个 Promise，resolve 出控制对象 `ctl`；也可以直接在 Promise 上调用方法（等价）。

```ts
ctx.video(): Promise<Ctl> & Ctl
interface Ctl {
  play(): Promise<boolean>;       // 无主 video 返回 false
  pause(): Promise<boolean>;      // 设置手动暂停标记，抵抗内核自动拉起
  seek(delta: number): Promise<boolean>; // 秒；currentTime 钳制在 0..duration
  on(event: 'play'|'pause'|'ended', cb: (state)=>void): Promise<boolean>;
  refresh(): Promise<{found:boolean,currentTime:number,duration:number,paused:boolean,ended:boolean}>;
  // 初始 get 后填充的只读快照（不会自动更新，需 refresh() 或 on 事件）：
  currentTime?: number; duration?: number; paused?: boolean; ended?: boolean;
}
```

- 初始调用会执行一次「get」，返回 `state = {found,currentTime,duration,paused,ended}`。
- `on('play'|'pause'|'ended', cb)` 订阅页面视频事件（重复注册同一函数会被去重）；事件到达时回调参数为 `state`。
- 主 video 的选取：若声明并成功调用 `pickVideo`，优先用其结果（选择器/句柄）；否则默认选择「面积最大的可见 video」（若无可见则面积最大）。
- 未在声明域内时调用会失败 `out-of-scope`。
- 示例：
```js
const v = await ctx.video();
v.on('ended', () => ctx.log('ended'));
await v.pause();
```

### 6.5 `ctx.navigate(url)`

跳转到新页面（整页导航）。

```ts
ctx.navigate(url: string): Promise<boolean>
```

- 仅接受 `http://`、`https://`；否则错误 `invalid-url`。
- **目标 host 必须命中插件声明域**（见第 7 节），否则 `out-of-scope`。
- 成功：内核在当前页面所在 WebView 里 `openUrl(url, pushHistory=true, pluginId=当前插件)`；会记录历史、整页导航后 `epoch++` 重建 iframe 并再次触发 `onPageLoaded`；若当前在自定义全屏状态会先退出全屏。
- 失败错误：`invalid-url`、`out-of-scope`、`navigation-interrupted`（跳转期间旧调用作废）。

### 6.6 `ctx.episodes.set(list)`

主动上报选集（push）。

```ts
ctx.episodes.set(list: Array<{name:string, url?:string}>): Promise<boolean>
```

- 校验：数组 ≤ 200；每项必须是对象；`name` 必须是非空字符串且 ≤ 64 字符；`url` 必须是字符串且 ≤ 2048 字符（可为空串）。
- 校验失败（整次拒绝）：`invalid-list` / `too-many-episodes` / `invalid-item` / `invalid-name` / `invalid-url`。
- 只能在声明域内、当前活动插件/当前 epoch 有效，否则 `out-of-scope` 或 `navigation-interrupted`。
- 成功替换内核当前选集列表并同步给电视抽屉（push 优先于 pull）。
- 整页导航后清空；重建后需重新上报（或在 `onPageLoaded` 里再做一次）。

### 6.7 `ctx.qualities.set(list, currentIndex)`

主动上报清晰度（push）。

```ts
ctx.qualities.set(list: Array<{name:string}>, currentIndex?: number): Promise<boolean>
```

- 校验：数组 ≤ 50；每项对象；`name` 非空字符串 ≤ 64；`currentIndex` 若为有限数字则向下取整，越界/非数字为 -1。
- 错误码：`invalid-list` / `too-many-qualities` / `invalid-item` / `invalid-name`；域外 `out-of-scope`；`navigation-interrupted`。
- 抽屉会显示并高亮 `currentIndex` 对应项；用户点击某项时调用 `setQuality(ctx, index)`（以选择瞬间的列表为准）。

### 6.8 `ctx.storage.get(key)` / `ctx.storage.set(key, value)`

插件私有持久化存储（文件 `userdata/<pluginId>/storage.json`）。

```ts
ctx.storage.get(key: string): Promise<any | null>
ctx.storage.set(key: string, value: any): Promise<boolean>
```

- `key`：非空 ≤ 128 字符，不能含 CR/LF；否则 `invalid-key`。
- `value`：任意可 JSON 序列化的值；`undefined` 会被存为 `null`。
- 限制：单插件 ≤ 1MB；所有插件总量 ≤ 16MB。超限错误 `storage-limit` / `storage-total-limit`。
- 原子写；更新插件不覆盖 userdata；卸载默认保留；Web 可「清除数据」。
- 其它错误：`unknown-op`、`storage-error`。

```js
const last = await ctx.storage.get('quality');
await ctx.storage.set('history', { ep: 3, time: 120.5 });
```

### 6.9 `ctx.log(...args)`

```ts
ctx.log(...args: any[]): Promise<boolean>
```

- 每个参数：字符串原样；其它类型尝试 `JSON.stringify`，失败用 `String()`；用空格拼接。
- 单条消息超过 2000 字符截断；内存环形缓冲最多 200 条（同时写入 Android Logcat，tag 由内核决定）。
- 返回 `true`；失败（极少）不阻断。

### 6.10 工具超时表

| 调用 | 内核等待时间 |
|---|---|
| 默认 `tool()`（无专门配置） | 70000ms |
| `ctx.dom.wait(sel, t)` | t + 5000ms（t 默认 10000，最大 30000） |
| `ctx.request(..., {timeout:t})` | t + 8000ms（t 默认 15000，最大 60000 原生侧执行） |
| 工具调用期间页面整页导航 | 立即失败 `navigation-interrupted` |

---

## 7. 域门控与安全边界

### 7.1 声明域（declaredDomains）如何计算

打开频道/切换插件时，内核由以下内容合成声明域集合：

1. 该插件**所有** `channels[].url` 的注册域（eTLD+1，例如 `www.bilibili.com` → `bilibili.com`；内置简化 PSL 覆盖 `co.uk`、`com.cn`、`github.io` 等常见后缀）；
2. 该插件**所有** `channels[].options.loginUrl` 的注册域；
3. `plugin.json` 的 `domains[]`（每项取主机名：去空白、去前导 `.`、去端口/路径；例如 `api.bilibili.com`、`example.org`）。

匹配规则：`host === d` 或 `host` 以 `.` + `d` 结尾（子域名通配）。例如声明 `bilibili.com` 即覆盖 `www.bilibili.com`、`api.bilibili.com`。

### 7.2 域外（out-of-scope）行为

- 插件生命周期不因页面跳转到域外而结束（iframe 不销毁、插件不换）。
- 域外时：
  - `ctx.dom.*`、`ctx.video()`、`ctx.episodes.set`、`ctx.qualities.set` 失败并返回错误码 `out-of-scope`；内核回退默认行为。
  - 原生工具 `navigate` 目标 host 不在声明域 → `out-of-scope`。
  - `ctx.env.pageUrl/prevUrl` 被脱敏为 `protocol//hostname/`。
  - `onPageLoaded` 仍会触发（可据此判断当前页面并选择不动作）。
  - `ctx.request` 仍可调用（不受域门控阻断，但 Cookie 不附带；受 SSRF/限流约束）。
- 回到声明域后自动恢复生效。

### 7.3 安全模型边界（开发者需要知道的）

- 插件脚本运行在 `sandbox="allow-scripts"`（不透明源 iframe）中，插件间相互隔离；插件通过 `postMessage` 与内核通信（原生只接受已登记 iframe 的 instanceId + epoch）。
- 内核**不会**把 `window.__tvBrowserPlugin` 暴露到主页面；插件脚本只在沙箱 iframe 中执行。但主页面会暴露 `window.__tvKernel`（握手/工具结果/导航通道）与 `window.__tvBrowser`（内核默认播放控制，如 `ok/play/seek/next`），页面自身脚本可调用它们或伪造 `toolResult`；这是注入主世界实现的已知边界（见下方残余风险）。
- 选择器不拼接进 JS 字符串（以 JSON 数据传递）；有字符白名单与长度限制（6.3）。
- 原生桥对请求做：方法白名单、SSRF 公网地址校验（阻断私网/环回/链路本地/保留地址等）、header 清洗、Cookie 仅声明域附带、并发 ≤ 4、每插件 ≤ 30 次/分钟；存储限额；导航域限制。
- 已知残余风险（设计文档 R1–R7 有完整说明）：同一页面 realm 下仅能冒用当前已注入插件实例的身份（最多 1 个）；`addJavascriptInterface` 在 Android WebView 中对页面全部 frame 可见——插件 iframe 里可以直接看到并调用 `window.__tvNativeTool`（原生侧按 `pluginId+instanceId` 登记校验、只允许当前插件、域校验/SSRF/限流，但仍可绕过内核超时/大小封装；且 `window.__tvKernel`/`__tvBrowser` 对主页面可见，页面脚本可伪造工具结果）；DNS rebinding 的 TOCTOU 风险由 HttpFetcher 现状承担；同一渲染进程冻结不能完全隔离（插件工具调用有 5s/10s 能力超时与 70s 工具超时，但不是内存级隔离）；登录态 Cookie 由 WebView 天然记录，清除登录态按域清理可能不能覆盖所有 Path 变体。

---

## 8. 页面生命周期（env / navigation / epoch）

理解这一节能避免 90% 的「为什么我的上报/调用失效了」。

### 8.1 打开频道

1. Web 面板点击频道，调用 `POST /browser/open {name, url, pluginId, autoNext?}`。
2. 电视端 BrowserActivity 创建（或复用 singleTop 实例）并加载该 URL。
3. `onPageFinished` 后注入内核运行时（全屏引擎 + 内核默认能力 + 插件沙箱 iframe）。
4. 内核为当前插件生成 `instanceId`，创建隐藏 iframe（`sandbox="allow-scripts"`，`srcdoc` = BOOTSTRAP + main.js），iframe `name` 传入 boot JSON（包含 instanceId / epoch / plugin / capabilities / channel / channelKey）。
5. 脚本执行并注册 `window.__tvBrowserPlugin`；800ms 后（或立即）发送 hello → 内核完成握手 → 调用 `onPageLoaded(ctx)`、`pickVideo(ctx)`（若声明）。
6. 内核向 iframe 推送 `env`；此后每次能力调用/工具调用前都会带上最新 env。

### 8.2 整页导航（包括点击链接、表单、`ctx.navigate`、清晰度切换导致 reload）

- 正在进行的工具调用/能力调用 → 立即以 `navigation-interrupted` 失败。
- `epoch++`，旧 epoch 的所有回调丢弃；旧 iframe 被销毁；选集/清晰度/pickVideo/句柄/等待队列清空。
- 新页面 `onPageFinished` 重新注入、重新握握手、重新调 `onPageLoaded`/`pickVideo`。
- 历史栈每条记录 `{url, pluginId}`；BACK 回到旧记录时若 pluginId 不同则切换插件（重建 iframe）。

### 8.3 SPA 路由（pushState / replaceState / popstate / hashchange）

- **不换插件、不重建 iframe、不递增 epoch、不重新调用 onPageLoaded**。
- 只更新 `ctx.env`（`pageUrl/prevUrl` 等）；仍在声明域内则工具继续可用。
- 如果 SPA 切换剧集后页面内容变了，插件应通过监听自身逻辑或轮询（注意不要无限密集请求）重新 `ctx.episodes.set`。

### 8.4 切换频道 / 切换插件

- 电视抽屉里选频道（或 Web 再点频道）会 `loadUrl`；若新频道 pluginId 与当前不同：旧 iframe 销毁、清空上报数据、清空声明域/登录模式，然后按新插件重新注入；同插件则复用同一 iframe 但按 8.2 整页导航处理。

### 8.5 登录页

- `options.loginUrl` 可通过 Web 面板频道上的「登录」按钮打开；电视端仍注入同一插件。
- 登录期间内核临时允许第三方 Cookie（按登录 URL 的同源/匹配规则）以便扫码/账号登录；Cookie 由 WebView 的 CookieManager 持久化并在 onPause flush。
- 插件不需要也不能自己处理 Cookie；如页面需要已登录态，直接用 WebView 打开即可。

---

## 9. 电视端抽屉与遥控按键

### 9.1 抽屉三分区（顺序）

1. **清晰度**（仅当插件上报/返回了 qualities 数据时显示）
2. **选集**（仅当有 episodes 数据时显示）
3. **频道**（当前插件的全部频道，按分类/分组显示）

规则：
- 分区标题、分类/分组标题**不可聚焦**；无数据的分区不显示。
- 打开时焦点默认在当前正在播放的频道行（若找不到则第一行）。
- 方向键 ↑/↓ 线性跨分区移动（不回绕）；OK 激活；BACK/MENU/TAB 只收起抽屉。
- OK 激活行为：
  - 清晰度项 → 调用 `setQuality(index)`（10s 超时），随后收起抽屉；
  - 选集项 → `playEpisode(ep)`，随后收起抽屉；
  - 频道项 → 切台（可能切换插件），随后收起抽屉。
- 某次导航（epoch）后抽屉**第一次打开**时，如果还没有 episodes/qualities 数据且插件声明了 `episodes`/`qualities` 能力，会向插件拉取一次（pull）；插件在此期间主动 `set` 的数据优先（先到先得）。

### 9.2 遥控器按键映射（抽屉关闭时）

| 按键 | 行为 |
|---|---|
| MENU / TAB | 打开/收起抽屉（长按重复事件忽略） |
| DPAD_UP / DOWN / LEFT / RIGHT | 交给页面（网页默认处理焦点/滚动等）；抽屉打开时用于移动焦点 |
| DPAD_CENTER / ENTER | `window.__tvBrowser.ok()`（插件 `ok` 或默认点击播放按钮/切换 video） |
| MEDIA_PLAY_PAUSE | `togglePlay()` |
| MEDIA_PLAY / MEDIA_PAUSE | `play()` / `pause()` |
| MEDIA_FAST_FORWARD | `seek(+10)` |
| MEDIA_REWIND | `seek(-10)` |
| MEDIA_NEXT / MEDIA_PREVIOUS | `next()` / `prev()` |
| BACK | 若处于全屏（原生或 CSS 伪全屏）先退出全屏；否则返回上一页历史；无历史则退出 BrowserActivity |

> 浏览器没有首页/入口，电视端重新打开只能由手机 Web 面板触发。

---

## 10. 内核默认能力（未声明时做什么）

没有插件脚本、脚本不兼容（apiVersion/minKernel）、或对应能力未声明/未实现/出错/超时时，内核使用内置默认实现：

| 能力 | 默认行为 |
|---|---|
| `ok` | 点击页面播放按钮：` .bpx-player-ctrl-play, .txp_btn_play, .kui-play-icon-0, .vjs-big-play-button, .vjs-play-control, .txp-btn-play, .prism-play-btn, [aria-label=播放], [aria-label=暂停], [title=播放], [title=暂停]` 中**可见且文本/属性不含 fullscreen/全屏/next/下一/prev/上一** 的第一个；失败则切换主 video 播放状态 |
| `play` / `pause` / `togglePlay` | 控制主 video（`MANUAL_PAUSE` 标记：插件/用户手动暂停后，自动播放逻辑不会再把视频拉起） |
| `seek(delta)` | 主 video `currentTime += delta`，钳制 0..duration |
| `next` | 页面下一集按钮文本启发式（下一集/下集/下一期/下一回/next episode，排除「下一页」等）；无 URL 递增 |
| `prev` | 上一集按钮文本启发式（上一集/上集/前一集/上一话/上一期/previous），从后往前查找 |
| `fullscreen` | `window.__tvFullscreen.try()`：CSS 伪全屏优先（给播放器容器加 fixed 100vw/100vh），失败/需要时点页面全屏按钮 → 原生真实触摸 → requestFullscreen → CSS 兜底；最多尝试 12 次、间隔 1.5s |
| `pickVideo` | 面积最大的可见 video；否则面积最大的 video |
| `episodes` | 无默认启发式（不显示选集分区） |
| `qualities` / `setQuality` | 无默认逻辑（不显示清晰度分区） |
| 自动播放 | 内核每 1.5s 扫描页面所有 video，挂载 play/canplay/ended/pause：非 `MANUAL_PAUSE` 时抵抗外部 pause；`ended` 且 autoNext 开启时（5s 防抖）调用 `next()` |
| 自动连播开关 | 由 Web 面板的「自动连播」复选框（localStorage 记忆）随 `/browser/open` 的 `autoNext` 参数传入，默认 true；当前内核不读取 `plugin.json` 的 `defaults` 字段，插件无法单独覆盖自动连播开关 |

注：内核**不会**默认学习清晰度/选集（必须插件提供）。

---

## 11. 版本、更新与用户数据

- **版本比较**：`version` 按语义化数值比较；同仓库新版本 `>` 已装版本时 Web 显示「有更新」；同版本重装需先卸载或通过本地安装覆盖（同来源同版本允许安装）。
- **同 id 跨来源**：拒绝静默覆盖；Web 显示「来源冲突」，点「切换来源」并确认后（`switchSource=true`）覆盖，来源记录改为新仓库/本地。
- **apiVersion / minKernel**：见 4.4；不兼容时脚本不注入，频道数据仍可用（走默认）。
- **minUserdataVersion**：更新时若变化且存在 userdata → 标记过期；Web 提示清除数据；内核不执行自动迁移（migrations 本期不支持）。
- **卸载/清除数据**：卸载默认保留 userdata；Web 可勾选同时删除（`deleteData=true`）；「清除数据」删除 `userdata/<id>/` 并复位过期标记。
- **启动恢复**：安装过程若中断，启动时自动清理 `plugin_update/*.tmp`；`.bak` 在目标目录缺失时回滚，否则删除。

---

## 12. 错误码速查表

### 12.1 工具错误（`ctx.*` reject 的 Error.code 或 `ctx.request` 返回的 error）

| 错误码 | 来源 | 含义 / 处理 |
|---|---|---|
| `invalid-selector` | dom | 选择器不合法（空/过长/含禁止字符） |
| `invalid-handle` / `stale-handle` | dom | 句柄非法或已失效（重解析失败） |
| `not-found` | dom | click/text/attr 找不到元素 |
| `click-failed` | dom | 点击抛异常 |
| `invalid-attr` | dom | attr 名字为空或超 64 字符 |
| `too-many-waits` | dom | 同时等待 ≥ 4 个 |
| `out-of-scope` | dom/video/episodes/qualities/navigate | 当前页面或目标不在声明域 |
| `navigation-interrupted` | 所有工具/能力 | 页面整页导航导致本次调用作废 |
| `invalid-url` | navigate/request | 非 http/https 或格式错误 |
| `rate-limited` | request | 请求过于频繁（≤30 次/分钟/插件）或并发≤4 超限 |
| `invalid-key` | storage | key 为空/过长/含换行 |
| `storage-limit` / `storage-total-limit` | storage | 单插件 >1MB / 总量 >16MB |
| `unknown-op` / `storage-error` | storage | 非法操作/写入失败 |
| `invalid-list` / `too-many-episodes` / `too-many-qualities` / `invalid-item` / `invalid-name` / `invalid-url` | episodes/qualities | 上报校验失败（整次拒绝） |
| `unknown-tool` | 原生桥 | 未知工具名（内核版本不匹配） |
| `not-declared` / `not-implemented` / `plugin-error` / `tool-timeout` | 能力调用 | 未声明 / 没实现 / 抛异常 / 超时（内核会回退默认） |

### 12.2 安装/仓库/管理接口错误

接口返回统一 `{code:'ok'|'error', msg}`（GET `/browser/plugins` 为 `{code:0, ...}`）。常见 msg：`插件 id 不合法`、`插件清单缺少 channels`、`插件版本无效`、`未知能力`、`清单过大`、`插件数量超过上限`、`压缩比异常`、`路径非法`、`该插件来自其他来源，请先卸载或切换来源`、`仓库清单不是合法 JSON`、`拉取仓库清单失败`、`下载插件清单失败` 等——直接展示给用户排查即可。

---

## 13. Chrome 83 兼容基线

电视端系统 WebView 可能是 Chrome 83（实测 83.0.4103.120）。插件 `main.js` 与页面内运行的内核代码必须避免：

- `crypto.randomUUID`（Chrome 92+）→ 用 `Math.random()` 生成随机串；
- 沙箱 iframe 中 `localStorage` / `sessionStorage`（抛 `SecurityError`）→ 用 `ctx.storage`；
- `structuredClone`（Chrome 98+）→ 手写 JSON 深拷贝；
- 顶层 `await`（脚本不是 module）→ 用 async 函数/IIFE；
- 可选链/空值合并在 Chrome 83 支持，但 `??=`/`||=` 等较新语法（Chrome 85+）需避免；建议保守使用 ES2018 语法并本地用旧语法检查；
- 不要依赖 `requestFullscreen` 的自动成功（需要用户手势；内核已用原生触摸/ CSS 全屏兜底）。

---

## 14. 调试与常见问题

- **看日志**：`ctx.log(...)` 会进入内核环形日志并写 Android Logcat（`adb logcat` 可按 `TVBrowser`/内核 tag 过滤，见调试时 `logcat -d | grep -i tvKernel` 类似关键字）。
- **能力没被调用**：检查 `capabilities` 数组是否包含该名字；方法是否挂在 `window.__tvBrowserPlugin` 上且为函数；`apiVersion/minKernel` 是否兼容。
- **上报没有显示**：检查 `ctx.episodes.set/ctx.qualities.set` 是否返回 true；`name` 是否非空且 ≤64；`url` 是否 ≤2048；是否在声明域内；是否被随后的整页导航清空（需在 `onPageLoaded` 重新上报）。
- **`out-of-scope`**：页面 host 不在声明域。确认 `channels[].url` / `loginUrl` / `domains[]` 的 eTLD+1 覆盖了当前页面 host（例如 `www.example.com` 声明 `example.com` 即可，但 `sub.example.co.uk` 需要正确后缀）。
- **超时回退默认**：插件函数必须尽快返回；`setQuality` 最多 10s，其它 5s。长任务请先完成关键动作（点击/切换）再异步处理，或拆成多个调用。
- **请求 403/401**：尝试 `headers` 增加 `User-Agent` / `Referer`；注意 `Cookie`/`Host` 等 header 不允许手填，Cookie 由内核按声明域自动附带。
- **切集后状态丢失**：整页导航会清空选集/清晰度并要求重报；iframe 全局变量也会重置，必要时用 `ctx.storage` 保存。
- **Web 面板频道不显示**：插件是否启用、是否安装成功；`/browser/menu` 是否返回该插件的分组；重启插件管理页/强刷浏览器缓存（Ctrl+F5）。
- **本地安装报错**：检查 zip 根目录是否有 `plugin.json`、是否超 20MB/单文件 5MB/500 条目、是否含 `../` 路径。

---

## 15. 示例插件与已调研站点资料

### 15.1 随仓库提供的 Demo

| 包 | 说明 | 演示点 |
|---|---|---|
| `demo-channels` | 纯数据插件（813 频道，6 分类） | 只声明 `channels/categories`，不写脚本 |
| `demo-bilibili` | B 站示例（`ok/fullscreen/episodes/playEpisode/qualities/setQuality/onPageLoaded`） | `ctx.request` 拉接口、`ctx.dom` 点按钮、`ctx.storage` 记忆自动清晰度 |
| `demo-generic` | 通用选择器示例（`ok/play/pause/seek/next/prev`） | 声明部分能力，其余回退内核默认 |

对应源码在 `docs/demo-plugins/<id>/`，zip 可直接在 Web 插件管理上传。

### 15.2 已调研站点选择器（参考）

| 站点 | 播放器容器 | 全屏按钮 | 播放按钮 |
|---|---|---|---|
| 央视网 tv.cctv.com | `#_video_player` | `#player_fullscreen_player`、`.videoFull` | — |
| 哔哩哔哩 | `#bilibili-player-wrap` | `.bpx-player-ctrl-full`（注意跳过 `.bpx-player-ctrl-web` 网页全屏） | `.bpx-player-ctrl-play` |
| 爱奇艺 | `#video` | `playerButtons_fullScreenBtn__R0GRr` | — |
| 腾讯视频 | `.txp_videos_container` | `.txp_btn_fullscreen` | `.txp_btn_play` |
| 优酷 | `#ykPlayer` | `kui-toplayer-quanping`（拼音） | `.kui-play-icon-0` |
| 芒果 TV | `#mgtv-player-wrap` | — | — |

- B 站番剧选集接口示例：`https://api.bilibili.com/pgc/view/web/ep/list?ep_id=...`（需要 `User-Agent` header；仅适配番剧）；央视、地方台列表可从页面 DOM 抓取。
- 这些选择器随时可能随站点改版失效，遇到失效可在插件里调整；内核默认逻辑也内置了上述常见播放按钮/全屏按钮的启发式选择器。

---

## 16. 安装/管理接口（Web 面板与 HTTP）

以下接口由原生提供，供 Web 插件管理页使用；第三方工具需要时可直接调用（局域网 HTTP，无鉴权）。

| 方法与路径 | 作用 | 参数 / 返回 |
|---|---|---|
| `GET /browser/menu` | 获取合并后的频道菜单（来自所有已启用插件的频道） | `{code:0, categories:[{tag,name}], data:[{tag,name,category,pluginId,pluginName,vods:[{name,url,category,pluginId,loginUrl?,autoNextSelector?,site?}]}]}` |
| `POST /browser/open` | 电视端打开网页 | `{name, url, pluginId?, autoNext?}`（`autoNext=false` 关闭自动连播） |
| `GET /browser/repos` | 已添加仓库列表 | `{code:'ok', list:[...]}` |
| `POST /browser/repos` | 添加/刷新/删除仓库 | `action=add {url,name?}` / `action=refresh {id}` / `action=remove {id}` |
| `GET /browser/plugins` | 插件管理页总数据 | `{code:0, installed:[...], repos: catalog（含各仓库目录及 installed/hasUpdate/installedFromOther）, menu:{...}}` |
| `POST /browser/plugins` | 插件操作 | `action=install {repoId,id,switchSource?}` / `update {id}` / `uninstall {id,deleteData?}` / `toggle {id,enable}` / `reorder {ids}` / `checkUpdates` / `clearData {id}` |
| `POST /browser/installLocal` | 本地安装 | 表单字段 `file`（zip，multipart）或 `url`（单插件 plugin.json URL）；成功返回含插件信息（zip 含 `sha256`） |
| `POST /browser/cookieClear` | 清除登录态 | `{url}` 清除该域；`url` 留空清除全部 WebView Cookie |

- 返回值约定：管理类接口成功为 `{code:'ok', msg}`，失败 `{code:'error', msg}`；`/browser/plugins` GET、`/browser/menu` 为 `code:0`。**手工设置 Cookie 的 `POST /browser/cookie` 已按设计移除**（Cookie 由 WebView 登录天然记录，仅保留 `cookieClear`）。
- Web 面板已提供完整的插件管理页（频道视图 + 插件管理视图），一般无需直接调用这些接口；写自动化脚本/二次开发时可参考上表。

---

## 附：一个完整的脚本插件模板

```json
{
  "id": "example-site",
  "name": "示例站点",
  "version": "1.0.0",
  "apiVersion": 1,
  "desc": "演示完整能力",
  "capabilities": ["ok", "play", "pause", "seek", "next", "prev", "episodes", "playEpisode", "qualities", "setQuality", "onPageLoaded"],
  "domains": ["api.example.com"],
  "categories": [{ "tag": "drama", "name": "示例剧场" }],
  "channels": [
    {
      "name": "示例剧场首页",
      "url": "https://www.example.com/",
      "category": "drama",
      "options": { "site": "example", "loginUrl": "https://www.example.com/login" }
    }
  ]
}
```

```js
// main.js
(function () {
  var PLUGIN = {
    async onPageLoaded(ctx) {
      ctx.log('loaded', ctx.env.pageUrl, 'site=', ctx.env.channel.site);
      await ctx.dom.wait('video, #player', 10000);
      var eps = await loadEpisodes(ctx);
      if (eps.length) await ctx.episodes.set(eps);
      await ctx.qualities.set([{ name: '高清' }, { name: '标清' }], 0);
    },
    async ok(ctx) {
      var v = await ctx.video();
      if (v.paused) await v.play(); else await v.pause();
    },
    async play(ctx) { var v = await ctx.video(); return v.found === false ? false : v.play(); },
    async pause(ctx) { var v = await ctx.video(); return v.pause(); },
    async seek(ctx, delta) { var v = await ctx.video(); return v.seek(delta); },
    async next(ctx) {
      var btn = await ctx.dom.query('#next-ep');
      if (btn) { await ctx.dom.click(btn); return; }
      // 或：await ctx.navigate(...)
    },
    async prev(ctx) {
      var btn = await ctx.dom.query('#prev-ep');
      if (btn) await ctx.dom.click(btn);
    },
    async episodes(ctx) { return loadEpisodes(ctx); },
    async playEpisode(ctx, ep) {
      if (ep.url) { await ctx.navigate(ep.url); return; }
      // 否则在页面里查找并点击对应选集
    },
    async qualities(ctx) { return [{ name: '高清' }, { name: '标清' }]; },
    async setQuality(ctx, index) {
      // 点击页面清晰度菜单切换，并重报 qualities.set(..., index)
    }
  };

  async function loadEpisodes(ctx) {
    try {
      var r = await ctx.request('https://api.example.com/episodes', { headers: { 'User-Agent': 'Mozilla/5.0' } });
      if (!r.ok) return [];
      var data = await r.json();
      return (data.list || []).map(function (it) {
        return { name: String(it.title || '未命名'), url: String(it.url || '') };
      });
    } catch (e) {
      ctx.log('loadEpisodes error', e && e.code, e && e.message);
      return [];
    }
  }

  window.__tvBrowserPlugin = PLUGIN;
})();
```

> 提醒：`ctx.env` 在每次能力/工具调用前刷新，不要在闭包里长期缓存它作判断；整页导航后所有状态重置，需要在 `onPageLoaded` 内重新初始化。
