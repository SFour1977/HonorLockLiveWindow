# 荣耀锁屏实况窗（HonorLockLiveWindow）v1.0.2

参考华为 Live View Kit「锁屏沉浸实况窗开发实践」的设计，基于 HonorLockIsland 的 MagicOS 锁屏岛底座，做一个荣耀 / MagicOS 版的“锁屏沉浸实况窗” LSPosed 模块。

- 包名：`com.doubao.honorlive`
- 作者：酷安
- 作用域：`com.android.systemui`（必选）、`com.hihonor.wallpapereditor`（可选，用于“关闭锁屏指纹避让”同步主题锁屏编辑器）
- minSdk 34 / targetSdk 35 / compileSdk 36；Kotlin 2.4.10 + Compose BOM 2026.05 + MIUIX 0.8.8（与原版 HonorLockIsland 一致）

## 功能

1. **胶囊态**（原有 HonorLockIsland 能力保留）：锁屏底部液态玻璃胶囊，优先级 音乐 > 实况 > 普通通知，左右滑切卡、上拉展开原生通知栈。
2. **沉浸实况大卡**（新增）：点按胶囊（当前卡为音乐或实况，且不在荣耀音乐锁屏模式）在时钟下方展开圆角 28dp 的液态玻璃大卡（复用原生 HnMaterial 液态玻璃 / 玻璃模糊 + 高光描边）。
   - 导航（`type=nav`）：车道级版面 —— 自绘路网地图 + 路线 + 车辆定位 + 车速胶囊、转向大箭头 + 指令 + 道路名、车道箭头排（高亮推荐车道）、剩余距离/时间/预计到达。
   - 配送 / 行程 / 航班 / 通用实况（`delivery/ride/flight/generic`）：大图标 + 标题/副标题 + 四步进度条（或百分比进度）+ 明细行。
   - 音乐卡：104dp 专辑封面 + 歌名/歌手 + 进度条（每 400ms 按播放位置实时更新）+ 上一首/播放暂停/下一首（直接下发 MediaController 传输控制）。
   - 荣耀自研 DynamicCardView 实况（外卖/打车/航班等系统实况通知）：提取标题/副标题/图标并补充卡片内可见文本。
   - 手势：左右滑切换多条实况（同步 pinnedCardId），上滑或点“收起”回胶囊，点大卡打开宿主 App（无宿主包时回退为展开原生通知栈 / 音乐锁屏）。
   - 实时刷新：tick 每 400ms 读取实况并原地刷新；大卡**底边锚定在底部手电筒/相机快捷按钮上沿 -14dp**，高度按卡片类型自适应（导航 416dp / 音乐 364dp / 配送 340dp / 实况 282dp+明细行数），顶边不超过锁屏时钟**可见数字**底边 +12dp（取 ClockViewParent 可见叶节点 / 父容器 / KgInfo 容器三者底边中的最小值），可用空间不足时保持底边不动并放宽顶边（最多 320dp）。
   - 结束清理：外部实况按 `timestamp + ttlMs` 过期，或宿主通知/动态卡片消失后自动收起回胶囊态；解锁、进入音乐锁屏、关闭锁屏岛都会立即清理。

## 外部实况通道（对应华为 `liveViewManager` + `live_view_lock_screen` 公共事件）

荣耀无公开锁屏实况系统 API，因此跨进程数据用 `Download/HonorLockLive/feed.json`（与 `stamp.txt` 同一条 App → MediaStore → SystemUI 直读的已实证路径）：

- App 侧（设置页“演示实况”按钮 / 广播接收器）写 `feed.json`；SystemUI 侧每 400ms 读取并做 `ttlMs` 过期判断。
- 广播入口（已导出）：
  - `am broadcast -a com.doubao.honorlive.action.PUSH --es json '{...}'`
  - 或按字段传 extras：`--es type nav --es instruction "800米后右转" --es road "翠湖东路" --es arrow right --es speed 62 ...`（`lines/lanes/steps` 用 `--esa`，`stepIndex/progress/activeLane` 用 `--ei`，`carProgress` 用 `--ef`）
  - `am broadcast -a com.doubao.honorlive.action.STOP`
- `feed.json` 字段：`id, type(nav/delivery/ride/flight/generic), pkg, appName, title, subtitle, badge, lines[], steps[], stepIndex, progress, instruction, road, arrow(left/right/slight_left/slight_right/straight/uturn/roundabout), lanes[], activeLane, remainDistance, remainTime, eta, speed, carProgress(0~1), route[[x,y]...](0~1 归一化坐标), accent(#RRGGBB), timestamp(ms), ttlMs`。

设置页内置“导航演示”（75 秒四段路况：800米后右转 / 直行通过环城北路 / 靠左驶入内环快速路 / 即将到达）与“外卖演示”（60 秒四步：已接单 → 取餐中 → 配送中 → 已送达），约 1 秒写一次，便于直接验收。

## 配置通道

`Download/HonorLockLive/stamp.txt`（原 6 行格式向后兼容，第 7 行 `liveWindowEnabled`）：

```
enabled / hideOriginal / musicPriority / shortcuts / stamp / disableFingerprintAvoidance / liveWindowEnabled
```

设置页由 Compose + MIUIX 绘制，变更时写回该文件，SystemUI 侧每 400ms 读取。

## 源码结构（`app/src/main/java/com/doubao/honorlive/`）

- `LockIslandHook.kt`：原 HonorLockIsland 全部 Hook；新增 `Island.applyNativeGlassBlurRounded`（大圆角卡片版原生玻璃）与 Controller 内“锁屏沉浸实况窗”状态机（`tryOpenLiveWindowFromCapsule / openLiveWindow / closeLiveWindow / switchLiveCard / handleLiveTouch / positionLiveCard / ...`），以及 `bindFeedIcon`、tick 内的实况分支与自动收起逻辑。
- `LiveWindow.kt`：`LiveFeed`（feed.json 解析/过期/写入）、`LiveWindowPanel`（大卡内容构建与跨 tick 刷新）、`LiveGlassCardView`、`NavMapView / TurnArrowView / LaneView / ProgressLineView / StepperView / FeedGlyphDrawable / SkipDrawable / ArrowDraw`。
- `LiveFeedReceiver.kt`：PUSH/STOP 广播入口。
- `LiveFeedDemo.kt`：导航/外卖演示数据源。
- `Config.kt`：stamp.txt 读写（含 liveWindowEnabled）。
- `MainActivity.kt`：MIUIX 设置页（新增“启用锁屏沉浸实况窗”开关、演示实况按钮、ADB 示例、关于页）。

## 构建

```bash
export JAVA_HOME=<JDK 21>
export ANDROID_HOME=<Android SDK（platform 36 / build-tools 36.0.0）>
./gradlew :app:assembleDebug          # 或 :app:assembleRelease
```

- release 包使用 `app/signing/livewindow.jks`（alias `honorlive`，store/key 密码默认 `honorlive2026`，可用环境变量 `HONORLIVE_KEYSTORE_FILE / HONORLIVE_STORE_PASSWORD / HONORLIVE_KEY_ALIAS / HONORLIVE_KEY_PASSWORD` 覆盖）。
- 说明：本次构建机（4GB 内存虚拟机）R8 压缩阶段会被系统终止，因此 `release` 默认 `isMinifyEnabled = false`；内存充足时可改回 `true`（`proguard-rules.pro` 已保留 `com.doubao.honorlive.**`、Xposed 入口与枚举）。

## 安装使用

1. 安装 APK（`HonorLockLiveWindow-v1.0.2-release.apk` 正式签名或 debug 包）。
2. LSPosed 启用模块，作用域勾选「系统界面（com.android.systemui）」（建议同时勾选「主题编辑」），然后强停系统界面或软重启 framework（临时 root 下请用 `su -c "kill -9 $(pidof system_server)"`，不要硬重启）。
3. 打开模块设置页，确认“启用锁屏沉浸实况窗”为开；点“导航演示”或“外卖演示”。
4. 熄屏上滑到锁屏：底部胶囊显示实况；点按胶囊展开沉浸大卡；左右滑切换实况（如同时有音乐卡）；上滑或点卡片打开宿主 App。
5. 日志：`Download/lockisland_probe.log`（`live:` 前缀记录开关/切换/自动收起，`live: geom ...` 记录每次定位的 panel/anchorTop/bottomLimit/leaf/parent/kg/stackTop/desired/h/top，`live: card glass mode=...` 记录原生玻璃模式 2=HnMaterial / 1=KeyguardBlur / 0=自绘回退）。

## 未验证项

本次交付为静态构建（手机未连接），未在真机 MagicOS 11 上实测；以下点建议真机首测关注：

- NotificationPanelView 上叠加 `liveRoot` 的测量与触摸转发是否与 MagicOS 11 的 PanelView 布局兼容（触摸走与原版胶囊相同的 `dispatchTouchIfHit` 顶层分流）。
- 大卡原生玻璃（`applyNativeGlassBlurRounded` 反射 `HnMaterialFactory / ShapeParamEx(RRect) / HnMaterialManager.setHnMaterial(…, layerBackdrop=true)`）在 MagicOS 11 上的参数兼容性；若日志出现 `glass: card glass fallback` 会自动回退到自绘半透明色罩 + 高光描边，不影响功能。
- 点大卡启动宿主 App 在锁屏未解锁状态下的系统拦截策略（失败时会回退为展开原生通知栈）。

## 更新记录

### v1.0.2（2026-12-20，真机 adb 实测修复）
- 真机 `live: geom` 实测显示 MagicOS 11 上 `ClockViewParent` 类名匹配不到（`leaf=-1 parent=-1`），`KgInfoViewContainer` 为全屏 2800px，导致 v1.0.1 回退到 26% 屏高（208dp）估算，导航卡顶部压住大时钟数字下沿（卡顶 288dp vs 时钟底 362~378dp）。
- 改为通过资源 id `com.android.systemui:id/clock_view_container`（uiautomator 实测 bounds [84,309][1196,1381]）定位时钟容器，并取其可见叶节点（时间 TextView 底边 1323px≈378dp）作为可见时钟底边（仍与类名匹配的 ClockViewParent / KgInfoViewContainer 候选取最小）；`live: geom` 新增 `clkLeaf`、`clkBox` 字段。
- 真机实测：音乐卡 390..704dp（高 314dp）、导航卡 390..704dp（高 314dp，地图 131dp 完整显示）、导航胶囊 2/3 点按可展开车道级大卡，原生 HnMaterial 玻璃 mode=2 生效。

### v1.0.1（2026-12-20，真机截图反馈修复）
1. **大卡定位重写**：v1.0.0 用 `ClockViewParent` 的布局底边（约 540dp，含透明区域）当时钟底边，导致大卡从 552dp 起、底边到 792dp（贴屏幕底 8dp）并完全盖住手电筒/相机。现改为：取 `ClockViewParent` 子树可见叶节点底边 / 父容器底边 / `KgInfoViewContainer` 底边三者最小值作为可见时钟底（本机约 362dp），底边锚定快捷按钮上沿 -14dp，高度按卡型自适应并随可用空间收缩。
2. **大卡高度自适应**：去掉固定 456/404/372dp，改为 `LiveWindowPanel.preferredHeightDp()`（导航 416 / 音乐 364 / 配送·行程·航班 340 / DynamicCardView 实况 282+23×明细行 / 通知实况 278+23×明细行 + 进度 26），消除 YOYO 实况卡大片留白；导航地图最小高度 104→88dp。
3. **图标统一**：`DynamicCardView` 实况优先取卡片内图标（`Island.extractCardViewIconDrawable`，与胶囊同源）；原生实况通知改为「通知 smallIcon 单色字形 + 品牌色圆角底」`GlyphBadgeDrawable`，与胶囊里的白色箭头图标一致，不再直接拿 largeIcon 紫色圆块。
4. **实况通知明细**：除 `EXTRA_BIG_TEXT` 外，再提取 `EXTRA_TEXT_LINES / EXTRA_SUB_TEXT / EXTRA_INFO_TEXT / EXTRA_SUMMARY_TEXT` 作为圆点明细行（最多 3 行），并支持 `EXTRA_PROGRESS / EXTRA_PROGRESS_MAX` 进度条。
5. **收起后恢复卡片优先级**：打开大卡前保存 `pinnedCardId`，收起（手势/点收起/自动过期/解锁清理）时恢复，避免关闭实况后胶囊仍停在实况卡、音乐卡不再优先。
6. **定位/玻璃诊断日志**：`live: geom ...`、`live: card glass mode=...` 写入 `Download/lockisland_probe.log` 与 logcat（tag `HonorLockIsland`）。

## 致谢

- HonorLockIsland：https://github.com/Yuxiximyxx/HonorLockIsland
- 华为 Live View Kit 锁屏沉浸实况窗开发实践（设计参考）

## v1.2.3（2026-12-20）
- 全屏实况页（音乐锁屏同款）：所有胶囊点按展开统一进入全屏实况页——顶部单行时间、中央大圆角主视觉卡、下方毛玻璃信息卡，覆盖导航 / 音乐 / 配送 / 动态实况 / 通用通知。
- 顶部沉浸：全屏页自 y=0 起铺，连续渐变遮罩覆盖状态栏区域，状态栏图标直接叠在页面上，不再出现顶部色带断层。
- 下滑隐藏胶囊：全屏页向下拖拽跟手渐隐底部胶囊，超过 72dp 收起页面并保持胶囊隐藏（解锁后恢复）；下滑未过阈值仅回弹页面、胶囊隐藏。
- 导航全屏页：接入真实定位底图与导航 App 实时引导文案/转向箭头/车速（feed 车速同步到地图右上角胶囊，底部胶囊箭头随转向变化）；定位过期时广播唤醒模块定位服务，并在每次刷新时重新读取共享定位。

## v1.2.6（2026-12-20，高德导航路线与指示同步）
- 高德地图真实路线接入：hook `RealNaviEventManager.onCalRoute(String)`（AJX 导航页向原生引擎上报 `routeSet/focusIndex` 的真实入口），通过 `NaviManager.createPathResult(routeSet)` → `CalcRouteResult.getRoute(focusIndex)` → `RouteSegment.getSegCoor()` 读取原生路线坐标；实测 6 段、116 个点、3021 m，与高德规划路线一致，写入 `Download/HonorLockLive/amap_guide.json`。
- 全屏导航页绘制高德真实路线：白描边 + 前方蓝色路线（#1E7BFF）+ 已走灰色路线 + 终点标记；车头朝上并沿路线切线方向跟随。
- 来源/指示同步高德：导航页来源显示「高德地图 · 实时导航」，箭头、剩余距离、路名、当前车速与高德实况一致（经 YOYO 实况卡镜像高德导航通知，如「97 米 / 无名道路 / 左转」）。
- 定位吸附：高德路线就绪但本模块共享定位偏离路线超过 80 m（室内漂移、刚起导航定位未刷新）时，自动把车标和视野中心吸附到路线最近点，避免整条路线落在视野外只看到底图与定位点。
- `xposedscope` 保留「高德地图」「百度地图」推荐应用；首次升级需在 LSPosed 管理器勾选高德地图作用域并软重启 SystemUI。
