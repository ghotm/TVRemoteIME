# 网页视频插件总览

网页视频插件把一个网页播放器包装成电视可用的频道/电影/连续剧。插件不是网页脚本，而是运行在宿主 QuickJS-NG 中的受控 ES Module。

## 运行时组成

```
┌────────────────────┐
│ BrowserActivity    │
│ WebView + Page Agent │
└─────────┬──────────┘
          │ JS 桥
┌─────────▼──────────┐
│ QuickJsRuntimeHost │
│ 单 JSRuntime        │
│ 每插件独立 JSContext │
└────────────────────┘
```

| 组件 | 职责 |
|---|---|
| `PluginStore` | 插件清单、安装、启停、更新、仓库 |
| `CatalogManager` | 动态目录刷新、缓存、搜索 |
| `PageAgentScript` | 注入网页，提供 DOM/video/事件桥 |
| `PageHeaderStore` | 记录当前页面同站请求头 |
| `DebugLogStore` | 插件调试日志环形缓冲 |

## 插件文件结构

```text
my-plugin/
  plugin.json    # 必填
  plugin.js      # 默认入口
  helper.js      # 可选，本地模块
  assets/        # 可选，静态资源
```

`plugin.json` 的 `script` 可以指向包内任意相对 `.js/.mjs` 文件。

## 一句话流程

1. `plugin.json` 声明分组；
2. 静态分组直接提供频道；
3. 动态分组由 `provider.method` 返回频道列表；
4. 用户点开频道后，宿主用 WebView 打开页面并注入 Page Agent；
5. 插件通过 `ctx.dom/ctx.video/ctx.http/ctx.storage` 控制或读取页面；
6. 宿主把插件上报的清晰度、选集、频道合并到电视抽屉和 Web 页面。

## 更多文档

| 主题 | 文件 |
|---|---|
| 清单与能力声明 | [manifest.md](manifest.md) |
| QuickJS 运行时与 `ctx` | [runtime.md](runtime.md) |
| 静态/动态目录 | [catalog.md](catalog.md) |
| 页面控制与播放器适配 | [page-control.md](page-control.md) |
| 打包与发布 | [repository.md](repository.md) |
| 调试 | [debug.md](debug.md) |
| 示例 | [examples.md](examples.md) |
