# 媒体源、协议与播放器扩展

项目的媒体播放能力分布在播放器内核、HTTP 服务、Web 控制台和 TV 端 Activity 中。

## 现有媒体能力

| 能力 | 入口 |
|---|---|
| 本地视频 | 文件管理、`page_file.js`、播放 Activity |
| 网络视频 | `/play`、`PlayRequestProcesser`、系统/内置播放器 |
| HTTP/RTMP/MMS | 播放器内核与 `VideoPlayHelper` |
| 直播源 | `tv.txt`、`TVRequestProcesser`、`LiveRequestProcesser` |
| ED2K/种子 | `thunder` 模块、Torrent API |
| DLNA 投屏 | `DroidDLNA`、`DLNAUtils` |

## 直播源扩展

直播源文件为 `tv.txt`，格式：

```ini
[央视]
CCTV-1 = https://...
CCTV-2 = https://...

[卫视]
湖南卫视 = https://...
```

相关代码：

| 文件 | 职责 |
|---|---|
| `TVRequestProcesser.java` | 读取、上传、保存 `tv.txt` |
| `LiveRequestProcesser.java` | 远程源清单、下载、转换、合并、备份 |
| `LiveListConverter.java` | M3U / TVBox txt 转换 |
| `page_video.js` | Web 端源管理界面 |

扩展方式：

1. 增加新的源清单格式解析：在 `LiveListConverter` 添加解析器；
2. 增加新的远程源发现接口：在 `LiveRequestProcesser` 添加拉取逻辑；
3. 增加源字段：同步修改 `tv.txt` 解析、管理页展示和播放端读取。

## 影视源扩展

影视源由 `MovieRequestProcesser` 管理：

| 接口 | 说明 |
|---|---|
| `/movie/sources` | 源列表 |
| `/movie/search` | 搜索影视 |
| `/movie/detail` | 详情 |
| `/movie/addSource` | 添加源 |
| `/movie/removeSource` | 移除源 |
| `/movie/toggleSource` | 启停源 |
| `/movie/updateSources` | 更新源 |

扩展方式：

- 新协议/新源地址：在 `MovieRequestProcesser` 中增加探测与解析；
- 新播放地址类型：在 `PlayRequestProcesser` / `VideoPlayHelper` 增加分发。

内置源更新除了拉取 `awesome-zhuiju-free` 外，还会拉取 [ziyuanzhan](https://github.com/mylazily/ziyuanzhan) 的在线资源站清单（`data/online.json`）。逐站检查 MacCMS 分类：出现成人/违规关键词的站点不并入；缺少主流影视分类（电影/剧/动漫/综艺/纪录片等）的站点也不并入。

## 播放协议扩展

播放器入口：

| 文件 | 职责 |
|---|---|
| `PlayRequestProcesser.java` | 接收 `/play`、`/playStop` |
| `VideoPlayHelper.java` | 选择系统播放器或内置播放器 |
| `ijkplayer/` | 内置播放内核 |
| `thunder/` | 下载与边下边播 |

新增协议时：

1. 在 `PlayRequestProcesser` 或 `VideoPlayHelper` 识别 URL scheme / 后缀；
2. 决定交给系统播放器、内置播放器或下载模块；
3. 在 Web 端 `app_api.js`/`page_video.js` 增加输入提示或校验。

## DLNA

`DroidDLNA` 提供投屏接收服务，`DLNAUtils` 负责设备发现和播放。

扩展方式：

- 新设备类型或协议：修改 `DroidDLNA` 的 device/media handler；
- 只新增控制端入口：在 `page_video.js` 调用现有 DLNA 状态接口。

## 注意

- 播放器内核能力受电视硬解码和 Android 版本影响；
- DRM 版权内容依赖设备 Widevine 等级，不属于播放协议扩展能绕过的范围；
- 修改直播/影视源格式时，需要同时兼容已有 `tv.txt` 数据。
