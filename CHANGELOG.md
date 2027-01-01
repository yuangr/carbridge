# 更新日志（CHANGELOG）

> 本公开仓库从 `v0.4.27` 起步，记录公开版功能演进与发布基线。

## 0.9.12 · 2027-01-01（首页健康卡去误报人话化、连接体检与自助排障、全量弹窗与图标统一）
- **首页「最近驾驶」健康卡去误报 + 消费级改写**：
  - `SessionHealthSummary` 区分正常断开（`RTSP_CONTROL_CHANNEL_CLOSED` + 1× `VIDEO_TCP_EOF`）与运行期异常断流，消除正常行驶结束后误报 `tcpErr=1` / 黄点「有重连」。
  - `CardDisplay` 新增 `degraded`、`plainSummary` 及 3 枚状态胶囊字段（`mainScreenBadge` / `clusterBadge` / `smoothnessBadge`）；首页展开区升级为 3 枚单行胶囊 + 人话结论 + 「连接体检 / 导出日志」双按钮，原始技术指标降级为次级灰字。
- **新增「连接体检与自助排障」面板**：
  - 新增纯 Java 规则引擎 `domain/SelfCheckDiagnostics.java`（零 `android.*` 依赖）与主题化底部弹窗 `ui/SelfCheckSheet.java`。
  - 一键扫描蓝牙与车机配对、独立车机屏引擎版本、后台保活与通知、媒体读取与无障碍、音频与仪表盘配置及最近驾驶摘要，每项提供直达修复按钮，并支持一键复制**脱敏 Markdown 体检报告（发 Issue）**与导出日志。
  - 入口挂载于首页健康卡展开区与「设置 → 关于与帮助」首行。
- **清零 `ui/` 与主流程残留原生 `AlertDialog` 与 Emoji 图标**：
  - `BottomSheetDialogHelper` 新增 `showMultiChoice(...)`；`MainActivity`（更新后引擎检查）、`SettingsTabView`（语音通话应用多选）、`ShizukuWizardDialog`（无线调试配对向导）、`DeveloperLabActivity`（2 处调试弹窗）全部统一为深/浅色圆角底部弹窗。
  - 移除 `VisualGuideSheet` 与 `DeveloperLabActivity` 中的残留 Emoji 前缀图标。
- **测试与校验**：新增 `R270` 回归测试，全部 **4799 assertions** 通过。`carbridge-0.9.12.apk`（`versionCode 912`，SHA-256 `2b2bd605d1d466cfd8367f98befb7aa76c8dd24896e87133792ad2ca7b9f8d21`）。详见 [releases/v0.9.12.md](releases/v0.9.12.md)。

## 0.9.11 · 2027-01-01（修复导航结束后仪表盘地图左侧出现黑块、取消自动 GitHub Actions）
- **修复导航结束后仪表盘地图左侧出现黑块**：
  - 在 BMW iDrive 8.5 宽屏并排双屏（`3086×2056`，默认广角紧凑）结束导航切回巡航态时，`ClusterMapLayout` 原 13 参 `computeClusterMapQuad()` 仅按右翼计算翼缘需求且右滑左界护栏仅守到 `safeX`，导致画幅骤缩并向右推空左翼；同时夜间模式下 `drawClusterAmbientBackdropLocked()` 的 `uAmbientDim=0.62f` 对夜景底图二次压暗。
  - `ClusterMapLayout` 新增 `CLUSTER_SAFE_LEFT_WING_RATIO = CLUSTER_SAFE_RIGHT_WING_RATIO`（`0.60f`），对称纳入左右可见翼与总跨度需求并将滑动锚点左界护栏收紧至 `wingLeftPx`（双屏巡航 `WIDE` 保持 `halfH=0.900`、`carPx=820px`、`leftPx=212px..1428px`，导航态与常规分屏/全屏无回归）。
  - `CarDisplayGlCompositor` 将仪表盘柔焦底图统一调整为 `uAmbientDim=0.78f`，消除夜间模式外翼二次压暗。
- **取消 GitHub Actions 自动触发**：移除 `.github/workflows/android-release.yml` 中的 `push` / `pull_request` 自动触发，仅保留手动 `workflow_dispatch` 触发，并在仓库侧停用工作流。
- **测试与校验**：新增 `R269` 回归测试，全部 **4792 assertions** 通过。`carbridge-0.9.11.apk`（`versionCode 911`，SHA-256 `65f10d43aa4d0157424952b38a9665e035232c530587bc4b14ac5c9f1c8a0c93`）。详见 [releases/v0.9.11.md](releases/v0.9.11.md)。

## 0.9.10 · 2027-01-01（根治 BMW iDrive 8.5 仪表盘切换黑屏、码率恢复锁定、Media3 暂停兜底与驻车 GNSS 过滤）
- **根治 BMW iDrive 8.5 仪表盘切换再切回与断流重开黑屏**：
  - 经多轮宝马 i3 实车日志交叉核验，凡发送 `TEARDOWN type=111`（`tds>=1`）的会话后续 `SETUP type=111` 均无法点亮仪表盘，而保持 `keepAlive=true`（`tds=0`）的会话连续多次 `stopUI → showUI` 均正常点亮。
  - `EventChannelListener` 在 `stopUI` 恢复 `keepAlive=true` 且仅在 `activeNow == true` 时置位 `altScreenIdrResetRequested=true`；在 `showUI` 时若 `activeNow && wasPaused` 保留该标志以触发 `VIDEO_CODEC_CONFIG_REFRESHED + live IDR`，若 `!activeNow` 则清零避免重复下发 `VideoConfig`。
  - `ClusterStreamCoordinator.shouldSendPreSetupTeardownAfterPeerClose()`、`sendPeerCloseTeardownIfPending()` 与 `shouldTeardownClusterAfterLongStopUi()` 对 BMW IC（含 IDC23）返回 `false` 并清理 pending 标志（仅保留 `SETUP 400` 兜底重试）；保留 `altScreenVisibleBeforePeerClose` 避免 `take(1)` 静默断流后干等 `showUI`。
- **修复瞬时拥塞后视频码率 5 分钟锁定不恢复**：
  - `VideoBitrateAdapter` 将 `CONGESTION_CEILING_HOLD_MS` 收敛至 `90s`、`CLEAN_WRITE_MS` 放宽至 `25ms`，并新增 `SOFT_IDR_TOLERANCE_WRITE_MS=45ms` 容忍健康爬坡期内的孤立单帧 IDR 不清空计时（连续 2 帧或 `>45ms` 立即重置）。
- **修复切视频时 Media3 / Apple Music 后台暂停失败**：
  - `MediaControlPolicy.shouldEscalateFailedBackgroundPause()` 与 `CarMediaSessionTracker` 在首次暂停后仍为 `STATE_PLAYING`/`STATE_BUFFERING` 且前台视频尚未起播时，自动升级为控制器 `KEYCODE_MEDIA_PAUSE` + 系统媒体键 + 包级 `ACTION_MEDIA_BUTTON` 广播兜底（2.5s 冷却）；`pauseControllerReliably()` 对 Media3 应用同步直发控制器暂停键。
- **修复断连伪丢帧统计与驻车 `gear=P` 纯惯导重复注入**：
  - `DaemonRecoveryPolicy.shouldReportStaleFrameDrops()` 与 `MediaCodecVideoSource` 在等 IDR 期间按 `50` 帧增量实时上报，并在 `release()` 断连阶段抑制合成 `VIDEO_STALE_FRAMES_DROPPED` 避免虚抬健康报告 `staleDrops`。
  - `Iap2VehicleLocationHelper.shouldPauseDrInjection()` 与 `VehicleGnssMockInjector` 在 `gear=P` 且静止（`<=0.25 m/s` 或无速度）且 `q=6` 纯惯导时立即暂停注入，保留手机原生 GNSS。
- **测试与校验**：更新 `R145`/`R169`/`R192`/`R195`/`R216`/`R229`/`R236`/`R238`/`R239`/`R253`/`R266b` 并新增 `R267`/`R268`，全部 **4789 assertions** 通过。`carbridge-0.9.10.apk`（`versionCode 910`，SHA-256 `1ae05b2be09ea543797fa06a79d8aca85a17bb8b3d53238c705c0fb243054f97`）。详见 [releases/v0.9.10.md](releases/v0.9.10.md)。

## 0.9.9 · 2027-01-01（修复 BMW iDrive 8.5 仪表盘地图切换再切回黑屏）
- **`stopUI` 改为干净流级 `TEARDOWN type=111`**：BMW MGU iDrive 8.5 在 `stopUI` 时会失效原副屏解码器，保活复用 TCP `6031` 导致方向盘切回地图必黑屏。现 `stopUI`（`active=true`）立即调度 `TEARDOWN type=111` 等待 `200 OK` 后关流，不再保活脏连接，并标记下次重开进入 `500ms` 稳定等待。
- **重开对齐 BMW iDrive 8.5 `500ms` `SETUP 200` 稳定等待**：新增 `ClusterStreamCoordinator.shouldApplyBmwReturnHold()` 与 `computeBmwReturnHoldRemainingMs()`，在 `stopUI` / `take(1)` 断流重开收到 `SETUP 200 OK` 后等待满 `500ms`（期间排空预热旧帧），再发送**单次** `VideoConfig (opcode=1)` + **单次**新鲜实时 `IDR`（`seq=0`），不再 +4ms 过早灌帧或重复发 `VideoConfig`。
- **清除跨状态残留的 `altScreenIdrResetRequested`**：`stopUI` 不再无条件置位（`active=false` 时不再残留脏标志），并在 `showUI`、`handleAltScreenTeardownRequest` 与新 `altPump` 启动前统一清零，根治重开后 2ms 重复下发 `VideoConfig` 的竞态。
- **主屏 `take(1)` 静默断流保留仪表盘可见态**：新增 `altScreenVisibleBeforePeerClose`，车机未发 `stopUI` 仅因 `take(1)` 关闭 TCP `6031` 时，主屏重建后直接先 `TEARDOWN` 再 `SETUP type=111` 立即重开（走 `500ms` 稳定等待），不再干等车机重发 `showUI` 黑屏 15 秒。
- **测试与校验**：更新 `R145`/`R169`/`R192`/`R195`/`R216`/`R238`/`R239` 并新增 `R266`，全部 **4775 assertions** 通过。`carbridge-0.9.9.apk`（`versionCode 909`，SHA-256 `36a93dffc86d227f26c3118d05d88013a86811b74fcf461906ac73a60a7098a0`）。

## 0.9.8 · 2026-12-31（修复挂断爆音、HFP 来电互斥防无声、长时 `stopUI` 副屏黑屏与反馈日志刷屏）
- **封堵挂断爆音**：`CarDisplayDaemon.refreshMainAudioCaptureInPlace()` 卸载/重建 `REMOTE_SUBMIX` 全程加 `ADJUST_MUTE` / `finally` `ADJUST_UNMUTE`（含 50ms 稳流等待）；`prepareVolumeForSubmixTeardown(true)` 同步补 `ADJUST_MUTE` 且 `releaseForTelephonyHandoff()` 静默等待 60ms；`MODE_NORMAL` 延迟锁满音量避开 `PostCallRestore` 待恢复态；`DAEMON_BUILD_REVISION` 升至 **`859`**。
- **HFP 外部通话互斥守卫**：`VoipCallAudioPolicy.shouldAllowIncomingRingtoneAlert()` 在原车蓝牙 HFP 设备可用（或关闭接管电话）时禁止普通来电抢开 `type=100 alert`、拆 `type=102/101` 或竞争 `0x4155`；微信/VoIP 不受影响。
- **拒接来电静默自愈**：`DaemonRecoveryPolicy` 将 `MODE_RINGTONE` 纳入 30s 静默观察窗（不强制刷新，仅真静音自愈）。
- **长时 `stopUI` 优雅 `TEARDOWN`**：连续暂停 `>= 180s` 自动发送 `TEARDOWN type=111`，短切仍保持秒切；`showUI` 恢复后 5s 补打一次 `VIDEO_ALT_SCREEN_PUMPING`。
- **反馈日志去抖节流**：`InfoDescriptorParser.normalizeFeedbackSummaryForChangeCheck()` 剔除 `sr=...` 浮点抖动，`StreamSetupProbe.shouldLogFeedbackStats()` 稳态 30s 一条。
- **测试与校验**：新增 `R265`（TDD 红→绿），全部 **4769 assertions** 通过。`carbridge-0.9.8.apk`（`versionCode 908`，SHA-256 `c840c83c4f71fd709b29cbb3adf7632384643c71baff492223df5c6c60c20ae1`）。详见 [releases/v0.9.8.md](releases/v0.9.8.md)。

## 0.9.7 · 2026-12-31（仪表盘滑动安全锚点 + 边缘对齐柔焦底图 + `nbt-aacp` 协议交叉审计）
- **仪表盘滑动安全锚点（50%→75%）与双屏 `0.90` 封顶**：`ClusterMapLayout` 13 参 `computeClusterMapQuad(..., offsetSteps, zoomTier)` 允许车标右滑至 `75%`（`973px`），新增 `resolveClusterWingFillCapHalfH()`（广角 `0.90` / 标准 `0.96` / 放大 `1.08`）。常规分屏 `3904×1700` 在 `halfH=0.74` 填满 `1493px` 消除黑块；并排双屏 `3086×2056` 封顶 `0.90` 并推进至 `1338px`；全屏 `4096×1248` 保持居中 `820px` 零放大。
- **边缘对齐 + 避让绿条 + 提亮柔焦底图**：新增 `computeClusterAmbientBackdropUv(quad)`；`AMBIENT_FRAGMENT_SHADER` 仅在仪表盘分支收窄采样 `0.06..0.92`、柔化边缘暗角至 `0.88`，`uAmbientDim` 提亮至白天 `0.78` / 夜间 `0.62`；主屏视频留边不变。
- **`nbt-aacp` 协议交叉审计（净室重写）**：修正 `0x5204` 多箭头车道高亮角度（保留宝马 `0x5202` 省略 `0x08/0x09`）；新增 `Iap2CallStateHelper`（`0x4154/0x4155/0x4156`，隐私通用名称）；支持 HID `0x0B` 方向盘电话键（位域与数组）；`PostCallRestore` 增加多通话计数与卡死超时保护；非破坏忽略 `requestUI(oem:back)`。
- **测试与校验**：新增 `R263` / `R264`、更新 `R262b/c`，全部 **4762 assertions** 通过。`carbridge-0.9.7.apk`（`versionCode 907`，SHA-256 `28e8f4dcb82bd7259ee9747d26002b3d4cec8085348b4ac6bb10cd1162d3e25f`）。详见 [releases/v0.9.7.md](releases/v0.9.7.md)。

## 0.9.6 · 2026-12-31（仪表盘独立 3 档视野缩放（默认广角紧凑）+ 同源暗化柔焦背景消除纯黑切边）
- **彻底解决并排双屏下仪表盘地图暴涨近 2 倍的问题**：
  - `ClusterMapLayout` 解绑右侧斜框翼缘覆盖与主体倍率，新增 3 档独立缩放：`广角紧凑（0，默认推荐，halfH=0.72）`、`标准（1，halfH=0.84，与中控 1:1）`、`近景放大（2，halfH=1.00，封顶防失控）`，并新增 13 参 `computeClusterMapQuad(..., offsetSteps, zoomTier)` 与 `resolveClusterLeftFadeFrac()`。
  - 在宝马 `1920×900`（`safe=612×526+514+192`）下，默认**广角紧凑**将并排双屏 `halfH` 由 `1.66`（`1495px`、`1.95×` 主屏）降至 **`0.76`（`680px`、`0.88×` 主屏，缩小约 55%）**，常规分屏降至 **`0.72`（`648px`、`0.84×` 主屏）**。
- **四边 alpha 羽化 + 同源暗化柔焦背景垫底**：`CarDisplayGlCompositor` 将清晰地图升级为四边 alpha 羽化（`uHorizontalFadeFrac` + `uVerticalFadeFrac`），存在内缩边缘时先行绘制全屏 `AMBIENT_FRAGMENT_SHADER`（单 Pass 9-tap 暗化柔焦同源地图），杜绝纯黑硬边。
- **新增实时设置项「仪表盘地图视野」**：位于「设置 → 仪表盘车标水平微调」旁，支持连接期间实时切换。
- **测试与校验**：新增 `R262`，全部 **4728 assertions** 通过。`carbridge-0.9.6.apk`（`versionCode 906`，SHA-256 `5276bcc395aae52118341eb4c85b8babba3c92e45445a99da6cf66ca8120a7f2`）。详见 [releases/v0.9.6.md](releases/v0.9.6.md)。

## 0.9.5 · 2026-12-31（横屏/动态缩放兼容覆盖改为 Manifest 自动探测 + `CATEGORY_AUDIO` 自动发现）
- **Manifest 自动探测轻量横屏/动态缩放兼容覆盖**：
  - `CarDisplayLayout` 新增 `isRestrictiveCarOrientation()`、`isNonResizeableActivityMode()` 与 `shouldAutoApplyLightweightCompatFromManifest()`。
  - `CarDisplayDaemon.probeManifestNeedsLightweightCompat()` 解析启动页（支持 `<activity-alias>` 穿透至 `targetActivity`）及全包活动比例并做会话级缓存（断连清空）：锁竖屏、不可缩放、`maxAspectRatio < 3.3` 或半数以上活动受限的 App 自动启用轻量覆盖（`manifest_auto(...)`），原生自适应 App（如 Apple Music、YouTube Music）自动跳过（`skip:<pkg>(...)`），零副作用。
  - `enforceLandscapeIfPortrait()` 同步复用 `needsLightweightLandscapeCompat(pkg, topCls)`；原清单保留作离线/运行时兜底。
- **扩展音频 App 自动发现**：`CarDisplayController.scanAndPrewarmInstalledVideoAppsAsync()` 补充扫描 `ApplicationInfo.CATEGORY_AUDIO`，让未实现 `MediaBrowserService` 的第三方音乐/播客 App 也可自动注册为全屏铺满宽屏应用。
- **守护进程自动热更新**：`CarDisplayProtocol.DAEMON_BUILD_REVISION` 升至 **`858`**。
- **测试与校验**：新增 `R261`，全部 **4724 assertions** 通过。`carbridge-0.9.5.apk`（`versionCode 905`，SHA-256 `685490ffe0ec6146db05d68e9c566da88ae8caaf4e41767b8f8c7815e27025cd`）。详见 [releases/v0.9.5.md](releases/v0.9.5.md)。

## 0.9.4 · 2026-12-31（修复宝马 `/info modes.res=[1:tt=1]` 误拦冷启动自动跳转与网易云音乐全屏切分屏黑边异常）
- **修复宝马冷启动自动跳转被 `/info modes.res=[1:tt=1,2:tt=1]` 误拦截**：`InfoDescriptorParser.isAccessoryHoldEntry()` 移除 `tt == 1` 判断，仅在 `entity == 2`（Accessory）或 `transferType == 3`（Borrow）时视为车机持屏，恢复等待 `AUTH_SUCCEEDED` 完成后的自动跳转。
- **修复网易云音乐全屏（`3544×1080`）切双屏（`1920×1080`）触发 SizeCompat 上下黑边压缩**：
  - `CarDisplayLayout.shouldApplyPortraitMusicLandscapeCompatOverrides()` 补齐 `AppCatalog.PKG_NETEASE_MUSIC`。
  - `CarDisplayController.resizeAppSurfaceIfNeeded()` 改为先同步 `compositor.setAppSurfaceBufferSize(target)` 再执行 `resizeAppDisplayOnDaemon()`，失败或会话变化时自动回滚至原尺寸。
- **测试与校验**：新增 `R260`，全部 **4718 assertions** 通过。`carbridge-0.9.4.apk`（`versionCode 904`，SHA-256 `d1b42952bb5b56fcd406a6a9e1275deb24e52994668511ec360dd29a16ca3ca2`）。详见 [releases/v0.9.4.md](releases/v0.9.4.md)。

## 0.9.3 · 2026-12-31（修复冷启动自动跳转卡原车界面、非地图 UI 上下文被覆盖，并支持全屏宽屏应用与环境模糊黑边）
- **P0 修复冷启动自动跳转卡在原车界面且连续点击 `requestUI` 无响应**：
  - `InfoDescriptorParser` 新增 `isInitialMainScreenHeldByAccessory()` 并在 `DisplayDescriptor` 暴露 `initialMainScreenHeldByAccessory`，同时在 `AIRPLAY_INFO_EXTRA` 输出 `modes.res=[...]`（支持 `resourceID=1` 的 `entity=2`、`transferType=3/1`）。
  - `Iap2OverAirPlayBridge` 新增 `isAuthCompleted()`（严格要求 `AUTH_SUCCEEDED` 完成后才视为就绪，避免仅凭 `0x1D01 IdentificationAccepted` 抢跑 `modesChanged`）。
  - `StreamSetupProbe.shouldRequestStartupHeadUnitUi()` 新增 `infoInitialScreenHeldByAccessory` 门控（若 `/info` 声明主屏初始由车机持有则记录 `reason=info_initial_screen_held_by_accessory` 并静默等待车机授权）。
  - `StreamSetupProbe.shouldRebuildStartupStreamOnRepeatedRequestUi()` 在启动自动跳转建流后未收到任何 HID 交互且 `>= 2.5s` 再次收到 `requestUI` 时，执行单次流级 `TEARDOWN` 并以递增 `streamConnectionID` 重建 `SETUP /1`（记录 `RTSP_STARTUP_STREAM_REBUILD_ON_REQUEST_UI`）；`EventChannelListener` 在收到任意 HID 输入时清除 `videoStreamOpenedByStartupAutoJump`。
- **P2 修复 `active_map_sync` 覆盖显式非地图 `requestUI`**：
  - 车机 `requestUI` 显式请求非 `maps` 路径（如 `nowplaying`）并收到 `200 OK` 后，设置 8 秒保护窗口 `explicitNonMapUiContextUntilMs`，期间 `active_map_sync` 暂停回写 `maps`。
- **全屏单应用宽屏升级（音频铺满 + 视频 21:9 + GL 环境模糊留边）**：
  - `DaemonRecoveryPolicy.sessionAppSpecForPresentation()` 保持高度与 DPI 恒定（`1080p@284dpi` / 紧凑 `900p`，避免 `smallestWidth` 变化重启 Activity 或中断音频）：配对分屏保持 `1920×1080@284dpi`（`1600×900` 紧凑）；全屏音频 App 动态铺满超宽屏（BMW `2520×768` 下为 `3544×1080@284dpi` / `2952×900` 紧凑）；全屏视频/通用 App 放宽至 `21:9`（`2520×1080@284dpi` / `2100×900` 紧凑，居中 `1792×768` 视口，宽度 +31% 且避免底部字幕/全屏键被裁切）。
  - `CarDisplayController.applyDisplayMode()` 集成 `resizeAppSurfaceIfNeeded()`（记录 `VDISPLAY_APP_RESIZED`），触控映射保持 1:1 精确逆映射。
  - `CarDisplayGlCompositor` 新增单 Pass 9-tap `AMBIENT_FRAGMENT_SHADER`，为视频/通用 App 全屏两侧留白区渲染暗化柔焦同源画面（0 额外 FBO）。
- **测试与校验**：新增 `R259`，全部 **4715 assertions** 通过。`carbridge-0.9.3.apk`（`versionCode 903`，SHA-256 `4c2cc8dd4a2e1e681b7596c855a8c607159c4279ffcfb05df7f24454571d075a`）。详见 [releases/v0.9.3.md](releases/v0.9.3.md)。

## 0.9.2 · 2026-12-31（修复待机接管后主音频借用态卡死导致媒体无声）
- **修复 `mainAudioBorrowedByCar` 在待机 `take(1)` 后未于接管 `200 OK` 时清除的问题**：
  - `RtspRunState` 新增 `mainAudioOwnershipEpoch`，`EventChannelListener` 在收到 `resource=mainAudio(2)` 的 `changeModes` 时递增代次，避免在途请求覆盖更新后的车机音频事件。
  - `AudioStreamCoordinator` 新增纯 Java `isModesChangedAccepted()`、`commitMainAudioControllerClaim()` 与 `shouldClaimMainAudioForTurnByTurn()`；`StreamSetupProbe` 在声明 `MainAudio=Controller` 并收到有效 `200 OK` 后清除借用态并请求 RTCP 重同步（记录 `RTSP_MAIN_AUDIO_RECLAIMED`）。
  - `sendModesChangedForTurnByTurn()` 与 `attemptAutoVideoAudioHotSwap()` 在车机真正持有主音频时保持退让，避免误抢车机原生音频。
- **音频门禁日志增强**：`CarPlayAudioStreamer.startPumpLoop` 统计 `pausedFrames`，连续暂停达 50 帧时单次记录 `AUDIO_STREAM_PAUSED_BY_CAR`，并在 `AUDIO_STREAM_STOPPED` 中附加 `pausedFrames`（`> 0` 时输出）。
- **测试与校验**：新增 `R258`，全部 **4700 assertions** 通过。`carbridge-0.9.2.apk`（`versionCode 902`，SHA-256 `4049737015881a5073efb41240cca94088d3da485181cf0d7b0fb045a2b196c3`）。详见 [releases/v0.9.2.md](releases/v0.9.2.md)。

## 0.9.1 · 2026-12-31（修复仪表盘副屏丢帧/IDR 循环与模块化继续解耦）
- **修复仪表盘副屏 `altScreenMode` 丢帧/IDR 刷新循环**：
  - `DaemonRecoveryPolicy.shouldPeekSkipStaleFrame()` 在无损 TCP 副屏（`type=111`）禁用前瞻跳帧，避免连续出帧时误跳中间 P 帧触发孤立 P 帧门控与反复 IDR 刷新。
  - `MediaCodecVideoSource` 丢帧恢复改走静默 `requestKeyFrameQuiet()`，不再触发 5 秒高帧率 boost 或共享 GL 线程 `glReadPixels()` 同步等待。
- **架构解耦瘦身**：
  - 抽离 `DockMediaCanvasRenderer.java`（760 行纯静态 Dock / 媒体卡片 / 多行歌词绘制），`CarDisplayGlCompositor.java` 进一步精简至 `3068` 行（-727 行）。
  - 抽离纯 Java `MainVideoPump.java`（411 行主屏推流泵线程、动态码率适配及 UDP 回退），`StreamSetupProbe.java` 精简至 `5483` 行（-360 行）。
- **测试与校验**：新增 `R256`、`R257`，全部 **4693 assertions** 通过。`carbridge-0.9.1.apk`（`versionCode 901`，SHA-256 `cb9998a464189da0be07c66e0195dab96cdcaa6b1ad920443c47974e2acc7073`）。详见 [releases/v0.9.1.md](releases/v0.9.1.md)。

## 0.9.0 · 2026-12-30（社区版架构解耦、极简双虚拟屏与宽屏分屏、仪表盘居中防黑屏、视频低延迟热切与低功耗 VFR）
- **极简双虚拟屏与宽屏显示**：
  - 引入独立地图专屏（`daemonProto=33`）与宽屏并排分屏（`Map + App` 双显），支持三档地图缩放（大/平衡/紧凑）、零裁剪主屏与高 DPI 大屏上限保护。
  - 新增熄屏保活伪黑屏页（`FakeScreenOffActivity`）并修复结束投屏亮度恢复异常；优化 QQ 音乐横屏与 B 站跨屏续播。
- **仪表盘副屏稳定性与居中优化**：
  - 拆分独立 `ClusterCanvasRenderer` 与 `ClusterStreamCoordinator`，修复 `type=111` 副屏 `stopUI` 黑屏与二次导航恢复，新增视频播放时后台仪表盘低帧率降载、iAP2 RouteGuidance 突发流控与 2 步路线预览。
  - 新增仪表盘 `safeArea` 右翼渐变与车标居中（`uRightFadeFrac` + `CLUSTER_SAFE_RIGHT_WING_RATIO`）及水平微调（`±6%` UI）。
- **连接稳定性、低功耗与安全加固**：
  - 新增三档 VFR 自适应帧率（60/30/20fps）、弱链跳旧帧、编码器动态码率降档自动恢复、倒车/借屏主屏保活与长借屏（`>3s`）音频重建。
  - 新增蓝牙 ACL 自动连接与 Tasker/快捷指令自动化入口（`CarPlayAutomationReceiver`）；修复内置无线调试配对在非回环 Wi-Fi 接口 IP 上的 TLS 校验失败；收紧 `CarPlayHomeActivity` / `CarPlayMediaCardActivity` 为 `exported="false"`。
- **音频流畅度与基础交互**：
  - 音频 UDP 提升至 `QOS_DSCP_EF` 优先级；新增视频低延迟 `type=100` 零卡顿热切、`VideoSyncDelayBuffer` 音画同步缓冲、断连音量上限保护、通话挂断后自动恢复播放（`PostCallRestore`）与防回声策略（`VoipCallAudioPolicy`）。
  - 方向盘语音键支持切换「系统语音助手 / 高德地图语音」；新增视频旋钮快进/快退 15 秒。
  - 下放 `AudioStreamCoordinator`（宝马 iD7/iD9 音频降级协调状态机，标注为**社区实验性 / 待实车验证**）。
- **架构解耦与跨平台构建**：
  - 引入 `AppCatalog`、`SessionHealthSummary`、`DeviceUuidSession` 与 `CarBridgeEdition` 社区版开关；同步 `build-macos.sh`、`.github/ISSUE_TEMPLATE/` 及升级版 `tools/carplay_test_platform.py`。

## 0.8.0 · 2026-12-22（社区版 Core 架构解耦、低功耗 VFR、倒车保活恢复、仪表盘副屏保活防黑屏与通话/音频流畅度优化）
- **核心稳定性与低功耗**：
  - 引入三档 VFR 自适应降帧（60/30/20fps）、弱链过期非 IDR 帧丢弃与会话健康摘要（`SESSION_HEALTH_SUMMARY`）。
  - 倒车/借屏（`borrow(3)`）保持主屏 TCP `type=110` 存活，归还（`unborrow(4)`）由视频泵线程顺序刷新 `avcC + IDR` 瞬时恢复。
  - 新增高版本 Android 虚拟屏横屏覆写、`AppCatalog` 去硬编码、`tun*` VPN 网卡排除、守护进程 `DAEMON_BUILD_REVISION` 自动升级与无障碍静默自恢复。
  - 蓝牙 ACL 自动连接、分层自动续播（过滤 `com.android.server.telecom` 等非音乐系统包）与断开自动暂停媒体。
- **仪表盘副屏与导航/媒体体验**：
  - 仪表盘副屏 `type=111` 收到 `stopUI` 时改为保活暂停，切回地图收到 `showUI + forceKeyFrame` 同流刷新 `avcC + IDR`，显著减少切回黑屏。
  - 恢复 `uiContextURLs` / `maps:` 归属同步、预热副屏编码器、补充完整 `turnByTurn` `modesChanged` 与 `/feedback` 统计解析；支持非高德地图在卡片模式回退实时地图镜像与动态巡航标签。
  - 主屏应用浮层精确点击命中与按压反馈；媒体卡支持专辑封面模糊氛围底图与 5 行渐变可展开歌词。
- **音频与基础通话优化（保留原车蓝牙 HFP 优先）**：
  - 主音频 `type=102` 目标延迟与缓冲调优（380ms + 队列丢帧断点重同步），并新增 `commOverlay` 通话防回声暂停与挂断后自动恢复媒体播放。
  - 基础运营商通话 `type=100` 增加蓝牙 HFP SCO 仲裁、下行 60ms 抖动余量声明、`URGENT_AUDIO` 线程优先级、`RtpEncryptor` / `RtpDecryptor` `Cipher` 复用与 `peerControlPort=0` 单调时间戳平滑。
  - 社区版与扩展能力通过 `CarBridgeEdition` 编译期接口解耦，默认保持纯开源核心实现。
- **模拟台与测试**：同步更新 `tools/carplay_test_platform.py`（含 Windows UDP `ConnectionResetError` 防御）与全量 `ProbeTests` 回归断言。

## 0.7.4 · 2026-12-17（优化电源键熄屏闪烁、修复锁屏点亮后亮灭循环、精确旋钮焦点与音乐全屏显示）
- **根因定位**：
  1. **电源键熄屏时车机停顿约 0.5 秒且手机快闪一下**：`wakeUpVirtualDisplay()` 原先阻塞执行 3 次 `settings/cmd` 子进程并等待 `80ms` 才调用 `wakeUpDevice()`，导致车机主屏中断与手机端亮屏窗口超过 `120–150ms`。
  2. **电源键熄屏后在车机端点击「点亮屏幕」陷入循环**：`RESTORE_PHYSICAL_ON` 在手机仍处于 Keyguard 锁屏态时即提前释放 UID 2000 唤醒锁且未刷新唤醒计时器，触发部分 Android 17 设备 6 秒锁屏超时并连续触发“灭→亮→灭”循环。
  3. **旋钮焦点包住整条底部音乐播放条、音乐 App 初始仅半屏渲染**：播放条外层复合容器面积低于 35% 门槛被保留且无障碍遍历预算仅 `120` 漏扫深层按钮；第三方 App 跨屏启动/迁移缺少显式全屏窗口模式重置、显示焦点同步与首帧无点击焦点激活。
- **核心修复**：
  1. **毫秒级熄屏收敛（`CarDisplayProtocol`, `CarDisplayDaemon`, `CarPlaySessionService`, `DaemonRecoveryPolicy`）**：
     - 协议升至 `v17`（自动热升级后台守护进程），自动亮度暂停/还原优先走进程内 `Settings.System`（`<1ms`）；
     - 电源键路径优先极速 `wakeUpDevice()`，返回即刻通过进程内 `SurfaceControl` 反射抢先关断 Display 0 背光，并按 `15/45/120/300/550ms` 密集巩固。
  2. **彻底消除锁屏点亮循环（`CarPlaySessionService`, `DaemonRecoveryPolicy`）**：
     - 车机端执行 `RESTORE_PHYSICAL_ON` 时检测 `KeyguardManager.isKeyguardLocked()`：锁屏态保持 UID 2000 唤醒锁并唤醒计时器直至用户实际解锁（`ACTION_USER_PRESENT`）后再释放。
  3. **旋钮精确聚焦单按钮（`KnobFocusNavigator`, `CarPlayAccessibilityService`）**：
     - 无障碍节点扫描预算提升至 `600` / 深度 `24`（上限 `80` 节点）；`sortAndFilterNodes()` 自动剪枝内部包含 `≥2` 个更小独立可点击子控件的外层复合容器。
  4. **音乐 App 全宽首帧即满屏（`CarDisplayDaemon`, `CarDisplayController`）**：
     - 补齐 `ActivityOptions.setLaunchWindowingMode(1)`、跨屏任务 `setTaskWindowingMode` / `resizeTask` 全屏重置及 `setFocusedDisplay`，并在启动第三方 App 后 `+220ms` 注入一次无点击副作用的 `ACTION_HOVER_MOVE` 焦点激活。
- **单测与验证**：`tests/ProbeTests.java` 新增 `runRound172Tests()` 全面验证上述策略，并守卫 450dpi 导航连续性、`HeadlessScreenState` 与 `v0.7.3` 降热参数零回归。

## 0.7.3 · 2026-12-17（根治部分系统/Android 17 熄屏立即复亮回归与投屏严重发热）
- **真机实测根因定位（高版本 Android 设备（Android 17） `dumpsys SurfaceFlinger` + `batterystats` 实证复现）**：
  1. **按电源键或点“熄灭手机屏”后手机屏幕立即复亮**：
     - 实机复现证实：Android 17 设备 执行 `cmd display power-off 0` 后 SurfaceFlinger 已成功进入 `powerMode=OFF`，但**任何一次屏幕亮度更新（`setDisplayBrightness`）都会瞬间将 `powerMode` 从 `OFF` 翻回 `ON`**；
     - 在开启**自动亮度（`screen_brightness_mode=1`）**时，车内光线变化及按电源键/点击按钮触发的亮度渐变动画会在数十毫秒内提交亮度更新，立刻把已熄灭的屏幕重新点亮；
     - 此外，守护进程与服务原本持有 `SCREEN_DIM_WAKE_LOCK`，在达到系统熄屏超时（如 30 秒）后会触发 `BRIGHT → DIM` 变暗亮度动画，同样每 30 秒重新点亮物理屏；且旧版后台守护进程因协议号未升级（`proto=15`）残留未热更新。
  2. **投屏期间手机发热严重**：
     - 上述物理 OLED 屏无法保持熄屏叠加了约 `400–700mA`（~2–3W）额外功耗与发热；
     - `CarPlay-Video-Pump` 因编码器出队等待仅 `6ms` + 空闲休眠 `1ms`，在静态/低帧率阶段以 `154–178 Hz` 高频空转轮询；
     - 主/副屏静态保活重绘间隔仅 `350ms`（约 3fps 双编码器无谓唤醒 GPU）；仪表盘副屏以 `30fps / 3.0Mbps` 过度编码；
     - `CarMediaNotificationListener` 对所有应用通知（含高德 1Hz 导航、微信、系统通知）均触发 `MediaSessionManager.getActiveSessions()` IPC 轮询。
- **核心修复（零回归高德 450dpi 导航保活、60fps 主屏流畅度、锁屏防超时、红绿灯/歌词与 v0.7.2 修复）**：
  1. **熄屏保活彻底加固（`CarDisplayProtocol`, `CarDisplayDaemon`, `CarPlaySessionService`, `CarDisplayController`, `DaemonRecoveryPolicy`）**：
     - `CarDisplayProtocol.PROTOCOL_VERSION` 升至 `16`，自动静默热升级旧版后台 UID 2000 守护进程；
     - 硬件熄屏前自动暂存并临时暂停系统自动亮度（`screen_brightness_mode 1 → 0` + `80ms` 稳定等待），在亮屏恢复、断连释放、守护进程自升级与退出路径下无条件还原用户原自动亮度设置；
     - 熄屏态将 UID 2000 与前台服务唤醒锁由 `SCREEN_DIM_WAKE_LOCK` 升级为 `SCREEN_BRIGHT_WAKE_LOCK`（物理 OLED 仍保持 `powerMode=OFF` 零功耗），消除 30 秒变暗亮度动画复亮并保持锁屏 6 秒超时防护；
     - 为手动熄屏补充 `+300ms` 二次巩固、为电源键唤醒路径补充 `+450ms` 尾段巩固（均受状态机保护，再次按电源键或手动点亮立即恢复亮屏）。
  2. **显著降低投屏功耗与发热（`MediaCodecVideoSource`, `StreamSetupProbe`, `CarDisplayGlCompositor`, `GlFullScreenMirrorBridge`, `VideoBitrateAdapter`, `CarMediaNotificationListener`, `CarMediaSessionTracker`, `MediaControlPolicy`）**：
     - 编码器出队等待优化为中断驱动 `20ms`（有新帧 `<0.2ms` 立即返回，60fps 主屏零延迟回归）+ 空闲休眠 `2ms`，将视频泵空闲轮询频次降低约 3 倍；
     - 静态画面保活重绘间隔放宽至 `1000ms`（活跃帧与触控仍走实时 VSync 30/60fps）；
     - 仪表盘副屏优化为专属 `24fps / 2.0Mbps`（HEVC `1.5Mbps`），主屏维持 `60fps / 4.2Mbps` 与 `450dpi` 密度匹配不变；
     - 通知监听器新增纯 Java 媒体/歌词过滤策略，仅媒体/歌词/当前活跃媒体包变化时刷新 `MediaSession`，消除高德 1Hz 导航/微信/系统通知引发的 IPC 风暴（完整保留红绿灯与通知歌词）。
- **单测与验证**：在 `tests/ProbeTests.java` 新增 `runRound171Tests()` 全面验证上述策略与已有功能零冲突。

## 0.7.2 · 2026-12-17（修复仪表盘切换黑屏与卡顿、Apple Music 断连后自动恢复播放、车载 GNSS 定位大幅偏差）
- **实车日志根因定位（`v0.7.1` 宝马 iDrive 8.5 + 高版本 Android 设备 2026-12-17 早间实测日志 `carbridge-session-1797465642266.json` + `dumpsys media_session`）**：
  1. **仪表盘地图卡顿与切多媒体再切回地图黑屏**：
     - 切离仪表盘地图收到 `stopUI` 时未向车机发送流级 RTSP `TEARDOWN (type=111, uuid=altDisplayUuid)`，导致切回地图再次发起 `SETUP type=111` 时车机因旧流未释放返回 `400 Bad Request` 而黑屏；
     - 副屏 GL 渲染被限帧在 `15fps`（`66ms`）但编码器配置为 `60fps`，且发送泵空闲轮询误触发阻塞式回退路径（日志出现 4 次 `VIDEO_SOURCE_FALLBACK_BLOCKED`），同时 `forceKeyFrame` 未主动驱动副屏 GL 重绘导致编码器未及时产出 IDR 关键帧。
  2. **断连后 Apple Music 在手机端继续播放（回归根因）**：
     - `dumpsys media_session` 实证 Apple Music 在断连 `+49ms` 时已成功暂停，但在 `+1139ms` 又被自动恢复播放；根因是 `CarDisplayController.silenceNonSessionAudioOnDisconnect()` 抢占了临时音频焦点 `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` 并在 900ms 后释放，导致 AndroidX Media3 播放器收到 `AUDIOFOCUS_LOSS_TRANSIENT` 结束回调后自动恢复播放！
  3. **开启车载 GNSS 时定位偏差很大**：
     - 宝马 MGU 实车日志显示 `$GPGGA` 持续省略卫星数（`sats=0`）与 `HDOP` 且无 `$GPRMC`；同时 `$PASCD` 轮速更新触发了旧 `$GPGGA` 坐标的重复注入（911s 注入 1923 次，行进中坐标锯齿回跳），且未对中规车机可能下发的 GCJ-02 坐标系或大幅漂移车机 GNSS 进行对比校验，易与高德地图二次加偏叠加产生数百米偏差。
- **核心修复**：
  1. **仪表盘副屏流畅度与视图切换恢复（`AirplayPlistBuilders`, `RtspMessage`, `RtspRunState`, `EventChannelListener`, `StreamSetupProbe`, `CarDisplayGlCompositor`, `CarDisplayController`, `MediaCodecVideoSource`）**：
     - `stopUI` 立即调度流级 RTSP `TEARDOWN`（携带 `type=111` 与 `altDisplayUuid`），且 `SETUP type=111` 如遇 `400` 自动补发 `TEARDOWN` 并立即重试一次；
     - 仪表盘副屏 GL 渲染与编码器统一对齐 `30fps`，移除副屏发送泵错误的阻塞回退路径，响应 `forceKeyFrame` 时主动触发副屏 GL 立即重绘输出真实 IDR 关键帧，并修复旧泵退出时的竞态清理。
  2. **断连彻底静音不回弹（`CarDisplayController`, `CarMediaSessionTracker`, `CarBridgeEngine`）**：
     - 断连音频焦点由临时 `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE` 改为永久 `AUDIOFOCUS_GAIN`（向 Media3 下发永久 `AUDIOFOCUS_LOSS`，释放后绝不触发自动续播），并增加断连 `+450ms` 复检兜底与 3000ms 防抖；
     - Media3/Apple Music 断连暂停优先走幂等系统级 `KEYCODE_MEDIA_PAUSE`，仅在 60ms 后仍处于播放态时才补发通知动作；断连释放传入同步会话日志记录器以便留痕验证。
  3. **车载 GNSS 坐标系自动校准与防漂移（`Iap2VehicleLocationHelper`, `VehicleGnssMockInjector`）**：
     - 跳过仅 `$PASCD` 轮速更新引起的旧坐标重复注入；
     - 新增纯 Java `VehicleGnssDatumCalibrator`，在覆写 `GPS_PROVIDER` 前自动抓取手机原生 WGS-84 参考定位（`GPS/FUSED/NETWORK`），自动识别中规车机 GCJ-02 坐标系并迭代反算为 WGS-84（误差 `<0.01m`），对两种坐标系下均偏离手机实测定位 `≥250m` 的异常车机漂移自动拒注保护（全程绝不记录坐标）；
     - 补全 `satellites` extra 与速度/方向/海拔精度字段，避免高德因 0 卫星丢弃车载定位。
- **单测与验证**：更新 `runRound169Tests()` 并新增 `runRound170Tests()` 覆盖副屏 `TEARDOWN` bplist、`stopUI → showUI` 状态机、WGS-84/GCJ-02 往返精度、坐标系自动校准/漂移拦截与卫星数透传。

## 0.7.1 · 2026-12-16（修复宝马仪表盘副屏地图 `showUI` 后因 `forceKeyFrame` 误路由触发 `stopUI` 的问题）
- **修复仪表盘副屏地图不显示 / 闪退**：`EventChannelListener` 按 `params.uuid` 区分主屏与副屏 `forceKeyFrame`，命中副屏 UUID 时精准路由至 `type=111` 仪表盘副屏流并立即重注 SPS/PPS 与 IDR 关键帧；收到延迟 `showUI` 时立即刷新副屏关键帧；支持 `stopUI` 关闭后再次收到 `showUI` 自动重建副屏推流。
- **测试验证**：`tests/ProbeTests.java` 新增 `runRound169Tests()`，全量通过 **`4005`** 条纯 Java 断言。

## 0.7.0 · 2026-12-16（应用内直接下载安装更新、高德红绿灯倒计时与歌词同步、车机档案 JSON 在线热更新）
- **应用内直接下载并拉起系统安装更新**：新增纯 Android SDK 只读 `UpdateApkProvider` 与 `REQUEST_INSTALL_PACKAGES` 权限，更新弹窗支持直接下载 APK（实时进度条、取消与 APK 文件头校验）并自动拉起系统安装器完成覆盖升级，同时保留浏览器下载兜底。
- **高德红绿灯倒计时与实时歌词同步**：新增纯 Java `AmapTrafficLightHelper` 与 `MusicLyricsHelper`，在车机右侧媒体卡顶栏实时展示高德红/绿/黄灯倒计时胶囊，并在进度条上方显示 LRC / 通知栏实时同步歌词（不影响仪表盘曲名显示）。
- **车机档案 JSON 在线热更新**：新增公开目录 `profiles/headunits.json`，支持在「我的车机 → 车型适配方案」一键拉取最新社区车型档案并本地缓存（保留并保护已实测宝马 MGU 基线）。
- **开源致谢与测试**：在 `NOTICE` 与 `README.md` 新增对开源项目 HyperCar 的设计启发致谢；`tests/ProbeTests.java` 全量通过 **`4001`** 条纯 Java 断言。

## 0.6.1 · 2026-12-16（全新 Material 3 移动端 UI、自动检查更新、多品牌适配框架、Apple Music 播控与语音通话全面完善）

本次公开发布整合了自 `v0.4.27` 以来的多项重大体验与协议升级：

### 移动端界面与易用性全面升级
- **全新 Material 3 清爽界面**：默认外观改为「跟随手机系统」，全面采用 Material 3 无边框柔和色阶卡片、标准底栏导航（主页 / 应用 / 设置）与简洁两行列表；主页减负为聚焦连接主卡、渐进式准备提示与双列快捷入口；设置页精简去重为 2 组 6 项。
- **白话操作指引与防掉授权提示**：重写内置 5 页矢量图文「新手使用指南」、投屏方式说明与无线调试向导；补充「开发者选项 → 默认 USB 配置设为仅充电（或仅调试）」推荐设置，降低切换 Wi-Fi 或连接电脑后无线调试掉授权的概率。
- **关于与帮助 & 启动自动检查更新**：新增「关于与帮助」二级页（含版本信息、连点 5 次版本号显示/隐藏开发者实验室、作者 `yuangr`、公开仓库超链接与手动检查更新）；支持冷启动自动检查 GitHub Releases 最新正式版（离线或无外网环境静默容错），发现新版时弹出 Material 3 更新对话框并提供「稍后 / 去下载」。
- **适配 Android 13–16 预测性返回手势**：修复在 `targetSdk=36` 设备上从任意二级设置/准备菜单侧滑返回时直接退出应用的问题，现可准确逐级退回上一级页面。
- **双模式分流与一键静默授权（`daemonProto=15`）**：明确区分「独立车机屏」与「直接投屏（免无线调试）」两种方案；独立车机屏激活后支持一键静默补齐后台保活、媒体卡片通知使用权、无障碍服务并自动识别本机蓝牙 MAC。

### 车机交互、媒体播控与多品牌策略
- **车机视觉与旋钮焦点体验升级**：主画面新增抗锯齿圆角 Shader 与柔和蓝光焦点环过渡，左侧 Dock 顶栏改用连接状态指示点与矢量电量；重构 iDrive 旋钮左侧 Dock 优先聚焦、触屏自动隐藏，并修复主屏左推或逆时针旋转到顶部时无法返回左侧 Dock 栏的问题。
- **Apple Music / AndroidX Media3 播控与断连自动暂停**：针对 AndroidX Media3 播放器新增通知动作 `PendingIntent` 与系统媒体键多级可信播控路由（保留传统播放器直通播控零回归），修复右侧媒体卡无法控制 Apple Music 及断连后未自动暂停的问题。
- **多品牌无线 CarPlay 车机策略框架（社区适配）**：内置 13 套车机档案（以宝马 ID7–8.5 为实测基线，扩展奥迪、大众、奔驰、凯迪拉克、丰田、本田、林肯/福特及通用无线 CarPlay 盒子），支持默认自动识别、可选 `_airplay._tcp.` mDNS 动态端口发现与多车独立密钥/Wi-Fi 凭证隔离。

### 音频、微信语音与通话链路修复
- **独立导航音频通道修复**：完整支持宝马 `type=101` 48kHz 单声道 OPUS 编码、发送 `duckAudio` / `unduckAudio` 联动车机音量旋钮，并增加异常自动注销 `AudioPolicy` 回退至主媒体通道的防静音兜底。
- **微信语音 / VoIP 与通话优化**：通过 `AudioPolicy` 捕获微信语音条并自动对导航与背景音乐施加 `-12 dB` 闪避；修复 48kHz→16kHz 上行重采样、部分机型通话模式保持与 PCM 软拐点防爆音限幅。

### 测试验证
- `tests/ProbeTests.java` 全量通过 **`3991`** 条纯 Java 断言；已在 GitHub Actions CI 自动编译签名并通过覆盖升级校验。

---

## 0.4.27 · 2026-12-14（公开版基线）

### 实车验证基线（仅在宝马 iDrive 8.5 / MGU 车机验证）
- **连接与会话**：蓝牙 RFCOMM iAP2 握手 + 车载热点交接（含缓存热点回退）、mDNS/NSD 服务通告、HAP Pair-Setup / Pair-Verify 持久化加密会话；Phase 1 辅助唤醒缩短至 `3.5s` 启动 / `2.5s` 退避，第 2 次唤醒支持 `ACCESSORY_UUID` SDP 回退。
- **视频与虚拟屏**：独立 `VirtualDisplay`（宿主同密度锁定）+ `EGL14/GLES20` 60fps 硬件合成（CarPlay 侧栏 Dock、3×3 桌面、双卡分屏、日夜模式跟随、物理屏熄屏保活）；`UID 2000` 守护进程支持免 Shizuku 无线 ADB 激活及 `v8+` 无 Wi-Fi Binder 静默自升级（当前 `PROTOCOL_VERSION = 9`）。
- **音频与语音**：`type=102` 48kHz/192kbps AAC-LC 加密媒体音频（RTCP 时钟同步）、`type=101` 独立导航播报混音、原车麦克风语音助手上行（`type=107` / `type=100`）。
- **仪表盘与方向盘联动**：宝马仪表盘地图副屏（`disp[1]`）、高德 CarLink TBT 转向引导（`0x5201/0x5202`）、媒体信息（`0x5001`）与专辑封面 FileTransfer（`0x80` 去重加速）、方向盘切歌。

### `0.4.27` 新增与加固
- **IPC 安全加固**：新增纯 Java `IpcSecurityPolicy`，`CarDisplayDaemon.onTransact()` 强制校验调用方 UID 及 `TX_LAUNCH_ACTIVITY` / `TX_SELF_UPGRADE` 目标参数；`ShizukuBridgeProvider` 强制校验调用方 UID 与 128-bit 一次性注册令牌；`ShizukuClient` 收到新 Binder 时立即重置授权状态；移除未使用的 `MANAGE_EXTERNAL_STORAGE` 并将 `usesCleartextTraffic` 收紧为 `false`；`tools/carplay_test_platform.py` 默认绑定 `127.0.0.1`。
- **通话音频链路 Phase 1（待实车验证）**：新增 `CarPlayTelephonyProtocol`、`CarPlayTelephonyBridge` 与 `TX_START_PSTN_CALL_AUDIO` / `TX_STOP_PSTN_CALL_AUDIO`，自动协商 `type=100 audioType=telephony`（优先 `OPUS_16`），通过 `AudioManager.OnModeChangedListener`（免 `READ_PHONE_STATE`）触发双工 ChaCha20-Poly1305 Opus RTP 桥接，管道受限时自动回退原车蓝牙 HFP。
- **宝马 iDrive 旋钮投屏焦点导航（待实车验证）**：新增 `KnobFocusNavigator`、多屏无障碍节点扫描与 `CarDisplayGlCompositor` `GL_SCISSOR_TEST` 青蓝色焦点框绘制，支持旋钮旋转遍历、四向摇杆空间近邻跳转及按下 `ACTION_CLICK` / 合成点击。
- **车辆 GNSS + `$PASCD` 轮速融合定位（待实车路测）**：实验开关（默认关闭）支持将车机 `0xFFFA/0xFFFB` 位置与轮速遥测融合注入 `GPS_PROVIDER`。
- **测试验证**：`tests/ProbeTests.java` 通过全量 `3918` 项纯 Java 断言。
