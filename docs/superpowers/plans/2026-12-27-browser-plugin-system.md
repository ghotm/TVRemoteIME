# 网页视频插件体系 实现计划

> **面向 AI 代理的工作者：** 必需子技能：使用 subagent-driven-development（推荐）或 executing-plans 逐任务实现此计划。步骤使用复选框（`- [ ]`）语法来跟踪进度。

**目标：** 按 `docs/browser-plugin-design.md` 把「网页视频」从内置频道/内置适配重构为「程序只做插件容器」：插件管理（仓库/本地 zip/更新/启停）、沙箱 iframe 运行时与 8 项工具 API、频道合并到 Web 与电视抽屉、抽屉三分区（清晰度/选集/频道）、Web 插件管理页、Demo 插件与插件开发文档；完成后全量 `javac` 编译 0 error。

**架构：** 原生 `PluginStore` 管理 `filesDir/browser/` 下的仓库快照、插件目录与用户数据；`BrowserRequestProcesser` 暴露 `/browser/repos`、`/browser/plugins`、`/browser/installLocal`、`/browser/menu`、`/browser/open`、`/browser/cookie*`。`BrowserActivity` 从 `PluginStore.getMergedMenu()` 取频道，按当前频道 `pluginId` 只注入一个 `sandbox="allow-scripts"` iframe（srcdoc 内 BOOTSTRAP 构造 `ctx`，postMessage 与页面内核桥通信，原生 `NativeToolBridge` 执行 request/storage/log/navigate 等）；内核默认播放/全屏/连播逻辑保留为能力未声明时的回退。Web 端 `page_browser.js` 改为「频道」+「插件管理」视图。

**技术栈：** Android Java（minSdk 21、targetSdk 36）、系统 WebView（电视为 Chrome 83 基线）、NanoHTTPD、Vue 3 + Element Plus（script 引入无构建）。

**规格：** `docs/browser-plugin-design.md`（D1-D12、R1-R7、第 10 节 6 步）。执行者必须两份都读。

## 全局约束

- 一律简体中文注释与文案；不引入新第三方依赖；不改 `AGENTS.md`、CI 配置、凭据文件。
- 电视 WebView 基线 Chrome 83：插件与内核运行时不得使用 `crypto.randomUUID`、沙箱 `localStorage`、`structuredClone`、顶层 `await`；唯一可用随机/存储为 `Math.random` 与 `ctx.storage`。
- 选择器只能作为 JSON 数据参数传递，绝不拼接进 JS 字符串；选择器 ≤256 字符，禁止 `"` `'` `\` `<` `>` `\r` `\n`。
- 每页只注入当前频道所属的一个插件 iframe；无 `match`、无多插件仲裁、无「任意网址打开」。
- 插件 iframe `sandbox="allow-scripts"`（无 `allow-same-origin`），不向 iframe 注入任何高权限原生桥；`addJavascriptInterface` 全 frame 可见，原生侧必须自行做参数白名单/SSRF/限流。
- 领域门控：`ctx.dom.*`/`ctx.video()`/`ctx.episodes.set`/`ctx.qualities.set` 仅在当前页面 host 命中插件声明域（`channels[].url`/`options.loginUrl` 的 eTLD+1 + `plugin.json` 的 `domains[]`）时生效；域外返回 `out-of-scope`、`env.pageUrl/prevUrl` 脱敏为 `scheme://host/`。
- `ctx.request` 仅对声明域附带 WebView Cookie；其它域匿名；无 `ctx.cookie.get`。
- 数据上限：`episodes` ≤200 项（name≤64、url≤2048），`qualities` ≤50 项（name≤64），超限整次拒绝；`storage` 每插件 ≤1MB、总 ≤16MB；`log` ≤200 条；`dom.wait` timeout ≤30s、并发 ≤4；`request` 并发 ≤4。
- 能力以 `plugin.json` 的 `capabilities` 为准：声明未实现→回退默认并记日志；实现未声明→不调用；异常/超时（默认 5s，`setQuality` 10s）回退默认。
- 当前工作区已有未提交的步骤①草稿：`browser/PluginStore.java`（新建）、`server/BrowserRequestProcesser.java`（已改造路由）、`docs/browser-plugin-design.md`（已定稿）。先验证再提交，不要重复实现。
- 无本地 Android SDK；验证用 `/usr/bin/javac` 全量编译（环境见「验证命令」）、`node --check`、mock + playwright。只由代理 `git commit`，`git push` 由用户执行。
- 版本号本次不改（待实机验证后再升 13 / 2.1.0）。

## 审查重点（Review Focus）

1. **插件能力声明与实现的错配**：`capabilities` 声明了但 `__tvBrowserPlugin` 缺方法 / 超时 / 抛错 → 必须回退内核默认且不影响播放；未声明但实现了 → 不调用。由任务 2 的单测/JS 测试覆盖。
2. **跨域门控失效**：跳到第三方域后 `ctx.dom.*`/`ctx.video()`/`episodes.set`/`qualities.set` 仍能操作页面，或 `env.pageUrl` 泄露完整 URL；回到声明域应恢复。由任务 2 的 mock 页面 + 断言覆盖。
3. **导航代数（nav epoch）竞态**：整页跳转后旧 iframe 的在途调用/消息必须立即失败，新 iframe 重握手后 `onPageLoaded` 重放；SPA 路由不销毁 iframe 只更新 env。由任务 2 覆盖。
4. **切台/历史 BACK 的插件归属错误**：抽屉切到另一插件频道必须销毁旧 iframe、清空 episodes/qualities、按新插件重算门控/Cookie；BACK 恢复历史记录的 `pluginId`；同插件切台保持。由任务 1/3 覆盖。
5. **抽屉焦点与选择**：清晰度→选集→频道线性移动，空分区不显示，打开时焦点在当前频道；OK 选择后收起抽屉；BACK 只收抽屉；长按 MENU/TAB 不反复翻转。由任务 3 覆盖。
6. **插件安装/更新/删除与用户数据**：zip slip、大小/压缩比上限、同 id 跨来源拒绝、更新不动 userdata、卸载默认保留 userdata、原子写失败回滚。由任务 1（复用 PluginStore 已有实现）复核并加验证脚本。

---

## 文件结构

| 文件 | 职责 | 状态 |
|---|---|---|
| `IMEService/src/main/java/com/android/tvremoteime/browser/PluginStore.java` | 插件仓库/安装/更新/启停/排序/合并菜单/运行时元数据 | 已新建（未提交），任务 1 复核 |
| `IMEService/src/main/java/com/android/tvremoteime/server/BrowserRequestProcesser.java` | `/browser/*` HTTP 接口 | 已改（未提交），任务 1 复核 |
| `IMEService/src/main/java/com/android/tvremoteime/browser/BrowserActivity.java` | WebView 容器、插件 iframe 注入、内核运行时 JS、NativeToolBridge、抽屉三分区、按键 | 任务 1-3 改造 |
| `IMEService/src/main/res/raw/page_browser.js` | Web 频道视图 + 插件管理页 | 任务 4 重写 |
| `IMEService/src/main/res/raw/app_api.js` | `urls` 增补插件接口路径 | 任务 4 修改 |
| `IMEService/src/main/res/raw/style.css` | 插件管理页样式 | 任务 4 追加 |
| `IMEService/src/main/res/raw/browser_channels.json` | 内置种子（迁移后删除） | 任务 5 删除 |
| `docs/demo-plugins/demo-channels/` | 纯数据 Demo 插件（plugin.json + zip） | 任务 6 创建 |
| `docs/demo-plugins/demo-bilibili/` | 脚本 Demo 插件（ok/fullscreen/episodes/qualities/setQuality/storage） | 任务 6 创建 |
| `docs/demo-plugins/demo-generic/` | 通用选择器 Demo 插件 | 任务 6 创建 |
| `docs/browser-plugin-docs.md` | 插件开发文档（API 参考、禁用 API、各站资料、Demo 用法） | 任务 6 创建 |
| `IMEService/src/main/AndroidManifest.xml` | 无需新增 Activity（沿用 BrowserActivity） | 不变 |

## 验证命令

```bash
# 全量 Java 编译（需先把新增 Java 文件追加进 /tmp/opencode/srcs_all4.txt；新增 raw 资源需补 /tmp/opencode/rstub/com/android/tvremoteime/R.java）
cd /workspace/TVRemoteIME/TVRemoteIME
DLN=$(cat /tmp/opencode/dlnalibs.txt | tr '\n' ':' | sed 's/:$//')
/usr/bin/javac -encoding UTF-8 -nowarn \
  -cp "/tmp/opencode/android-sdk/android-36/android.jar:IMEService/libs/nanohttpd-2.2.0.jar:IMEService/libs/qrcode-core-3.2.1.jar:$DLN:/tmp/opencode/recyclerview_aar/classes.jar:/tmp/opencode/annotation.jar:/tmp/opencode/collection.aar:/tmp/opencode/core_aar/classes.jar" \
  -d /tmp/opencode/classesFull @/tmp/opencode/srcs_all4.txt
# 预期：exit 0，无 error

# 前端语法
for f in IMEService/src/main/res/raw/page_browser.js IMEService/src/main/res/raw/app_api.js; do node --check "$f" || exit 1; done

# 本地 UI 冒烟（mock 8899 + playwright chromium）
python3 /tmp/opencode/mock_srv.py &   # 若未运行
python3 /tmp/opencode/test_browser.py
```

---

### 任务 1：内核插件管理接口复核与提交（步骤①）

**文件：**
- 复核：`IMEService/src/main/java/com/android/tvremoteime/browser/PluginStore.java`
- 复核：`IMEService/src/main/java/com/android/tvremoteime/server/BrowserRequestProcesser.java`
- 复核：`docs/browser-plugin-design.md`
- 测试：`/tmp/opencode/test_plugin_store.py`（临时脚本，不入库）

**Interfaces（已存在，后续任务依赖）：**
- `PluginStore(Context)`；`JSONObject getMergedMenu()` → `{categories:[{tag,name}], data:[{tag,name,category,pluginId,pluginName,vods:[{name,url,category,pluginId,loginUrl?,autoNextSelector?,site?}]}]}`；`JSONArray getEnabledPluginsRuntime()` → 每项 `{id,name,version,apiVersion,domains?,capabilities?,categories,channels,script}`；`JSONArray listInstalledPlugins()`；`JSONArray listRepositories()`；`JSONArray getCatalog()`；`String getPluginDir(String)`；`File getUserdataDir(String)`；`void clearUserdata(String)`；`static int compareVersions(String,String)`。
- `BrowserRequestProcesser` 路由：GET `/browser/menu`、`/browser/plugins`、`/browser/repos`；POST `/browser/repos`（action=add/remove/refresh）、`/browser/plugins`（action=install/update/uninstall/toggle/reorder/checkUpdates/clearData）、`/browser/installLocal`（url 或 multipart file）、`/browser/open`（name,url,pluginId,autoNext）、`/browser/cookie`、`/browser/cookieClear`。

- [ ] **步骤 1：检查路由与设计一致**
  - 确认 `isRequest` 不再接受 POST `/browser/menu`；GET `/browser/menu` 返回 `getMergedMenu()`；`/browser/open` 读取 `pluginId` 并 `putExtra("pluginId", ...)`。
  - 确认 `PluginStore.validateManifest` 不校验 `match`；`installFromZip` 有路径穿越/总量/单文件/条目/压缩比校验；`plugins.json` 读改写同一 `GLOBAL_LOCK` 且 `atomicWrite` tmp+rename。
  - 若发现与 `docs/browser-plugin-design.md` 冲突，直接修正并在 `progress.md` 记录。

- [ ] **步骤 2：编译与接口冒烟**
  - 跑「验证命令」全量 javac（若未加入 `srcs_all4.txt` 先追加 `PluginStore.java`），预期 exit 0。
  - 用 Python 直接对 `PluginStore` 逻辑无法单测（Android 依赖），改为：对 `BrowserRequestProcesser.java` 用 javac 已编译通过即可；检查 `PluginStore` 中 zip 路径校验代码存在（`grep -n "sanitizeAssetPath\\|ZipEntry\\|MAX_"`）。

- [ ] **步骤 3：Commit**
  - `git add IMEService/src/main/java/com/android/tvremoteime/browser/PluginStore.java IMEService/src/main/java/com/android/tvremoteime/server/BrowserRequestProcesser.java docs/browser-plugin-design.md`
  - `git commit -m "feat(browser): 插件管理器 PluginStore 与 /browser 插件管理接口（步骤①）"`

---

### 任务 2：BrowserActivity 内核改造（频道/插件归属/抽屉数据源/历史栈）

**文件：**
- 修改：`IMEService/src/main/java/com/android/tvremoteime/browser/BrowserActivity.java`

**Interfaces：**
- 新增字段 `private PluginStore pluginStore;`、`private JSONArray pluginRuntime = new JSONArray();`、`private String currentPluginId = "";`
- `ChannelItem` 新增 `String pluginId; String site;`（保留 name/url/loginUrl/selector/tag/groupName/category 以兼容现有方法）。
- `loadChannels()` 改为：`JSONObject menu = pluginStore.getMergedMenu();` 遍历 `menu.optJSONArray("data")` 的 `vods[]`，把 `pluginId`、`site`、`loginUrl`、`autoNextSelector` 读入 `ChannelItem`。
- `historyStack` 类型改为 `List<HistoryEntry>`（内部类 `HistoryEntry{String url; String pluginId;}`）；`openUrl(String url, boolean pushHistory)` 写入当前 `currentPluginId`；`navigateBack()` 回退时恢复 `pluginId`。
- 新增 `private void applyChannelPlugin(String pluginId)`：若与 `currentPluginId` 不同则清空 `episodes/qualities`、销毁旧 iframe、更新 `currentPluginId` 并重建注入；相同则保持。
- `openUrl` 内 `findChannel` 后同步 `currentPluginId = ch.pluginId`（若频道有 pluginId），并调用 `applyChannelPlugin`。
- `switchToChannel(int idx)` 先 `applyChannelPlugin(target.pluginId)` 再 `openUrl`。
- 删除 `browser_menu.json` 读取与 `categoryNameOf` 的旧内置分类映射依赖（分类名改为从 `pluginStore.getMergedMenu()` 的 `data[].name`/`category` 取；或保留 fallback）。

- [ ] **步骤 1：改造字段与 ChannelItem**
  - 在 `BrowserActivity` 增加 `PluginStore` 初始化（onCreate / onNewIntent 前确保 `pluginStore = new PluginStore(this)`），`refreshRuntime()` 调 `getEnabledPluginsRuntime()`。
  - `ChannelItem` 增加 `pluginId`/`site`，`loadChannels()` 改从 `getMergedMenu()` 读取；无已安装插件时 drawer 为空并显示提示「请先在 Web 端插件管理安装插件」。

- [ ] **步骤 2：历史栈与插件归属**
  - 实现 `HistoryEntry` 与 `applyChannelPlugin`；`switchToChannel`、`navigateBack`、`onNewIntent` 按上述规则处理。
  - 注意 `applyChannelPlugin` 在无 WebView/未加载时仅记录 id，待 `injectPageScripts` 时再注入。

- [ ] **步骤 3：编译与冒烟**
  - 全量 javac（若新增内部类不影响签名）预期 exit 0。
  - mock + playwright 仅覆盖 Web 端（BrowserActivity 需真机，无法本地跑）；用 `grep -n "browser_menu.json"` 确认不再读取旧文件。

- [ ] **步骤 4：Commit**
  - `git commit -m "refactor(browser): BrowserActivity 频道数据改读插件合并菜单，记录插件归属与历史栈"`

---

### 任务 3：沙箱 iframe 运行时 + 工具 API 桥 + 能力分发

**文件：**
- 修改：`IMEService/src/main/java/com/android/tvremoteime/browser/BrowserActivity.java`
- 测试：`/tmp/opencode/test_kernel_js.py`（临时，不入库）

**Interfaces（JS 与原生协议，后续任务/文档依赖）：**
- 原生：`NativeToolBridge`（`addJavascriptInterface(new NativeToolBridge(), "__tvNativeTool")`）方法 `@JavascriptInterface public void call(String pluginId, String instanceId, String callId, String tool, String argsJson)`；结果通过 `window.__tvKernel.toolResult(callId, ok, json)` 回传。
- 原生 `doNativeRequest(url, method, headersJson, body, timeoutMs)` 保留；`request` 工具按声明域附带 Cookie（`CookieManager.getInstance().getCookie(url)`），非声明域不附带；URL 需 `validateHttpUrl`/`HttpFetcher` 公网校验。
- 原生 `storage`：`filesDir/browser/userdata/<pluginId>/storage.json`（≤1MB/插件，总≤16MB）；`log`：`Log.d` 环形 200；`navigate`：仅声明域 + `openUrl(url,true)`；`episodes`/`qualities`：更新抽屉数据（任务 4 接管 UI）。
- 内核 JS（主页面注入）：`window.__tvKernel = { epoch, plugin, channel, pageUrl, prevUrl, frames, ready, invoke(cap,args,fallback), toolResult(callId,ok,json), ... }`；`window.__tvBrowser = { ok, play, pause, togglePlay, seek, prev, next, fullscreen, pickVideo, episodes, playEpisode, qualities, setQuality, toggleDrawer }`（仅内核内部使用，主页面不暴露 `__tvBrowserPlugin`）。
- iframe srcdoc：`<!doctype html><html><body><script>` + BOOTSTRAP（构造 `ctx`：`env`, `request`, `dom`, `video`, `navigate`, `episodes.set`, `qualities.set`, `storage`, `log`）+ 插件 `main.js`（`</script` 转义为 `<\/script`）。BOOTSTRAP 通过 `postMessage({__tv:1, instanceId, type:'hello'|'tool'|'result', ...})` 通信；`instanceId` 由原生 `UUID.randomUUID()` 生成并在创建 iframe 时登记到 `window.__tvKernel.frames`。
- 能力调用：`invoke(cap, args, fallback)` 若 `capabilities` 含 cap 且 `window.__tvBrowserPlugin[cap]` 是函数 → 经 postMessage 调插件并 await（默认超时 5s，setQuality 10s），异常/超时/返回 undefined → `fallback()`；否则直接 `fallback()`。
- 导航生命周期：`injectPageScripts(url)` 先 `window.__tvKernel.beginNavigation(newUrl)`（epoch++、清空 episodes/qualities、旧 in-flight reject `navigation-interrupted`），再重建 iframe（仅当当前插件变化或整页导航后），重握手（hello）后调用 `onPageLoaded(ctx)`；SPA 路由通过 `history.pushState/replaceState` 包装或 `onPageFinished` 仅更新 env。
- 域门控：`declaredDomains(plugin)` 由原生传入（`channels[].url`/`loginUrl` 的 eTLD+1 + `domains[]`），主页面 JS 用 `location.hostname` 判断（eTLD+1 原生预计算传入列表，JS 只做后缀匹配），域外 `ctx.env.pageUrl/prevUrl` 脱敏；`dom.*`/`video()`/`episodes.set`/`qualities.set` 返回 `{ok:false,error:'out-of-scope'}`。
- DOM 句柄：`dom.query/queryAll` 返回 `{__handle:'hN'}`，原生/主页面映射表 `handles[id]={selector, el}`；`click/text/attr` 接受选择器或句柄；悬空按 selector 重解析一次；`dom.wait` 250ms 轮询 ≤30s，并发 ≤4。
- `video` 工具：主页面 `findVideo()` 取最大可见 video（或 `pickVideo` 返回选择器/句柄解析）；`play/pause/seek/currentTime/duration/paused/ended`；`on(event,cb)` 转发 play/pause/ended 到 iframe。

- [ ] **步骤 1：编写 JS 协议冒烟测试（先在 Node 中）**
  - 写 `/tmp/opencode/test_kernel_js.py` 或 node 脚本：抽取 `buildFullscreenEngineJs` 与新增 `buildKernelRuntimeJs` 的字符串，断言包含 `__tvKernel`、`__tvNativeTool`、`postMessage`、`out-of-scope`、`navigation-interrupted`、`allow-scripts`、`srcdoc`；对抽取的 JS 跑 `node --check`。

- [ ] **步骤 2：实现原生 NativeToolBridge 与注入**
  - 替换 `NativeRequestBridge` 为 `NativeToolBridge`（保留 `__tvNativeRequest` 兼容或移除；设计上仅 `__tvNativeTool`），实现 `call` 分发 `request/storage/log/navigate/episodes/qualities`；`addJavascriptInterface` 注册。
  - `injectPageScripts` 改为注入 `buildFullscreenEngineJs() + buildKernelRuntimeJs(channel, pluginRuntime, epoch...)`；删除旧 `buildHelperJs`/`buildCustomJsWrapper`/`buildAutoPlayAndNextJs` 中旧 `__tvBrowserPlugin` 主页面钩子（可保留内核默认逻辑函数在 `buildKernelRuntimeJs` 内）。
  - 创建 iframe：`WebView` 主页面 `document.createElement('iframe')`，`sandbox="allow-scripts"`，`srcdoc=...`，插入 body；记录 `instanceId` 到原生登记集合（`Set<String> registeredInstances`）。

- [ ] **步骤 3：实现工具与能力分发**
  - BOOTSTRAP：`ctx` 8 项工具 + `__tvBrowserPlugin` 注册；`hello` 握手；能力调用转发；`episodes.set`/`qualities.set` 校验上限并 postMessage；`ctx.video()` 走 `videoEvent`。
  - 主页面内核：`invoke` 分发默认实现（保留旧 `ok/togglePlay/play/pause/seek/prev/next/clickPlayBtn/clickPrevByText/clickNextByText` 逻辑迁移）、`pickVideo`、`dom`/`video` 句柄、`episodes`/`qualities` 上报缓存。
  - `injectPageScripts` 重注入时 `window.__tvKernel.beginNavigation` 清空上报、递增 epoch。

- [ ] **步骤 4：编译与 JS 校验**
  - 全量 javac exit 0；抽取的新增 JS `node --check` 通过；确认主页面源码中不再出现 `window.__tvBrowserPlugin =`（只允许 iframe srcdoc 字符串内）。

- [ ] **步骤 5：Commit**
  - `git commit -m "feat(browser): 插件沙箱 iframe 运行时、工具 API 桥与能力分发（步骤②）"`

---

### 任务 4：抽屉三分区（清晰度/选集/频道）与焦点模型

**文件：**
- 修改：`IMEService/src/main/java/com/android/tvremoteime/browser/BrowserActivity.java`

**Interfaces：**
- 新增 `private final List<DrawerRow> drawerRows`（`DrawerRow{int type; String title; String name; int index; String url; String pluginId;}`，type=0 标题不可聚焦 / 1 清晰度 / 2 选集 / 3 频道）。
- `episodes`（`List<Episode>` ≤200）、`qualities`（`List<String>` ≤50）、`currentQualityIndex`、`episodesEpoch/qualitiesEpoch`。
- `buildDrawer()` 按「清晰度→选集→频道」顺序生成行；无数据分区不显示；`drawerSelected` 为可聚焦行索引；打开时定位到当前频道行。
- `moveDrawerSelection(delta)` 跳过标题行、顶底不回绕；`dispatchKeyEvent` 抽屉内 OK：type=1 → `invokePlugin('setQuality', index)`（超时 10s），type=2 → `invokePlugin('playEpisode', ep)`，type=3 → `switchToChannel`，随后 `closeDrawer()`；BACK/MENU/TAB 只关闭抽屉。
- 首次打开抽屉且当前 nav epoch 尚无上报数据时，触发一次 `episodes(ctx)`/`qualities(ctx)` pull（若 capabilities 声明）。

- [ ] **步骤 1：数据模型与构建**
  - 实现 `Episode`/`Quality`/`DrawerRow`；从插件上报（任务 3 回调）更新列表并 `buildDrawer()`；`onPageFinished` 新 epoch 清空。
- [ ] **步骤 2：焦点与按键**
  - 重写 `buildDrawer`/`openDrawer`/`moveDrawerSelection`/`updateDrawerHighlight` 适配三分区；OK 分发按类型调用能力并收起；BACK 仅收抽屉。
- [ ] **步骤 3：验证与提交**
  - 全量 javac 0 error；`grep -n "buildDrawer\\|setQuality\\|playEpisode"` 确认调用链。
  - `git commit -m "feat(browser): 抽屉清晰度/选集/频道三分区与焦点模型（步骤④）"`

---

### 任务 5：Web 插件管理页 + 频道视图改造

**文件：**
- 重写：`IMEService/src/main/res/raw/page_browser.js`
- 修改：`IMEService/src/main/res/raw/app_api.js`（`urls` 增 `browserPlugins:'/browser/plugins'`、`browserRepos:'/browser/repos'`、`browserInstallLocal:'/browser/installLocal'`）
- 修改：`IMEService/src/main/res/raw/style.css`（追加 `.tv-browser-*` 插件管理样式）

**Interfaces（后端已存在）：**
- GET `/browser/menu` → `{categories,data}`；GET `/browser/plugins` → `{code:0, installed, repos, menu}`；GET `/browser/repos` → `{code:"ok", list}`；POST `/browser/repos {action:"add"|"remove"|"refresh", url?, name?, id?}`；POST `/browser/plugins {action:"install"|"update"|"uninstall"|"toggle"|"reorder"|"checkUpdates"|"clearData", ...}`；POST `/browser/installLocal`（`url` 或 multipart `file`）；POST `/browser/open {name,url,pluginId,autoNext}`；POST `/browser/cookie`、`/browser/cookieClear`。

- [ ] **步骤 1：重写 page_browser.js 视图**
  - 视图：`channels`（频道：插件合并菜单，分类切换、搜索、分组网格、点击 `openChannel` 传 `pluginId`；登录按钮仅当频道有 `loginUrl`；不再有「任意网址打开」入口）、`plugins`（插件管理：仓库源列表/添加/删除/刷新；已安装插件列表：名称/版本/启用开关/更新/卸载/清除数据/排序上移下移；仓库目录：安装/更新按钮；「检查更新」；「本地安装」zip 上传与清单 URL 输入；错误提示 toast）。
  - 删除旧 `config`（自定义配置 JSON 编辑/上传/导出）与手工 Cookie 同步视图；保留「清除登录态」按钮（调用 `/browser/cookieClear`）。
  - `openChannel` 请求体加 `pluginId: v.pluginId`；本地 zip 上传使用 `api.postForm('/browser/installLocal', fd)`（FormData 字段名 `file`）。
- [ ] **步骤 2：app_api.js urls 与样式**
  - 增补 `urls.browserPlugins/browserRepos/browserInstallLocal`；`style.css` 追加插件管理布局样式（列表卡片、操作行、空态）。
- [ ] **步骤 3：本地验证与提交**
  - `node --check` page_browser.js/app_api.js；mock `/tmp/opencode/mock_srv.py` 增加对应 mock（或直接跑现有），playwright 打开页面确认频道视图/插件管理视图渲染 0 pageerror。
  - `git commit -m "feat(web): 网页视频改为插件管理页与插件频道视图（步骤⑤）"`

---

### 任务 6：移除内置种子与旧逻辑

**文件：**
- 删除：`IMEService/src/main/res/raw/browser_channels.json`（先确认无 R.raw 引用）
- 修改：`IMEService/src/main/java/com/android/tvremoteime/server/BrowserRequestProcesser.java`（删除旧 `handleSaveMenu`/`loadSeedMenu`/`saveMenuFile` 及 `R.raw.browser_channels` 引用）
- 修改：`IMEService/src/main/java/com/android/tvremoteime/browser/BrowserActivity.java`（删除旧 `buildHelperJs`/`buildCustomJsWrapper`/`buildAutoPlayAndNextJs` 与 `customJs` 旧注入路径；若任务 3 已合并迁移则仅清理残留）
- 修改：`/tmp/opencode/rstub/com/android/tvremoteime/R.java`（去掉 `browser_channels`，编译用临时桩；不入库）

- [ ] **步骤 1：清理并编译**
  - `grep -rn "browser_channels\\|browser_menu.json" IMEService/src/main` 预期无引用；全量 javac exit 0。
- [ ] **步骤 2：Commit**
  - `git commit -m "refactor(browser): 移除内置频道种子与旧自定义配置注入逻辑（步骤③）"`

---

### 任务 7：Demo 插件与插件开发文档

**文件：**
- 创建：`docs/demo-plugins/demo-channels/plugin.json`、`docs/demo-plugins/demo-channels.zip`
- 创建：`docs/demo-plugins/demo-bilibili/plugin.json`、`main.js`、`demo-bilibili.zip`
- 创建：`docs/demo-plugins/demo-generic/plugin.json`、`main.js`、`demo-generic.zip`
- 创建：`docs/browser-plugin-docs.md`

**要求：**
- `demo-channels`：纯数据，从旧 `browser_channels.json` 迁移 808 频道 + 10 影视（不随 APK 内置），`capabilities: []`。
- `demo-bilibili`：`capabilities: ["ok","fullscreen","episodes","playEpisode","qualities","setQuality","onPageLoaded"]`；`episodes` 通过 `ctx.request('https://api.bilibili.com/pgc/view/web/ep/list?...')` 演示跨域；`setQuality` 用 `ctx.dom`；`onPageLoaded` 用 `ctx.storage` 记忆清晰度。
- `demo-generic`：`capabilities: ["ok","play","pause","seek","next","prev"]`，用通用选择器，其余回退内核默认。
- 每个 demo 目录内提供 `plugin.json` +（脚本）`main.js`；用 Python zipfile 打包成 `docs/demo-plugins/<id>.zip`（zip 内根目录直接放 plugin.json）。
- `docs/browser-plugin-docs.md`：如何写插件（plugin.json 字段/能力契约/ctx 8 项工具/Chrome 83 禁用 API/域门控与 Cookie 规则/超时与限额/本地安装与仓库订阅）、Demo 用法、已调研各站选择器资料（央视/B站/爱奇艺/腾讯/优酷/芒果）、utao 思路摘要（不搬代码）。

- [ ] **步骤 1：创建 demo 文件与 zip，校验 JSON 合法**
- [ ] **步骤 2：编写 docs/browser-plugin-docs.md**
- [ ] **步骤 3：Commit**
  - `git commit -m "docs(browser): 插件开发文档与 demo-channels/demo-bilibili/demo-generic 示例插件（步骤⑥）"`

---

### 任务 8：整体编译与收尾验证

- [ ] **步骤 1：全量编译**
  - 跑「验证命令」全量 javac，预期 exit 0；若 `srcs_all4.txt` 缺少新文件则补入后重跑。
  - 所有前端 JS `node --check` 通过。
- [ ] **步骤 2：静态核对**
  - `grep -rn "browser_channels\\|browser_menu.json" IMEService/src/main` 无结果；`grep -rn "window.__tvBrowserPlugin" IMEService/src/main/java` 仅出现在 iframe srcdoc 注入字符串。
  - 确认 `page_browser.js` 无「任意网址打开」入口与旧自定义配置视图。
- [ ] **步骤 3：本地 mock/playwright 冒烟**
  - 更新/启动 `/tmp/opencode/mock_srv.py`（若缺 `/browser/plugins`、`/browser/repos`、`/browser/installLocal` mock 则补）；运行 playwright 检查频道视图、插件管理视图、无 pageerror。
- [ ] **步骤 4：更新 `.opencode/progress.md` 并提交收尾**
  - 记录各任务提交 hash、验证结果；如有失败记录到 `findings.md`。
  - 汇总给用户：本地编译已通过，可 `git push origin master` 触发 CI 并编译 APK 装电视实测。
