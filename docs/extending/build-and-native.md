# 构建与原生模块扩展

## 项目构建

项目使用 Gradle 多模块结构：

```text
:IMEService   Android 应用主模块
:AdbLib       ADB 远程控制
:DroidDLNA    DLNA 投屏
:ijkplayer    播放内核
:thunder      Thunder/ED2K/种子下载
:quickjs      QuickJS-NG JNI 模块
```

构建命令：

```bash
./gradlew assembleDebug
./gradlew assembleRelease
```

## 新增 Java 模块

1. 新建 Android Library 模块或 package；
2. 在根目录 `settings.gradle` 加入模块；
3. 在 `IMEService/build.gradle` 添加 `implementation project(path: ':your-module')`;
4. 在对应 `RequestProcesser`、Service 或 Activity 中接入。

## 新增原生库

在 `quickjs/src/main/cpp/CMakeLists.txt` 或新建子模块中：

```cmake
add_library(your_native SHARED your_native.c)
find_library(log-lib log)
target_link_libraries(your_native ${log-lib})
```

Java 侧加载：

```java
static {
    System.loadLibrary("your_native");
}
```

JNI 方法命名规则：

```text
Java_com_android_tvremoteime_package_ClassName_method
```

## QuickJS 模块

| 文件 | 作用 |
|---|---|
| `quickjs/src/main/cpp/CMakeLists.txt` | CMake 构建 |
| `quickjs/src/main/cpp/quickjs_jni.c` | QuickJS JNI 桥 |
| `IMEService/.../quickjs/QuickJsBootstrap.java` | Java 侧加载 |
| `IMEService/.../browser/QuickJsRuntimeHost.java` | 插件运行时宿主 |

R8 规则：

```proguard
-keep class com.android.tvremoteime.browser.QuickJsRuntimeHost { *; }
-keep class com.android.tvremoteime.quickjs.QuickJsNative { *; }
```

修改 JNI 注册方式时，必须确认 Release 混淆不会移除宿主回调方法。

## CI 构建

仓库使用 GitHub Actions 构建：

- 推送 `master` 后自动构建；
- 签名由仓库 Secrets 注入；
- 没有签名时产出未签名包，不能直接升级安装。

本地没有 Android SDK 时，至少执行：

1. Java 文件全量 `javac`；
2. 原生 C/C++ 语法检查；
3. `node --check` 校验前端 JS 和 Page Agent。

## 修改构建配置时的检查项

- `minSdk` / `targetSdk` / `compileSdk` 是否同步；
- ProGuard/R8 是否保留 JNI 与反射访问的类/方法；
- `quickjs` ABI filters 是否覆盖目标电视架构；
- 新增资源/raw 文件是否需要注册到 `RawRequestProcesser`;
- 修改插件清单字段时同步更新 `PluginStore` 校验与文档。
