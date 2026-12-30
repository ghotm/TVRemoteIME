# 扩展指南索引

本目录描述当前项目里可以直接扩展的方向。文档只写“现状 + 怎么扩展”，不写历史方案或实现动机。

| 方向 | 说明 |
|---|---|
| [网页视频插件](browser-plugin/README.md) | 用 QuickJS 插件把任意网页视频封装成电视频道、电影、连续剧 |
| [Web 控制台 API](remote-web-api.md) | 增加浏览器控制台页面、HTTP 接口或远程控制指令 |
| [直播与影视源](media-sources.md) | 扩展直播源、电影源、播放协议、投屏与本地播放 |
| [构建与原生模块](build-and-native.md) | 新增 Java/原生模块、修改 Gradle、接入 QuickJS 或播放器内核 |
| [调试与排查](debugging.md) | Web 调试页、插件日志、Logcat、ADB、性能与崩溃定位 |

## 推荐阅读顺序

1. 先看 [`browser-plugin/README.md`](browser-plugin/README.md) 了解插件整体结构；
2. 按 [`manifest.md`](browser-plugin/manifest.md) 写 `plugin.json`；
3. 按 [`runtime.md`](browser-plugin/runtime.md) 使用 `ctx`；
4. 需要动态频道或搜索时看 [`catalog.md`](browser-plugin/catalog.md)；
5. 需要控制网页播放器时看 [`page-control.md`](browser-plugin/page-control.md)；
6. 需要发布插件时看 [`repository.md`](browser-plugin/repository.md)。

## 常见扩展任务

| 需求 | 入口 |
|---|---|
| 新增一个网站频道/电影/连续剧 | `browser-plugin` |
| 给插件加清晰度或选集 | `browser-plugin/page-control.md` |
| 给 Web 控制台加新页面或接口 | `remote-web-api.md` |
| 支持新的直播协议或播放内核 | `media-sources.md` |
| 给项目加原生库或 JNI | `build-and-native.md` |
| 排查插件或 WebView 问题 | `debugging.md` |
