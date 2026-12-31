# CarBridge

> **当前版本：`v0.9.6`（Community Edition）** · 本公开仓库为开源核心版，包含完整无线 CarPlay 协议栈、极简双虚拟屏与宽屏并排分屏、全屏宽屏应用与环境模糊留边、Manifest 自动探测兼容缩放、三档低功耗自适应帧率、仪表盘副屏保活与独立 3 档视野缩放（默认广角紧凑 + 柔焦底图）、视频低延迟热切、媒体/歌词与基础通话优化，以及桌面模拟车机控制台，默认优先保留原车蓝牙免提（HFP）通话。

> **⚠️ 实车验证范围声明**：本项目目前**仅在宝马 iDrive 8.5（BMW MGU）车机**上完成实车测试验证。其他品牌无线 CarPlay 车机（奥迪、大众、奔驰、凯迪拉克、丰田、本田、林肯/福特、通用后装盒子及宝马 iD7/iD9 音频降级状态机等）均标注为「社区适配 / 实验性」，**未经实车测试验证**，连接兼容性与显示、音频表现可能存在差异，欢迎提交 Issue 反馈。

CarBridge 是一个开源的 Android 无线车机互联项目，可将 Android 手机上的导航、音乐、应用画面与语音能力以接近原生无线 CarPlay 的体验投射到车机中控屏与仪表盘。

---

## 功能状态总览

### ✅ 一、已实现并实车验证通过（BMW iDrive 8.5）
- **Material 3 界面与便捷向导**：默认跟随手机系统浅色/深色主题；提供「独立车机屏」与「直接投屏（免无线调试）」双模式切换、5 步新手授权图文指引、手机端快捷遥控栏（桌面 / 返回 / 高德 / 播停 / 仪表盘模式热切），以及**应用内下载并拉起系统安装更新**。
- **无线连接、自动化与无感回连**：支持蓝牙握手与 ACL 自动连接（过滤 BLE 数字钥匙、手动断开冷却，支持 Tasker/快捷指令通过 `ACTION_CONNECT`/`ACTION_DISCONNECT` 触发）、专用无互联网 Wi-Fi 通道（保留手机 5G/4G 联网并排除 `tun*` VPN 网卡）、多车独立加密配对持久化；内置免 Shizuku 无线调试配对向导（兼容本机 Wi-Fi 接口 IP TLS 校验）与后台守护进程（`daemonProto=33`）自动热升级，具备权限时支持无障碍服务静默恢复。
- **极简双虚拟屏、宽屏分屏与低功耗**：
  - 独立地图专屏 + 宽屏并排分屏（`Map + App` 双显），支持三档地图缩放（大/平衡/紧凑）、零裁剪主屏与高 DPI 大屏上限保护；
  - 60fps GL 硬件合成 + **三档 VFR 自适应降帧（60/30/20fps）**、弱链过期非 IDR 帧丢弃与编码器动态码率自动恢复；
  - 倒车/车机借屏（`borrow(3)/unborrow(4)`）保持主屏 TCP 存活并在归还时原子刷新 `avcC + IDR` 瞬时恢复，长借屏（`>3s`）自动重建音频防静默；
  - 支持高版本 Android 虚拟屏横屏覆写（QQ 音乐、B 站等应用跨屏续播）、熄屏保活伪黑屏页（`FakeScreenOffActivity`）与结束投屏亮度还原。
- **仪表盘副屏与多地图联动**：
  - `type=111` 副屏拆分独立 `ClusterCanvasRenderer` 与 `ClusterStreamCoordinator`，支持 `stopUI` 保活/拆流防黑屏、二次导航恢复与视频播放时后台低帧率降载；
  - 支持仪表盘 `safeArea` 右翼渐变与车标居中优化、仪表盘水平微调（`±6%` UI）；
  - 支持 iAP2 RouteGuidance 突发流控与 2 步路线预览、高德红绿灯倒计时与导航转向引导，非高德地图自动回退实时地图镜像，支持手机端免重连热切地图/卡片模式。
- **媒体音频、视频低延迟与基础通话优化**：
  - `type=102` 48kHz AAC-LC 加密媒体音频（UDP `QOS_DSCP_EF` 优先级 + 队列丢帧断点重同步）、`type=101` 独立导航播报（48kHz 单声道 OPUS + 原车音量联动）；
  - 视频场景支持低延迟 `type=100` 零卡顿热切与 `VideoSyncDelayBuffer` 音画同步缓冲，以及旋钮快进/快退 15 秒；
  - 媒体卡支持专辑封面模糊氛围底图与 5 行渐变可展开同步歌词（网易云音乐、QQ 音乐、Apple Music 等）；
  - 断连音量上限保护、通话挂断后自动恢复播放（`PostCallRestore`）、通话期间防回声挂起通信叠加层（`VoipCallAudioPolicy`），保留蓝牙 HFP SCO 优先仲裁；
  - 方向盘语音键支持在「系统语音助手 / 高德地图语音」之间切换。
- **诊断、解耦架构与测试工具**：每次会话自动生成健康摘要（`SESSION_HEALTH_SUMMARY`），连续点击版本号 5 次解锁开发者实验室；引入 `AppCatalog` 去硬编码与 `CarBridgeEdition` 开源核心解耦；附带桌面模拟车机控制台（`tools/carplay_test_platform.py`）与全量 `ProbeTests` 单元测试。

### 🧪 二、社区适配 / 实验性（待更多车型实车验收）
- **宝马 iD7/iD9 音频降级协调器（`AudioStreamCoordinator`）**：内置 iD7 `nbtAudioFirst` 与 iD9 `type=103`/`GETANCHOR` 降级状态机，当前仅通过单元测试，**尚未在真实 iD7/iD9 车机验证**。
- **多品牌无线 CarPlay 车机策略框架与远端档案热更新**：内置 13 套车型策略，支持在「我的车机 → 车型适配方案」一键从 `profiles/headunits.json` 在线拉取最新社区车机档案（仅 `bmw_mgu` 实测通过，其余车型为社区适配）。
- **车辆高精度定位与轮速融合**：接收车机卫星定位与车速信号，可选注入系统定位以改善隧道、地库弱信号场景下的导航漂移（默认关闭，需在设置中手动开启）。

### ⭐ 三、Pro 版专属能力（非本公开核心仓范围）
- **微信语音双工与特定机型运营商通话深度适配**：支持 Android 17+ 微信语音通话双向走车机扬声器与车顶麦，以及特定机型（如三星等）运营商通话上行链路深度适配。
- **HUD 第三屏独立渲染**：在中控主屏、仪表盘副屏及转向文字/箭头引导之外，支持 HUD 独立视频流投射。
- **旋钮高级交互**：支持分屏双卡片间旋钮焦点自由切换与自定义长按按键映射。

### 🚧 四、开源版未实现 / 规划中功能
- **有线 USB 连接模式**：当前仅支持无线连接，暂不支持通过 USB 数据线直连车机。
- **通话界面与方向盘按键深度融合**：当前通话功能聚焦底层音频桥接与原车 HFP 配合，尚未提供独立来电悬浮卡片及方向盘接听/挂断联动。

---

## 本地构建与测试

本项目不依赖 Gradle 或 AndroidX，使用 JDK 17/21 与 Android SDK 36 直接构建：

```powershell
# Windows: 运行单元测试 / 编译完整 APK
./build.ps1 -TestOnly
./build.ps1 -SdkPath "$env:ANDROID_HOME" -JavaPath "$env:JAVA_HOME"
```

```bash
# macOS: 运行单元测试 / 编译完整 APK（本地新签名可追加 --allow-new-signing-key）
./build-macos.sh --test-only
./build-macos.sh --allow-new-signing-key
```

---

## 发布签名与真伪校验
- **官方固定签名指纹（SHA-256）**：
  - `EB:1C:05:10:14:D5:36:42:4C:6C:4A:7A:CF:01:93:5F:9F:E0:0F:2B:1A:16:CB:6F:80:B2:BD:FF:55:3D:62:12`
  - 本仓库已配置固定发布签名密钥，后续官方 Release 版本均使用同一签名证书发布，支持从 `v0.8.0` / `v0.7.4` 直接覆盖升级。
- **本地核验安装包签名**：下载 Release APK 后，可通过 Android SDK 的 `apksigner` 核对签名指纹是否与上方一致：
  ```bash
  apksigner verify --print-certs carbridge-<version>.apk
  ```
- **完整性校验**：每个 Release 均附带 `SHA256SUMS.txt`，安装前建议核对 APK 的 SHA-256 摘要是否一致。

## 安全与隐私说明
- 后台服务严格限制调用来源权限，防止其他应用未授权访问；`CarPlayHomeActivity` 与 `CarPlayMediaCardActivity` 均收紧为 `exported="false"`。
- `ACCESS_COARSE_LOCATION` / `ACCESS_FINE_LOCATION` 仅用于可选的车机定位融合与本地无线连接状态辅助，不进行任何后台位置追踪或上报。
- 应用默认禁用明文网络传输，不申请全局文件管理权限与敏感电话状态权限。
- 更多安全细节与漏洞反馈流程见 [SECURITY.md](SECURITY.md)。

## 免责声明与许可证
- 本项目为独立开源互操作研究项目，与 Apple Inc.、BMW AG 或高德软件无任何隶属或授权关系。
- 仓库内**不包含**任何专有硬件密钥、闭源固件、私有证书或受版权保护的第三方资产。
- **名称与品牌保留**：`CarBridge` 名称与官方图标仅用于本官方仓库及其官方发布渠道；`GPL-3.0` 仅授权源代码本身，不授权第三方在修改或重打包版本中冒用官方名义进行推广或分发。
- 源码采用 [GNU General Public License v3.0 (GPL-3.0)](LICENSE) 开源；特别鸣谢 [HyperCar](https://github.com/fw867/hypercar) 等开源项目在车机档案与交互思路上的启发，详细协议参考与致谢见 [NOTICE](NOTICE)。
