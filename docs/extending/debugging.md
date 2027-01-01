# 调试与排查

本文件只列当前可用手段和常见问题入口。

## 1. Web 调试页

路径：Web 控制台 → 网页视频 → 插件管理 → 调试。

可查看：

- `ctx.log` 输出；
- 页面能力调用、超时、错误码；
- 插件源码调用栈；
- `pageHeaders` 缺失警告；
- WebView 页面生命周期：`page-start`、`page-finished`（含加载耗时）、`page-load-error`（主文档加载失败）、`page-agent-injected`（注入 Page Agent 与 `pageEpoch`）、`page-agent-inject-error`、`open-url`、`route-change`、`rebuild`、`force-stop`、`render-process-gone`；
- 页面就绪与插件钩子：`page-ready`、`onPageLoaded`、`onPageLoaded-result`、`pickVideo-request`（触发来源：`page-ready` / `route` / `hud` / `episode-sheet`）、`pickVideo-result`（`ok` / `empty` / `null` / `invalid-type` / `invalid-json` / `stale` / 错误码）；
- 页面侧信号：`page-js-error`（页面 JS 异常 / 未处理 Promise 拒绝，5 秒内相同消息去重）、`video-presence`（页面从无 video 到有 video 或消失）；
- 播放与数据上报：`episodes-set` / `episodes-set-invalid`、`qualities-set` / `qualities-set-invalid`、`auto-next` / `auto-next-skip`、`capability-fallback`（插件能力失败回退内核默认）、`<能力名>-result`、`ctx-error`（`ctx.dom` / `ctx.video` 等页面工具失败，`dom.query` 的 `not-found` 探测不记录）；
- WebView 控制：
  - 「重建 WebView」：销毁当前 WebView 实例并重新加载原频道，适合渲染进程崩溃或页面卡死；
  - 「强制结束 WebView」：关闭当前页面；
- WebView 渲染进程崩溃记录（`pluginId=browser`、`mode=webview`、`event=render-process-gone`）与手动重建记录（`event=rebuild`）；
- DRM/Widevine 能力检测；
- 内核管理：内核探测（Android 版本/架构/当前 WebView/候选包）、「内核管理」卡片（下载或上传 arm32 WebView 内核 APK、选择、重启应用生效；多源按历史速度优先选快源，慢源自动切换下一源；刷新页面后恢复显示当前下载项与进度；启动加载事件 `kernel-applied` / `kernel-apply-error` / `kernel-missing`；下载事件 `download-start` / `download-cancel-request` / `download-cancelled` / `download-ok` / `download-failed`；安装事件 `install-upload` / `install-start` / `install-ok` / `install-failed`；卸载事件 `uninstall-ok`）。

## 2. 日志

| 日志 | 位置 |
|---|---|
| 插件日志 | Web 调试页 / `DebugLogStore` |
| 宿主日志 | `adb logcat -s TVRemoteIME` |
| WebView 日志 | `adb logcat -s chromium` |
| 崩溃/ANR | `adb logcat` 或电视系统事件 |

## 3. ADB 常用命令

```bash
adb connect <电视IP>:5555
adb forward tcp:19978 tcp:9978
adb logcat -s TVRemoteIME
adb shell dumpsys activity top
adb shell screencap -p /sdcard/screen.png
```

## 4. 插件问题定位顺序

1. 看 Web 调试页是否有 `plugin-load-error`;
2. 看是否声明了对应能力/方法；
3. 看 `ctx.dom` 是否返回 `not-found` / `stale-handle`;
4. 看是否 `page-not-ready` / `out-of-scope`;
5. 看 `ctx.http` 是否 HTTP 失败或 `rate-limited`;
6. 看是否发生 `capability-timeout` / `execution-timeout`。

## 5. WebView 问题

- 页面无响应或渲染进程崩溃：不再自动重建，调试页点「重建 WebView」手动恢复；仍不行再点「强制结束 WebView」；
- 页面长时间不加载：查看 WebView 调试日志和 `adb logcat -s chromium`，确认是否站点/网络/渲染崩溃；
- 页面弹出登录/会员层：确认插件是否声明 `onPopup` 或 `popupCloseSelectors`;
- 播放页不能全屏：优先检查通用 video 全屏，再在插件 `fullscreen` 中补站点按钮；
- 页面提示 DRM 加密等级低：用「DRM 能力检测」查看设备 Widevine 等级和 WebView EME。

## 6. 前端调试

Web 控制台是纯静态 JS，不需要构建：

```bash
node --check IMEService/src/main/res/raw/page_browser.js
node --check IMEService/src/main/res/raw/app_api.js
```

修改 raw 页面后重新打包安装即可。

## 7. 插件仓库调试

```bash
cd /workspace/TVRemoteIME/tvremoteime-plugins
node --check plugins/<插件目录>/plugin.js
```

如果插件在电视上安装失败，先检查：

- `plugin.json` 字段是否合法；
- `files` 是否包含入口和所有本地模块；
- `capabilities`/`methods` 是否与导出函数一致；
- 是否使用了未声明的 `domains`;
- 是否访问了不在声明域的页面。
