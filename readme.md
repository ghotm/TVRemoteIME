# 小盒精灵 / TVRemoteIME

电视盒子上的远程输入、远程控制、文件管理、视频播放与网页视频插件宿主。

> 本项目 Fork 自 [newPersonKing/TVRemoteIME](https://github.com/newPersonKing/TVRemoteIME)，当前主线已经扩展为可插拔的电视端工具集。

## 项目定位

小盒精灵在电视或电视盒子上运行，同一台设备同时承担四个角色：

| 角色 | 说明 |
|---|---|
| 跨屏输入法 | 手机、电脑浏览器直接向电视输入文字，替代遥控器逐字输入 |
| 远程控制台 | 通过浏览器控制电视按键、鼠标、文件、应用、截图和播放 |
| 多媒体播放器 | 支持本地文件、网络直播、HTTP/RTMP/MMS、种子/ED2K、DLNA 投屏 |
| 网页视频插件宿主 | 使用 QuickJS-NG 运行插件，把电视网页视频封装成频道/剧集/电影目录 |

## 当前能力概览

### 1. 跨屏输入与控制
- 输入法 + ADB 双通道；
- 浏览器 Web 控制台，无需手机端安装 APK；
- 遥控按键、文字输入、剪贴板、截图、鼠标触控板；
- 电视端可使用侧边抽屉切换频道、清晰度、选集。

### 2. 文件与应用管理
- 远程文件管理、上传、下载、删除、安装 APK；
- 应用启动、卸载、系统应用入口；
- 电视本地存储统计与缓存清理。

### 3. 媒体播放
- 本地视频、网络视频、直播源、种子文件边下边播；
- HTTP/RTMP/MMS、ED2K/Thunder 协议；
- DLNA 投屏接收与播放；
- 系统播放器 / 内置播放器可切换。

### 4. 网页视频插件系统
- 插件使用 **QuickJS-NG** 执行，单 JSRuntime、每插件独立 JSContext；
- 单入口 ES Module，统一 `ctx` 工具集；
- 支持静态频道、动态目录、分组内搜索、选集、清晰度、弹窗、登录态、页面请求头；
- 官方插件仓库提供直播、电影、连续剧等插件。

## 快速开始

### 构建

```bash
./gradlew assembleDebug
./gradlew assembleRelease
```

构建环境：

| 项 | 当前值 |
|---|---|
| Gradle | 8.13 |
| AGP | 8.13.2 |
| compileSdk | 36 |
| minSdk | 21 |
| targetSdk | 36 |
| Java | 17 |

签名读取 `keystore.properties` 或 CI 环境变量，`debug` 与 `release` 使用同一签名配置，保证可直接安装和升级。

### 安装
1. 电视盒子开启 ADB；
2. `adb connect <电视IP>:5555`；
3. `adb install IMEService-release.apk`；
4. `adb shell ime set com.android.tvremoteime/.IMEService`；
5. 浏览器访问 `http://<电视IP>:9978/`。

## 模块结构

| 模块 | 作用 |
|---|---|
| `IMEService` | 应用主模块：输入法、Web 服务、远程控制、播放器、插件宿主 |
| `AdbLib` | ADB 通道，用于输入法不可用时的远程控制 |
| `DroidDLNA` | DLNA 投屏服务 |
| `ijkplayer` | 多媒体播放内核 |
| `thunder` | 迅雷/ED2K/种子下载内核 |
| `quickjs` | QuickJS-NG 本地模块与 JNI 桥 |

`IMEService` 内部主要包：

| 包 | 职责 |
|---|---|
| `browser` | WebView 宿主、Page Agent、QuickJS 插件运行时、插件仓库 |
| `server` | NanoHTTPD Web 控制台与 HTTP API |
| `adb` | ADB 远程控制通道 |
| `mouse` | 辅助功能鼠标/触控板 |
| `http` | HTTP 请求与网络工具 |
| `util` | 文件、二维码、系统工具 |

## 可扩展点

扩展文档统一放在 [`docs/extending/`](docs/extending/README.md)。

| 方向 | 文档 |
|---|---|
| 网页视频插件 | [`docs/extending/browser-plugin/README.md`](docs/extending/browser-plugin/README.md) |
| Web 控制台 API | [`docs/extending/remote-web-api.md`](docs/extending/remote-web-api.md) |
| 直播与影视源 | [`docs/extending/media-sources.md`](docs/extending/media-sources.md) |
| 原生模块与构建 | [`docs/extending/build-and-native.md`](docs/extending/build-and-native.md) |
| 调试与排查 | [`docs/extending/debugging.md`](docs/extending/debugging.md) |

## 插件仓库

官方插件仓库独立维护：

- 路径：`/workspace/TVRemoteIME/tvremoteime-plugins`
- 仓库清单：`repo.json`
- 插件类型：
  - `official-live`：电视直播
  - `official-movie-*`：爱奇艺、优酷、腾讯视频、芒果TV、B站电影
  - `official-series-bilibili`：B站连续剧

插件支持静态频道和动态目录，Web 端可直接从仓库安装、更新、启停、卸载。

## 许可与致谢

- 本项目基于原 TVRemoteIME 开源项目继续开发；
- 使用 NanoHTTPD、ZXing、AdbLib、DroidDLNA、ijkplayer、QuickJS-NG 等开源组件；
- 原始项目与第三方组件许可见各模块目录。
