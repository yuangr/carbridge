# 更新日志（CHANGELOG）

> 本公开仓库从 `v0.4.27` 起步，仅记录截止 `v0.4.27` 的完整能力基线与最新变更（不含内部早期探针历史记录）。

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
