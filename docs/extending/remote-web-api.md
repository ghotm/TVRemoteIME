# Web 控制台与 HTTP API 扩展

Web 控制台由 `RemoteServer` 提供 HTTP 服务，默认端口 `9978`。前端是 `IMEService/src/main/res/raw` 下的静态页面脚本。

## 常用接口分组

| 功能 | 主要端点 |
|---|---|
| 输入与按键 | `/key`, `/keydown`, `/keyup`, `/text` |
| 鼠标/触控板 | `/mouse/status`, `/mouse/move`, `/mouse/click`, `/mouse/scroll` |
| 应用管理 | `/apps`, `/run`, `/uninstall` |
| 文件管理 | `/file/dir`, `/file/upload`, `/file/download`, `/file/install` |
| 播放器 | `/play`, `/playStop`, `/changePlayFFI` |
| 直播/影视源 | `/live/*`, `/movie/*` |
| 网页视频 | `/browser/*` |

完整前端常量位于：

```text
IMEService/src/main/res/raw/app_api.js
```

## 新增 HTTP 接口

1. 新建一个 `RequestProcesser` 实现类，放在 `server/` 包；
2. 实现 `isRequest` 和 `doResponse`；
3. 在 `RemoteServer` 构造函数注册到 GET 或 POST 处理器；
4. 前端在 `app_api.js` 添加 URL 常量；
5. 在对应页面脚本中调用 `api.get` / `api.post`。

示例：

```java
public class DemoRequestProcesser implements RequestProcesser {
    @Override
    public boolean isRequest(NanoHTTPD.IHTTPSession session, String fileName) {
        return "/demo".equals(fileName);
    }

    @Override
    public NanoHTTPD.Response doResponse(NanoHTTPD.IHTTPSession session,
                                          String fileName,
                                          Map<String, String> params,
                                          Map<String, String> files) {
        return newFixedLengthResponse("{\"ok\":true}");
    }
}
```

注册：

```java
getRequestProcessers.add(new DemoRequestProcesser());
```

## 现有网页视频 API

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/browser/menu` | 合并启用插件的频道菜单 |
| GET | `/browser/plugins` | 已安装插件、仓库目录、菜单 |
| GET | `/browser/repos` | 仓库列表 |
| POST | `/browser/repos` | 添加/刷新/删除仓库 |
| POST | `/browser/plugins` | 启停/更新/卸载/重排插件 |
| POST | `/browser/installLocal` | 本地上传 zip/URL 安装 |
| POST | `/browser/open` | 在电视端打开频道 |
| POST | `/browser/cookieClear` | 清除某域登录态 |
| POST | `/browser/catalog/refresh` | 刷新动态分组 |
| GET | `/browser/catalog/status` | 动态分组状态 |
| GET | `/browser/catalog/search` | 分组内搜索 |
| GET | `/browser/debug` | 查询调试日志 |
| POST | `/browser/debug/clear` | 清空调试日志 |
| POST | `/browser/webview/forceStop` | 强制结束当前 WebView |
| POST | `/browser/webview/rebuild` | 重建 WebView 并重载当前页面 |
| POST | `/browser/webview/drmProbe` | 检测 Widevine/EME |
| POST | `/browser/webview/kernelProbe` | 探测系统/候选 WebView 内核 |
| POST | `/browser/webview/eval` | 在当前网页页面执行一段 JS 表达式（params `js`，≤4000 字符，5 秒超时） |
| GET | `/browser/webview/kernel` | 外部内核状态（已选/已生效/已装列表） |
| GET | `/browser/webview/kernel/catalog` | 拉取官方内核索引（按架构过滤） |
| POST | `/browser/webview/kernel/installLocal` | 上传本地内核 APK 安装 |
| POST | `/browser/webview/kernel/download` | 从 URL 下载内核 APK 并安装（参数 `url`、`name`、`id`；多源按历史速度优先，慢源自动切换下一源） |
| POST | `/browser/webview/kernel/downloadCancel` | 取消当前正在进行的内核下载 |
| POST | `/browser/webview/kernel/delete` | 卸载本地已装内核（正在使用的不可卸载） |
| POST | `/browser/webview/kernel/activate` | 选择某内核（重启后生效） |
| POST | `/browser/webview/kernel/clear` | 恢复系统 WebView |
| POST | `/browser/webview/restart` | 重启应用使内核生效 |

## 前端页面扩展

每个功能页是 `raw/` 下的独立 JS 文件：

| 文件 | 页面 |
|---|---|
| `app.js` | 主壳与 Tab 路由 |
| `page_file.js` | 文件管理 |
| `page_app.js` | 应用管理 |
| `page_video.js` | 控制与播放 |
| `page_movie.js` | 影视源 |
| `page_browser.js` | 网页视频/插件/调试 |

不需要前端框架构建，直接修改模板和 API 常量即可。

## 安全边界

- Web 服务面向局域网，默认不应暴露到公网；
- 新接口如涉及文件、命令或安装，需自行校验参数和路径；
- 不要把凭据、Cookie、token 返回给前端或写入日志。
