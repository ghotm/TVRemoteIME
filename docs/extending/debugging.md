# 调试与排查

本文件只列当前可用手段和常见问题入口。

## 1. Web 调试页

路径：Web 控制台 → 网页视频 → 插件管理 → 调试。

可查看：

- `ctx.log` 输出；
- 页面能力调用、超时、错误码；
- 插件源码调用栈；
- `pageHeaders` 缺失警告；
- 当前 WebView 强制结束按钮；
- DRM/Widevine 能力检测。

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

- 页面无响应：调试页点「强制结束 WebView」；
- 页面加载超时：查看是否触发导航看门狗重建；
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
