# 插件调试

插件调试主要使用 Web 端调试页、`ctx.log`、调试日志和 ADB。

## 1. Web 调试页

打开 Web 控制台：

1. 网页视频；
2. 插件管理；
3. 调试。

可以查看：

| 项 | 说明 |
|---|---|
| 插件日志 | `ctx.log` 输出与能力调用结果 |
| 错误码 | 能力失败/插件错误 |
| 调用栈 | 插件源码栈帧，含模块、行号、列号 |
| 请求头警告 | `pageHeaders` 缺失或被拒绝 |
| 强制结束 WebView | 页面卡死时手动销毁当前 WebView |
| DRM 检测 | 检查电视 Widevine 等级与 WebView EME 支持 |

## 2. 常用日志方法

```js
export async function onPageLoaded(ctx) {
  await ctx.log('plugin loaded', ctx.env.pageUrl);
}
```

日志会写入：

- Web 调试页；
- `DebugLogStore` 内存环形缓冲；
- 调试页可通过 `pluginId`、`mode`、`level` 过滤。

## 3. 调用栈

QuickJS 的错误栈会映射回插件源码：

```text
plugin://my-plugin@1.0.0/plugin.js:12:5
```

- 包内模块显示相对路径；
- 远程模块显示远程 URL;
- 越界或语法错误会显示 `module-parse-error`;
- 帧中包含模块名、行列号、函数名。

## 4. 常见错误码

| 错误码 | 含义 |
|---|---|
| `invalid-selector` | 选择器非法 |
| `page-not-ready` | 页面未就绪 |
| `out-of-scope` | 页面不在声明域 |
| `stale-handle` | DOM 句柄已失效 |
| `invalid-url` | URL 非法或不在声明域 |
| `invalid-list` | 上报选集/清晰度列表非法 |
| `too-many-episodes` | 选集超过上限 |
| `too-many-qualities` | 清晰度超过上限 |
| `plugin-error` | 插件抛出异常 |
| `capability-timeout` | 能力调用超时 |
| `declared-not-implemented` | 声明但未实现 |
| `implemented-not-declared` | 实现但未声明 |
| `not-allowed-in-catalog` | 目录调用尝试副作用但未声明 |

## 5. ADB 调试

```bash
adb connect <电视IP>:5555
adb forward tcp:19978 tcp:9978
```

常用命令：

| 命令 | 用途 |
|---|---|
| `adb logcat -s TVRemoteIME` | 查看宿主日志 |
| `adb logcat -s chromium` | 查看 WebView 错误 |
| `adb shell dumpsys activity top` | 查看前台 Activity |
| `adb shell screencap -p /sdcard/a.png` | 截屏 |

## 6. WebView 卡死排查

调试页提供「强制结束 WebView」按钮。如果页面无响应：

1. 先在 Web 调试页强制结束 WebView；
2. 重新打开频道；
3. 查看调试日志是否有 `page-header-warning` 或 `tool-timeout`;
4. 用 ADB 截图确认电视是否仍显示旧页面。

## 7. DRM 检测

调试页提供「DRM 能力检测」，会返回：

- 设备 Widevine 支持与安全等级（L1/L2/L3）；
- HDCP 等级；
- WebView EME 探测结果；
- Widevine 常用 robustness 配置是否可用。

适用于排查“播放器提示加密等级低/版权方限制”的页面。
