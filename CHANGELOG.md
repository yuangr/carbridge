# 更新日志（CHANGELOG）

> 本公开仓库从 `v0.4.27` 起步，记录公开版功能演进与发布基线。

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
- **微信语音 / VoIP 与通话优化**：通过 `AudioPolicy` 捕获微信语音条并自动对导航与背景音乐施加 `-12 dB` 闪避；修复 48kHz→16kHz 上行重采样、三星机型通话模式保持与 PCM 软拐点防爆音限幅。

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
