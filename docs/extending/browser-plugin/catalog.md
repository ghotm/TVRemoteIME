# 目录、频道与搜索

目录由 `plugin.json` 的 `categories + groups` 组成。电视抽屉使用“一级分类 → 二级分组 → 频道列表”结构。

## 一级分类

```json
{
  "categories": [
    { "tag": "movie", "name": "电影" },
    { "tag": "series", "name": "连续剧" }
  ]
}
```

- `tag`：分类标识，最多 64 个；
- `name`：显示名，最多 80 字符；
- 分组没有声明分类时默认归入 `default`。

## 二级分组

分组有两种模式。

### 1. 静态频道

```json
{
  "id": "fixed",
  "name": "固定频道",
  "category": "live",
  "channels": [
    { "name": "CCTV-1", "url": "https://tv.cctv.com/live/cctv1/" }
  ]
}
```

适合频道列表稳定、无需请求接口的场景。

### 2. 动态目录

```json
{
  "id": "hot",
  "name": "热门电影",
  "category": "movie",
  "ttlSec": 1800,
  "refreshOnOpen": true,
  "provider": {
    "method": "movies",
    "params": { "order": 3 }
  }
}
```

入口实现：

```js
export async function movies(ctx, params) {
  const res = await ctx.http.request('https://api.example.com/hot', {
    params
  });
  const data = await res.json();
  return { items: data.list.map(x => ({ name: x.title, url: x.url })) };
}
```

条目可带 `id` 作为插件内部的不透明引用，`resolve` 用它查询详情：

```json
{ "id": "zyz:360:113223", "name": "某部动画", "url": "https://example.com/detail/113223" }
```

动态目录特点：

- 同一 method 可以被多个分组复用；
- `params` 用于区分排序、分类、页码等；
- 结果缓存到 `filesDir/browser/cache/<pluginId>/<groupId>.json`;
- TTL 内不重复请求；
- 请求失败时保留上一次缓存。

## 分组内搜索

```json
{
  "provider": {
    "method": "movies",
    "searchMethod": "search",
    "params": { "order": 3 }
  }
}
```

实现搜索方法：

```js
export async function search(ctx, params) {
  const res = await ctx.http.request('https://api.example.com/search', {
    params: { keyword: params.keyword }
  });
  const data = await res.json();
  return { items: data.list.map(x => ({ name: x.title, url: x.url })) };
}
```

- 宿主把 `provider.params` 与 `{ keyword: '用户输入' }` 合并后传入 `searchMethod`;
- 搜索结果不写动态缓存；
- 单次最多 500 项；
- Web 端在分组页显示搜索框；
- 未声明 `searchMethod` 的分组不显示搜索框。

## 刷新策略

| 条件 | 行为 |
|---|---|
| 手动刷新 | 必刷新 |
| 无缓存 | 必刷新 |
| 缓存未过期 | 不刷新 |
| 缓存过期 + `refreshOnOpen=true` | 打开时刷新 |
| 缓存过期 + `refreshOnOpen=false` | 保留旧缓存 |
| 刷新失败 | 显示错误，保留旧缓存 |

## 目录方法调用环境

动态目录方法在 `catalog` 模式执行：

- 可用：`ctx.http`、`ctx.storage`、`ctx.log`、`ctx.env`;
- 只读可用：`ctx.dom`、`ctx.video`;
- 有副作用能力默认不可用，除非 `catalogEffects` 声明允许。

这使目录方法既能纯网络获取，也能在有当前页面时读取页面数据。

## 适合的扩展场景

- 电视直播源：静态或低频动态；
- 电影片单：按热门/最新/高分/分类动态获取；
- 连续剧目录：按平台剧集接口动态获取；
- 站内搜索：通过 `searchMethod` 实现分组内搜索。
