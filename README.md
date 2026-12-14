# CarBridge

> **⚠️ 实车验证范围声明**：本项目目前**仅在宝马 iDrive 8.5（BMW MGU）车机**上完成实车测试验证（测试手机：Android 17 / SDK 37）。其他品牌车机或非宝马 iDrive 8.5 车机均**未经实测适配**，协议握手参数与显示/音频通道可能存在差异。

CarBridge 是一个纯原生 Android SDK（无 Gradle、无 AndroidX、无第三方闭源依赖）实现的开源车机互联与无线 CarPlay 协议研究项目。通过独立 `VirtualDisplay`、OpenGL ES 2.0 硬件合成与 `UID 2000` 特权守护进程，将 Android 应用、导航、媒体与语音能力以接近原生 CarPlay 的体验桥接至车机屏幕与仪表盘。

---

## 功能状态总览

### ✅ 一、已实现并实车验证通过（BMW iDrive 8.5）
- **无线发现与双阶段连接**：蓝牙 RFCOMM iAP2 握手、`0x5702/0x5703` 车载热点交接（含缓存热点快速回退）、本地 mDNS/NSD（`_carplay-ctrl._tcp` / `_iap2._tcp`）、HAP Pair-Setup / Pair-Verify 持久化加密会话。
- **独立虚拟屏与 60fps 硬件合成**：通过 `UID 2000` 守护进程创建独立横屏 `VirtualDisplay`（宿主同密度防缩放畸变），`EGL14/GLES20` 60fps 实时合成 CarPlay 左侧 Dock、3×3 应用桌面、双卡分屏（导航 + 媒体卡片）、日夜模式自动跟随及物理屏熄屏后台保活。
- **触控反控与无障碍桥接**：车机触摸屏坐标实时映射与连续手势注入；支持免 Shizuku 无线 ADB 自动配对激活及 `v8+` 守护进程无 Wi-Fi Binder 静默自升级。
- **高质量双通道音频**：`type=102` 主媒体音频（48kHz / 192kbps AAC-LC，ChaCha20-Poly1305 加密 + RTCP 时钟同步）与 `type=101` 独立导航播报混音通道；支持保留车机原蓝牙免提通道。
- **仪表盘双屏与导航/媒体联动**：
  - 副屏仪表盘地图推流（`disp[1]`，1920×900@60fps 独立渲染）；
  - 高德地图 CarLink（`AmapLinkNavTracker`）及车机版 TBT 转向引导（iAP2 `0x5201/0x5202`）；
  - 仪表盘媒体曲目信息（`0x5001`）、专辑封面图片传输（iAP2 FileTransfer `0x80` 去重加速）与方向盘切歌按键。
- **原车麦克风语音助手**：支持通过方向盘语音键激活车机麦克风上行（`type=107` / `type=100`）并触发语音识别。
- **诊断日志与本地模拟器**：增量节流日志导出至 `Download/carbridge`，附带 Python 本地车机模拟控制台（`tools/carplay_test_platform.py`，默认监听 `127.0.0.1`）。

### 🧪 二、已实现待实车验证 / 实验性功能（`v0.4.27` 新增）
- **车辆 GNSS + `$PASCD` 轮速融合定位注入**：解析车机 iAP2 `0xFFFA/0xFFFB` 高精度位置与轮速遥测，可选注入系统 `GPS_PROVIDER` 改善隧道/地库导航定位（实验开关默认关闭，待 D 挡路测验收）。
- **通话音频链路（Phase 1）**：自动协商车机 `type=100 audioType=telephony`（优先 16kHz `OPUS_16`），通过 `UID 2000` PSTN 重定向管道与 `AudioManager.OnModeChangedListener`（免 `READ_PHONE_STATE`）桥接双工加密通话音频；若设备 OEM/SELinux 拦截任一方向管道，立即安全回退原车蓝牙 HFP。
- **宝马 iDrive 旋钮投屏焦点导航**：基于多屏无障碍节点扫描、行序过滤与四向摇杆空间近邻跳转，在 GL 合成层零额外纹理绘制 CarPlay 青蓝色焦点框，按下旋钮执行 `ACTION_CLICK` / 合成点击（无障碍关闭时自动回退 DPAD/TAB 注入）。
- **Phase 1 蓝牙唤醒优化**：缩短配对等待与重试退避，第 2 次唤醒在通道 4 失败后自动回退标准 `ACCESSORY_UUID` SDP 查找。

### 🚧 三、未实现 / 规划中功能
- **非宝马车机适配**：奔驰 MBUX、奥迪 MMI、大众 MIB、丰田/本田等车机的 `/info` 能力档位、音频延迟与屏幕状态机尚未实车测试。
- **有线 USB CarPlay 模式**：当前仅支持无线蓝牙 + Wi-Fi 链路，未实现 USB iAP2 / NCM 有线连接。
- **来电与原生通话 UI 深度融合**：通话音频链路 Phase 1 聚焦底层音频桥接，暂未在 CarPlay 投屏层提供独立来电悬浮卡片与方向盘接听/挂断联动。
- **HUD 第三屏（`disp[2]`）独立渲染**：目前仅利用仪表盘副屏（`disp[1]`）与 iAP2 TBT 文字/箭头引导，尚未对 HUD 视频流做独立推流。
- **旋钮高级交互**：暂不支持分屏双卡片间旋钮焦点切换、旋钮长按快捷键与自定义映射。

---

## 本地构建与测试

本项目不使用 Gradle 与 AndroidX，直接通过 PowerShell 脚本调用 JDK 21 与 Android SDK 36 编译打包：

```powershell
# 仅运行纯 Java 领域层单元测试（3918+ 项断言）
./build.ps1 -TestOnly

# 编译完整 APK（本地自动生成调试签名并校验）
./build.ps1 -SdkPath "$env:ANDROID_HOME" -JavaPath "$env:JAVA_HOME"
```

### 本地车机模拟联调
```bash
python3 tools/carplay_test_platform.py --host 127.0.0.1
```

---

## 安全与隐私边界
- `domain/` 层严禁任何 `android.*` 导入，保持纯 Java 可测性。
- `UID 2000` 守护进程强制校验 `Binder.getCallingUid()`（仅放行 `0`、`2000` 与应用自身 UID）及一次性 128-bit 注册令牌。
- 应用默认关闭明文 HTTP（`usesCleartextTraffic="false"`），不申请 `MANAGE_EXTERNAL_STORAGE` 与 `READ_PHONE_STATE`。
- 详见 [SECURITY.md](SECURITY.md)。

## 免责声明与许可证
- 本项目为独立开源互操作研究项目，与 Apple Inc.、BMW AG 或高德软件无任何隶属或授权关系。
- 仓库内**不包含**任何 Apple MFi 认证芯片密钥、专有固件、私有证书或受版权保护的闭源资产。
- 源码采用 [Apache License 2.0](LICENSE) 开源，第三方协议参考与致谢见 [NOTICE](NOTICE)。
