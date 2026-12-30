# 插件打包、仓库与安装

插件可以本地 zip 安装，也可以通过插件仓库安装和更新。仓库是一个可托管在 GitHub/Gitee 的静态目录。

## 本地插件结构

```text
demo-plugin/
  plugin.json
  plugin.js
  helper.js
  assets/logo.png
```

`plugin.json` 的 `files` 必须列出入口脚本和所有本地 import 模块：

```json
{
  "files": ["plugin.js", "helper.js"]
}
```

## zip 打包

把插件目录内容打包为 zip，顶层不需要再包一层目录：

```text
plugin.json
plugin.js
helper.js
assets/
```

安装方式：

1. Web 控制台 → 网页视频 → 插件管理；
2. 本地上传 zip；
3. 插件安装后立即出现在频道菜单中。

限制：

- zip ≤20MB；
- 单文件 ≤5MB；
- 最多 500 个条目；
- 禁止路径穿越；
- 压缩比异常会拒绝。

## 远程模块

如果需要从 CDN 引入模块，必须在 `remoteModules` 声明：

```json
{
  "remoteModules": [
    {
      "url": "https://cdn.example.com/lib.js",
      "sha256": "可选，64 位十六进制"
    }
  ]
}
```

- 仅允许 `https`;
- 必须是 `.js` 或 `.mjs`;
- 可选 `sha256` 校验；
- 插件启动前宿主会预取远程模块；
- 远程模块内部相对 import 也必须在 `remoteModules` 声明。

## 插件仓库结构

```text
repo.json
plugins/
  demo-plugin/
    plugin.json
    plugin.js
```

`repo.json` 示例：

```json
{
  "version": 1,
  "name": "官方插件仓库",
  "plugins": [
    {
      "id": "official-live",
      "name": "官方电视直播",
      "version": "1.0.3",
      "desc": "央视、卫视、地方台直播",
      "manifest": "plugins/official-live/plugin.json",
      "files": [
        { "path": "plugin.js", "url": "plugins/official-live/plugin.js" }
      ]
    }
  ]
}
```

仓库添加方式：

1. Web 控制台 → 网页视频 → 插件管理；
2. 仓库源添加 `repo.json` 的 raw URL;
3. 刷新仓库；
4. 选择插件安装。

## 版本与更新

- 同一插件从不同仓库安装需要显式切换来源；
- 只有仓库版本号大于已安装版本时提示更新；
- 更新失败保留旧插件；
- 更新成功后销毁旧 QuickJS context 并重建；
- 插件数据默认保留，卸载时可选删除。

## 常见扩展场景

| 场景 | 做法 |
|---|---|
| 新增静态频道 | 直接在 `groups[].channels` 中加条目 |
| 新增动态目录 | 实现 `methods` 中方法并配置 `provider.method` |
| 新增搜索 | 实现 `searchMethod` 并配置到 `provider` |
| 新增页面播放适配 | 实现 `capabilities` 中对应函数 |
| 修改插件域名 | 更新 `plugin.json.domains` |
| 引入第三方库 | 声明 `remoteModules` 或加入 `files` |
