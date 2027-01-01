# plugin.json 与能力声明

`plugin.json` 是插件的唯一配置入口。它声明插件身份、分组、能力、方法、允许访问的域名和可选远程模块。

## 顶层字段

| 字段 | 必填 | 说明 |
|---|---|---|
| `id` | 是 | 插件 ID，`^[a-z0-9][a-z0-9._-]{0,63}$` |
| `name` | 是 | 展示名，≤80 字符 |
| `version` | 是 | 版本号，≤32 字符 |
| `desc` | 否 | 说明，≤500 字符 |
| `apiVersion` | 是 | 当前必须为 `2` |
| `minKernel` | 否 | 最低内核版本，当前内核为 `2` |
| `script` | 否 | 入口脚本路径，默认 `plugin.js` |
| `capabilities` | 否 | 页面播放能力数组 |
| `methods` | 否 | 动态目录方法数组 |
| `domains` | 否 | 额外声明域，用于 Cookie/页面工具门控 |
| `nextMethod` | 否 | 自动连播能力名，默认 `next` |
| `catalogEffects` | 否 | 动态目录允许的页面副作用 |
| `popupCloseSelectors` | 否 | 弹窗关闭按钮选择器 |
| `remoteModules` | 否 | 远程 https 模块声明 |
| `categories` | 否 | 一级分类 `{tag,name}` |
| `groups` | 是 | 二级分组 |
| `files` | 否 | 包内文件列表 |

## capabilities

`capabilities` 里的每个名字都必须在入口模块导出同名函数。

| 能力 | 参数 | 说明 |
|---|---|---|
| `ok` | `ctx` | OK 键播放/暂停 |
| `play` | `ctx` | 播放 |
| `pause` | `ctx` | 暂停 |
| `togglePlay` | `ctx` | 播放/暂停切换 |
| `seek` | `ctx, delta` | 快进快退，单位秒 |
| `next` | `ctx` | 下一集/下一个 |
| `prev` | `ctx` | 上一集/上一个 |
| `fullscreen` | `ctx` | 全屏 |
| `pickVideo` | `ctx` | 返回主 video 的选择器、DOM 句柄，或包含 video 的容器选择器 |
| `resolve` | `ctx, item, options` | 把目录条目解析为媒体描述（网页或直链），见 `catalog.md` |
| `episodes` | `ctx` | 拉取选集列表 |
| `playEpisode` | `ctx, ep` | 切换选集 |
| `qualities` | `ctx` | 拉取清晰度列表 |
| `setQuality` | `ctx, index` | 切换清晰度 |
| `onPageLoaded` | `ctx` | 页面加载完成钩子 |
| `onPopup` | `ctx, info` | 接管页面弹窗 |

声明但未实现会记录 `declared-not-implemented`；实现但未声明不会被执行。

## methods

`methods` 用于动态目录，不用于页面控制。

```js
export async function channels(ctx, params) {
  return { items: [{ name: 'CCTV-1', url: 'https://tv.cctv.com/live/cctv1/' }] };
}
```

- 每个 method 必须被 `groups[].provider.method` 或 `groups[].provider.searchMethod` 引用；
- 返回必须是 `{items:[...]}`；
- 每项必须是 `{name, url, ...}`；
- `url` 只允许 `http/https`；
- 单次最多 500 项；
- 总返回 JSON 最多 2MB。

## groups

每个分组是电视抽屉里的一个二级页签。

```json
{
  "id": "hot",
  "name": "热门电影",
  "category": "movie",
  "ttlSec": 1800,
  "refreshOnOpen": true,
  "provider": {
    "method": "movies",
    "searchMethod": "search",
    "params": { "order": 3 }
  }
}
```

- `id`：插件内唯一；
- `name`：显示名；
- `category`：一级分类 tag；
- `ttlSec`：动态缓存时间，0 表示总是刷新；
- `refreshOnOpen`：过期后打开时是否自动刷新；
- `provider`：动态目录配置；
- `channels`：静态频道数组。

一个分组只能声明 `channels` 或 `provider` 之一。

## 插件兼容性

```json
{
  "apiVersion": 2,
  "minKernel": 2
}
```

- `apiVersion` 必须与宿主内核一致；
- `minKernel` 高于当前内核时插件会标记不兼容，不会加载；
- 静态分组仍可展示，动态方法不可调用。
