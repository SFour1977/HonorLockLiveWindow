# 荣耀锁屏实况窗（HonorLockLiveWindow）

面向荣耀 MagicOS 的 LSPosed 模块：在系统原生锁屏岛胶囊的基础上，提供完整的锁屏实况胶囊与可展开卡片体验，并把高德 / 百度地图的实时导航画面直接嵌入锁屏。

- 当前版本：`v1.7.1-rust`
- 包名：`com.doubao.honorlive`
- 系统要求：MagicOS 11（Android 17 基线），minSdk 34 / targetSdk 35 / compileSdk 36
- 作用域：`com.android.systemui`（必选）、`com.hihonor.wallpapereditor`、`com.hihonor.deskclock`、`com.autonavi.minimap`、`com.baidu.BaiduMap`

## 功能

### 锁屏胶囊

- 通知聚合：锁屏通知收纳到底部液态玻璃胶囊，左右滑动切换，上拉展开原生通知栈。
- 音乐卡片：黑胶封面旋转、播放进度与上一首 / 播放暂停 / 下一首控制；荣耀音乐锁屏模式下仍保留手电筒等实况胶囊。
- 手电筒：系统同款图标，支持亮度同步；锁屏底部胶囊可直接开关。
- 录音计时：录音进行中显示实时声波与暂停状态。
- 个人热点、免打扰 / 情景模式：状态实时同步，展开可查看详情。
- 防误触与密码键盘避让：展开卡片不遮挡快捷按钮与密码键盘；收起时保持与原生一致的收缩动画。
- 低功耗：熄屏 / AOD 时自动降低刷新频率并暂停封面旋转等动画。

### 锁屏卡片

- 点按胶囊展开沉浸卡片，支持音乐、导航、录音、手电筒、热点、免打扰、通知聚合、秒表 / 时钟等卡片。
- 导航卡片直接内嵌高德 / 百度地图实时画面，支持折叠摘要、路线信息与“打开导航”解锁跳转。
- 卡片圆角、描边与半透明磨砂材质对齐系统原生风格，无阴影与缺口。
- 外部实况通道：`Download/HonorLockLive/feed.json` 与广播入口 `PUSH / STOP`，支持 `nav / delivery / ride / flight / generic` 类型、自定义 TTL 与进度明细。

### 锁屏导航地图（OPPO 实况导航协议）

模块本身不绘制地图，而是借用高德 / 百度 App 内置的 OPPO ColorOS 锁屏实况导航能力：

1. SystemUI 宿主创建 `SurfaceControlViewHost` 并在锁屏卡片中放置 `SurfaceView`；
2. 通过 Messenger 向地图 App 的沉浸导航 Service 发送宿主 Token（消息 11 / 12 / 13 / 14）；
3. 地图 App 在自己的进程内渲染地图，回传 `SurfacePackage`（消息 21 / 23）；
4. 宿主调用 `SurfaceView.setChildSurfacePackage` 将实时地图显示在锁屏卡片中。

- 高德：`com.autonavi.minimap.immersenavi.AMapImmerseNaviService`，由 SystemUI 直接绑定。
- 百度：`com.baidu.baidumaps.oem.mapshare.MapShareService` 受 OPPO 签名权限保护，改为在百度进程内通过 Xposed 桥接绕过校验并回传 Binder，再走同一套 Messenger 协议。
- 地图容器停靠屏外保活，避免点亮锁屏或展开卡片时重新首帧加载；`SurfaceView` 不可用 `INVISIBLE`（会触发 surfaceDestroyed 导致黑图）。

## Rust 核心（v1.7.0+）

`rustcore/` 是一个独立 Rust crate，编译为 `libhonorlive_core.so`（arm64-v8a），通过 JNI 接入三类高频纯逻辑：

- `nativeNavParse`：导航折叠胶囊文本解析（道路名、时间 / 距离 / ETA 拆词与去重）；
- `nativeLooksLikeNavTexts`：导航文本判定；
- `nativeReadActiveFeed`：外部实况 `feed.json` 扫描、解析、TTL 过滤与 800ms 缓存。

任何加载或调用失败都会静默回退到 Kotlin 实现，不影响功能；启动日志会输出 `rust: core available=... version=...`。

## 源码结构

```text
HonorLockLiveWindow/
├── app/src/main/java/com/doubao/honorlive/
│   ├── LockIslandHook.kt       # SystemUI Hook、胶囊与卡片状态机（核心）
│   ├── LiveWindow.kt           # 实况数据、卡片内容与导航地图视图
│   ├── ImmersiveNaviHost.kt    # 高德 / 百度内嵌导航宿主
│   ├── FlashlightSupport.kt    # 手电筒状态与亮度
│   ├── RecorderSupport.kt      # 录音计时状态
│   ├── HotspotSupport.kt       # 热点状态
│   ├── DndSupport.kt           # 免打扰 / 情景模式
│   ├── LiveFeedReceiver.kt     # 外部实况 PUSH / STOP 广播
│   ├── RustCore.kt             # Rust JNI 包装与兜底
│   ├── Config.kt               # stamp.txt 配置通道
│   ├── MainActivity.kt         # Compose + MIUIX 设置页
│   └── UnlockLaunchActivity.kt # 解锁跳转透明页
├── app/src/main/jniLibs/arm64-v8a/libhonorlive_core.so
├── rustcore/                   # Rust 核心源码与独立单测
├── scripts/build-rust.sh       # 交叉编译并同步 .so
├── .github/workflows/build-release.yml
└── README.md
```

## 构建

环境要求：

- JDK 21
- Android SDK：`platforms;android-36`、`build-tools;36.0.0`
- Android NDK：`27.2.12479018`
- Rust 工具链（仅重新编译 Rust 核心时需要）：`rustup target add aarch64-linux-android`

```bash
export JAVA_HOME=<JDK 21>
export ANDROID_HOME=<Android SDK>
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/27.2.12479018"

# 可选：重新编译 Rust 核心（已提交预编译 .so，不运行则直接使用仓库内产物）
bash scripts/build-rust.sh

./gradlew :app:assembleRelease
```

- Rust 核心单测：`cd rustcore && cargo test --target aarch64-linux-android`（或主机侧 `cargo test` 验证纯逻辑）。
- `release` 默认关闭 R8 压缩（`isMinifyEnabled = false`），保证 Xposed / JNI 入口不被裁剪且低内存构建机可完成打包。
- 签名：仓库不包含任何 keystore。本地可用 `HONORLIVE_KEYSTORE_FILE / HONORLIVE_STORE_PASSWORD / HONORLIVE_KEY_ALIAS / HONORLIVE_KEY_PASSWORD` 指定正式签名；未提供时 `assembleRelease` 会回退为 debug 签名。

### GitHub Actions

`.github/workflows/build-release.yml` 支持手动触发与推送 `v*` 标签，自动安装 JDK 21、Android SDK / NDK、Rust，重新编译 Rust 核心并打包 release APK。

在仓库 Secrets 中配置以下项即可产出正式签名包；未配置 `HONORLIVE_KEYSTORE_BASE64` 时会给出警告并回退 debug 签名：

| Secret | 说明 |
| --- | --- |
| `HONORLIVE_KEYSTORE_BASE64` | `livewindow.jks` 的 base64 内容 |
| `HONORLIVE_STORE_PASSWORD` | keystore 密码 |
| `HONORLIVE_KEY_ALIAS` | 密钥别名 |
| `HONORLIVE_KEY_PASSWORD` | 密钥密码 |

## 安装与使用

1. 安装 APK。
2. 在 LSPosed 中启用模块，作用域勾选「系统界面（`com.android.systemui`）」，使用导航功能时同时勾选「高德地图」和「百度地图」；建议勾选「主题编辑」。
3. 重启 SystemUI 或软重启 framework（临时 root 环境建议执行 `su -c "kill -9 $(pidof system_server)"`，不要硬重启设备）。
4. 打开模块设置页，按需开启「启用锁屏岛」「锁屏沉浸导航」等开关，并确认授予所需权限。
5. 导航时锁屏底部出现胶囊，点按展开内嵌地图卡片，点击打开按钮跳转解锁并进入对应地图 App。

## 配置与外部实况通道

配置写入 `Download/HonorLockLive/stamp.txt`，每行一个字段（向后兼容旧 6 行格式）：

```text
enabled
hideOriginal
musicPriority
shortcuts
stamp
disableFingerprintAvoidance
liveWindowEnabled
bracketStyle
immersiveNaviEnabled
```

外部实况写入 `Download/HonorLockLive/feed.json`，也可通过广播推送：

```bash
adb shell am broadcast -a com.doubao.honorlive.action.PUSH --es json '{...}'
adb shell am broadcast -a com.doubao.honorlive.action.STOP
```

## 日志与排查

- 诊断日志：`Download/lockisland_probe.log`，设置页可将日志导出至 `Download/HonorLockLive`。
- 关键日志前缀：`rust:`（Rust 核心加载）、`live:`（卡片展开 / 收起 / 自动过期）、`live: geom`（卡片定位尺寸）、`live: card glass`（玻璃材质模式）。

## 已知限制与风险

- 本模块通过 Hook 荣耀系统界面实现锁屏定制，MagicOS 版本升级后 SystemUI 类名或布局变化可能导致功能失效。
- 高德 / 百度内嵌导航依赖地图 App 内置的 OPPO 实况导航协议，地图 App 更新后协议字段可能变化。
- 百度地图需要 Xposed 作用域，且不同版本类名可能不同。
- 项目仅供学习与个人研究使用，请在了解风险后自行决定是否安装。

## 更新记录

### v1.7.1-rust

- 修复原生媒体播放页（音乐锁屏）下开启手电筒后底部不显示手电筒胶囊的问题。
- 保留 v1.7.0 Rust 核心与低功耗优化。

### v1.7.0-rust

- 新增 Rust 核心（arm64-v8a），接入导航折叠解析、导航文本识别与外部实况读取，失败自动回退 Kotlin。
- 补充 JNI 库传统打包配置，确保 SystemUI 进程内可加载 `.so`。

### v1.6.17

- 熄屏 / AOD 低功耗：降低 `tick` 与时钟刷新频率，跳过通知收集、卡片渲染、导航预加载与实况文件扫描；暂停黑胶封面旋转；销毁时取消发光动画。
- 优化卡片展开 / 收起动画与点击响应。

### v1.2.6

- 高德真实导航路线与转向、剩余距离、路名、车速同步。

## 致谢

- HonorLockIsland：<https://github.com/Yuxiximyxx/HonorLockIsland>
- 华为 Live View Kit 锁屏沉浸实况窗开发实践（设计参考）