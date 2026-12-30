// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java multi-brand wireless CarPlay headunit profile catalog, Bluetooth/mDNS strategy matrix,
 * per-vehicle HAP slot derivation, and live codec/display pre-assessment
 * (zero {@code android.*} or external JSON library dependencies).
 */
public final class HeadunitProfileRegistry {

    public static final String PROFILE_AUTO = "auto";
    public static final String PROFILE_BMW_MGU = "bmw_mgu";
    public static final String PROFILE_BMW_ID9 = "bmw_id9";
    public static final String PROFILE_BMW_NBT = "bmw_nbt";
    public static final String PROFILE_GENERIC = "generic_carplay";
    public static final String REMOTE_PROFILES_URL =
        "https://raw.githubusercontent.com/yuangr/carbridge/main/profiles/headunits.json";

    public static final class HeadunitProfile {
        public final String id;
        public final String brandName;
        public final String displayName;
        public final String modelSubtitle;
        public final String pairingHint;
        public final boolean verified;
        public final List<String> btNameKeywords;
        public final List<String> modelKeywords;
        public final List<String> manufacturerKeywords;
        public final boolean hevcPreferred;
        public final boolean supportsClusterAltScreen;
        public final boolean supportsDualManeuver;
        public final boolean supportsNavAudio101;
        public final int recommendedFps;
        public final boolean usesBmwVerifiedChannel4;
        public final boolean allowOutboundIap2;
        public final boolean preferMdnsAirplay;
        public final boolean registerCarPlayMarkerUuid;
        public final boolean supportsIpv6;
        public final List<Integer> fallbackAirplayPorts;
        public final boolean openEaSessions;
        public final boolean sendTransportIdentifier;
        public final boolean keepCallAudioProfile;
        public final boolean useScreenResourceLifecycle;
        public final boolean id9ScreenBootstrap;
        public final boolean nbtAudioFirst;

        /** Legacy 8-arg constructor kept for backwards compatibility with existing callers/tests. */
        public HeadunitProfile(
                String id,
                List<String> modelKeywords,
                List<String> manufacturerKeywords,
                boolean hevcPreferred,
                boolean supportsClusterAltScreen,
                boolean supportsDualManeuver,
                boolean supportsNavAudio101,
                int recommendedFps) {
            this(id,
                defaultBrandName(id),
                defaultDisplayName(id),
                "",
                defaultPairingHint(id),
                PROFILE_BMW_MGU.equals(id),
                Collections.emptyList(),
                modelKeywords,
                manufacturerKeywords,
                hevcPreferred,
                supportsClusterAltScreen,
                supportsDualManeuver,
                supportsNavAudio101,
                recommendedFps,
                PROFILE_BMW_MGU.equals(id) || "bmw_nbt".equals(id),
                true,
                !PROFILE_BMW_MGU.equals(id),
                !PROFILE_BMW_MGU.equals(id),
                true,
                Collections.singletonList(7000));
        }

        public HeadunitProfile(
                String id,
                String brandName,
                String displayName,
                String modelSubtitle,
                String pairingHint,
                boolean verified,
                List<String> btNameKeywords,
                List<String> modelKeywords,
                List<String> manufacturerKeywords,
                boolean hevcPreferred,
                boolean supportsClusterAltScreen,
                boolean supportsDualManeuver,
                boolean supportsNavAudio101,
                int recommendedFps,
                boolean usesBmwVerifiedChannel4,
                boolean allowOutboundIap2,
                boolean preferMdnsAirplay,
                boolean registerCarPlayMarkerUuid,
                boolean supportsIpv6,
                List<Integer> fallbackAirplayPorts) {
            this(id, brandName, displayName, modelSubtitle, pairingHint, verified,
                btNameKeywords, modelKeywords, manufacturerKeywords,
                hevcPreferred, supportsClusterAltScreen, supportsDualManeuver, supportsNavAudio101,
                recommendedFps, usesBmwVerifiedChannel4, allowOutboundIap2, preferMdnsAirplay,
                registerCarPlayMarkerUuid, supportsIpv6, fallbackAirplayPorts,
                PROFILE_BMW_MGU.equals(id) || "audi_mib".equals(id) || PROFILE_GENERIC.equals(id),
                !PROFILE_BMW_ID9.equals(id) && !PROFILE_BMW_NBT.equals(id),
                false,
                PROFILE_BMW_MGU.equals(id) || PROFILE_BMW_ID9.equals(id)
                    || PROFILE_BMW_NBT.equals(id) || "mercedes_mbux".equals(id),
                PROFILE_BMW_ID9.equals(id),
                PROFILE_BMW_NBT.equals(id));
        }

        public HeadunitProfile(
                String id,
                String brandName,
                String displayName,
                String modelSubtitle,
                String pairingHint,
                boolean verified,
                List<String> btNameKeywords,
                List<String> modelKeywords,
                List<String> manufacturerKeywords,
                boolean hevcPreferred,
                boolean supportsClusterAltScreen,
                boolean supportsDualManeuver,
                boolean supportsNavAudio101,
                int recommendedFps,
                boolean usesBmwVerifiedChannel4,
                boolean allowOutboundIap2,
                boolean preferMdnsAirplay,
                boolean registerCarPlayMarkerUuid,
                boolean supportsIpv6,
                List<Integer> fallbackAirplayPorts,
                boolean openEaSessions,
                boolean sendTransportIdentifier,
                boolean keepCallAudioProfile,
                boolean useScreenResourceLifecycle,
                boolean id9ScreenBootstrap,
                boolean nbtAudioFirst) {
            this.id = (id != null && !id.trim().isEmpty()) ? id.trim() : PROFILE_GENERIC;
            this.brandName = (brandName != null && !brandName.trim().isEmpty())
                ? brandName.trim() : defaultBrandName(this.id);
            this.displayName = (displayName != null && !displayName.trim().isEmpty())
                ? displayName.trim() : defaultDisplayName(this.id);
            this.modelSubtitle = modelSubtitle != null ? modelSubtitle.trim() : "";
            this.pairingHint = (pairingHint != null && !pairingHint.trim().isEmpty())
                ? pairingHint.trim() : defaultPairingHint(this.id);
            this.verified = verified;
            this.btNameKeywords = btNameKeywords != null
                ? Collections.unmodifiableList(new ArrayList<>(btNameKeywords))
                : Collections.emptyList();
            this.modelKeywords = modelKeywords != null
                ? Collections.unmodifiableList(new ArrayList<>(modelKeywords))
                : Collections.emptyList();
            this.manufacturerKeywords = manufacturerKeywords != null
                ? Collections.unmodifiableList(new ArrayList<>(manufacturerKeywords))
                : Collections.emptyList();
            this.hevcPreferred = hevcPreferred;
            this.supportsClusterAltScreen = supportsClusterAltScreen;
            this.supportsDualManeuver = supportsDualManeuver;
            this.supportsNavAudio101 = supportsNavAudio101;
            this.recommendedFps = recommendedFps > 0 ? recommendedFps : 30;
            this.usesBmwVerifiedChannel4 = usesBmwVerifiedChannel4;
            this.allowOutboundIap2 = allowOutboundIap2;
            this.preferMdnsAirplay = preferMdnsAirplay;
            this.registerCarPlayMarkerUuid = registerCarPlayMarkerUuid;
            this.supportsIpv6 = supportsIpv6;
            if (fallbackAirplayPorts != null && !fallbackAirplayPorts.isEmpty()) {
                List<Integer> cleanPorts = new ArrayList<>();
                for (Integer p : fallbackAirplayPorts) {
                    if (p != null && p > 0 && p <= 65535 && !cleanPorts.contains(p)) {
                        cleanPorts.add(p);
                    }
                }
                this.fallbackAirplayPorts = cleanPorts.isEmpty()
                    ? Collections.singletonList(7000)
                    : Collections.unmodifiableList(cleanPorts);
            } else {
                this.fallbackAirplayPorts = Collections.singletonList(7000);
            }
            this.openEaSessions = openEaSessions;
            this.sendTransportIdentifier = sendTransportIdentifier;
            this.keepCallAudioProfile = keepCallAudioProfile;
            this.useScreenResourceLifecycle = useScreenResourceLifecycle;
            this.id9ScreenBootstrap = id9ScreenBootstrap;
            this.nbtAudioFirst = nbtAudioFirst;
        }

        /**
         * Returns a policy-locked copy protecting verified receiver startup invariants from stale
         * or mismatched remote catalog entries (inspired by HyperCar's {@code connectionPolicy()}).
         */
        public HeadunitProfile connectionPolicy() {
            if (PROFILE_BMW_MGU.equals(id)) {
                return new HeadunitProfile(
                    id, brandName, displayName, modelSubtitle, pairingHint, verified,
                    btNameKeywords, modelKeywords, manufacturerKeywords,
                    hevcPreferred, supportsClusterAltScreen, supportsDualManeuver, supportsNavAudio101,
                    recommendedFps,
                    true, true, false, false, supportsIpv6,
                    Collections.singletonList(7000),
                    true, true, keepCallAudioProfile, true, false, false);
            }
            if (PROFILE_BMW_ID9.equals(id)) {
                return new HeadunitProfile(
                    id, brandName, displayName, modelSubtitle, pairingHint, verified,
                    btNameKeywords, modelKeywords, manufacturerKeywords,
                    hevcPreferred, supportsClusterAltScreen, supportsDualManeuver, supportsNavAudio101,
                    recommendedFps,
                    false, true, true, registerCarPlayMarkerUuid, true,
                    fallbackAirplayPorts,
                    false, false, keepCallAudioProfile, true, true, false);
            }
            if (PROFILE_BMW_NBT.equals(id)) {
                return new HeadunitProfile(
                    id, brandName, displayName, modelSubtitle, pairingHint, verified,
                    btNameKeywords, modelKeywords, manufacturerKeywords,
                    hevcPreferred, supportsClusterAltScreen, supportsDualManeuver, supportsNavAudio101,
                    recommendedFps,
                    true, allowOutboundIap2, preferMdnsAirplay, registerCarPlayMarkerUuid, supportsIpv6,
                    fallbackAirplayPorts,
                    false, false, keepCallAudioProfile, true, false, true);
            }
            if ("mercedes_mbux".equals(id)) {
                return new HeadunitProfile(
                    id, brandName, displayName, modelSubtitle, pairingHint, verified,
                    btNameKeywords, modelKeywords, manufacturerKeywords,
                    hevcPreferred, supportsClusterAltScreen, supportsDualManeuver, supportsNavAudio101,
                    recommendedFps,
                    usesBmwVerifiedChannel4, allowOutboundIap2, preferMdnsAirplay,
                    registerCarPlayMarkerUuid, supportsIpv6, fallbackAirplayPorts,
                    openEaSessions, sendTransportIdentifier, keepCallAudioProfile, true, false, false);
            }
            if (nbtAudioFirst) {
                return new HeadunitProfile(
                    id, brandName, displayName, modelSubtitle, pairingHint, verified,
                    btNameKeywords, modelKeywords, manufacturerKeywords,
                    hevcPreferred, supportsClusterAltScreen, supportsDualManeuver, supportsNavAudio101,
                    recommendedFps,
                    usesBmwVerifiedChannel4, allowOutboundIap2, preferMdnsAirplay,
                    registerCarPlayMarkerUuid, supportsIpv6, fallbackAirplayPorts,
                    openEaSessions, sendTransportIdentifier, keepCallAudioProfile,
                    useScreenResourceLifecycle, id9ScreenBootstrap, false);
            }
            return this;
        }

        public boolean isBmwFamily() {
            return id.startsWith("bmw_");
        }

        public String strategySummary() {
            return String.format(Locale.ROOT,
                "id=%s brand=%s verified=%s ch4=%s outboundIap2=%s mdns=%s markerUuid=%s ipv6=%s ea=%s txId=%s keepHfp=%s screenLife=%s id9Boot=%s nbtAudio1st=%s ports=%s",
                id, brandName, verified, usesBmwVerifiedChannel4, allowOutboundIap2,
                preferMdnsAirplay, registerCarPlayMarkerUuid, supportsIpv6,
                openEaSessions, sendTransportIdentifier, keepCallAudioProfile,
                useScreenResourceLifecycle, id9ScreenBootstrap, nbtAudioFirst, fallbackAirplayPorts);
        }

        private static String defaultBrandName(String id) {
            if (id != null && id.startsWith("bmw_")) return "宝马";
            return "通用无线 CarPlay";
        }

        private static String defaultDisplayName(String id) {
            if (PROFILE_BMW_MGU.equals(id)) return "宝马 iDrive 7 / 8 / 8.5";
            return "通用无线 CarPlay";
        }

        private static String defaultPairingHint(String id) {
            if (id != null && id.startsWith("bmw_")) {
                return "在宝马中控「移动设备 → 连接新设备」搜索本手机并勾选 Apple CarPlay";
            }
            return "先开启 CarPlay 广播，再在车机蓝牙/手机互联界面搜索本手机并启用无线 CarPlay";
        }
    }

    public static final class CapabilityAssessment {
        public final String profileId;
        public final String selectedCodec;
        public final int targetFps;
        public final boolean mediaAudio102Ready;
        public final boolean navAudio101Ready;
        public final boolean altScreenReady;
        public final boolean dualManeuverReady;

        public CapabilityAssessment(
                String profileId,
                String selectedCodec,
                int targetFps,
                boolean mediaAudio102Ready,
                boolean navAudio101Ready,
                boolean altScreenReady,
                boolean dualManeuverReady) {
            this.profileId = profileId;
            this.selectedCodec = selectedCodec;
            this.targetFps = targetFps;
            this.mediaAudio102Ready = mediaAudio102Ready;
            this.navAudio101Ready = navAudio101Ready;
            this.altScreenReady = altScreenReady;
            this.dualManeuverReady = dualManeuverReady;
        }

        public String summary() {
            return String.format(Locale.ROOT,
                "profile=%s codec=%s fps=%d media102=%s nav101=%s altScreen=%s dualManeuver=%s",
                profileId, selectedCodec, targetFps,
                mediaAudio102Ready, navAudio101Ready, altScreenReady, dualManeuverReady);
        }
    }

    private static final String BUILTIN_PROFILES_JSON =
        "[\n"
        + "  {\"id\":\"bmw_mgu\",\"brandName\":\"宝马\",\"displayName\":\"宝马 iDrive 7 / 8 / 8.5\",\"modelSubtitle\":\"MGU-48 / MGU22 · 通道4快速唤醒 + 直连 172.16.222.97\",\"pairingHint\":\"在宝马中控「移动设备 → 连接新设备」搜索本手机并勾选 Apple CarPlay；若手机断网，在系统 WLAN 忘记 DIRECT-BMW 热点\",\"verified\":true,\"btNames\":[\"BMW\",\"MINI\"],\"models\":[\"MGU-48\",\"MGU22\",\"MGU\"],\"manufacturers\":[\"BMW\",\"Harman\"],\"hevcPreferred\":true,\"supportsClusterAltScreen\":true,\"supportsDualManeuver\":true,\"supportsNavAudio101\":true,\"recommendedFps\":60,\"usesBmwVerifiedChannel4\":true,\"allowOutboundIap2\":true,\"preferMdnsAirplay\":false,\"registerCarPlayMarkerUuid\":false,\"supportsIpv6\":false,\"fallbackPorts\":[7000],\"openEaSessions\":true,\"sendTransportIdentifier\":true,\"keepCallAudioProfile\":false,\"useScreenResourceLifecycle\":true,\"id9ScreenBootstrap\":false,\"nbtAudioFirst\":false},\n"
        + "  {\"id\":\"bmw_nbt\",\"brandName\":\"宝马\",\"displayName\":\"宝马 iDrive 6 (NBT Evo)\",\"modelSubtitle\":\"NBT Evo · 经典宝马无线 CarPlay\",\"pairingHint\":\"在宝马 iDrive 6「互联驾驶 → 管理移动设备」连接新设备并勾选 Apple CarPlay\",\"verified\":false,\"btNames\":[\"NBTEVO\",\"NBT\"],\"models\":[\"NBTEVO\",\"NBT\"],\"manufacturers\":[\"BMW\"],\"hevcPreferred\":false,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":false,\"supportsNavAudio101\":true,\"recommendedFps\":30,\"usesBmwVerifiedChannel4\":true,\"allowOutboundIap2\":true,\"preferMdnsAirplay\":false,\"registerCarPlayMarkerUuid\":false,\"supportsIpv6\":false,\"fallbackPorts\":[7000],\"openEaSessions\":false,\"sendTransportIdentifier\":false,\"keepCallAudioProfile\":false,\"useScreenResourceLifecycle\":true,\"id9ScreenBootstrap\":false,\"nbtAudioFirst\":true},\n"
        + "  {\"id\":\"bmw_id9\",\"brandName\":\"宝马\",\"displayName\":\"宝马 iDrive 9 (IDC23)\",\"modelSubtitle\":\"IDC23 Android 车机 · 支持 mDNS 与 IPv6\",\"pairingHint\":\"在宝马 ID9 移动设备界面选择本手机启用 Apple CarPlay，连接时保持蓝牙与 Wi-Fi 开启\",\"verified\":false,\"btNames\":[\"IDC23\",\"BMW ID9\"],\"models\":[\"IDC23\",\"ID9\"],\"manufacturers\":[\"BMW\"],\"hevcPreferred\":true,\"supportsClusterAltScreen\":true,\"supportsDualManeuver\":true,\"supportsNavAudio101\":true,\"recommendedFps\":60,\"usesBmwVerifiedChannel4\":false,\"allowOutboundIap2\":true,\"preferMdnsAirplay\":true,\"registerCarPlayMarkerUuid\":true,\"supportsIpv6\":true,\"fallbackPorts\":[7000,7001,7100],\"openEaSessions\":false,\"sendTransportIdentifier\":false,\"keepCallAudioProfile\":false,\"useScreenResourceLifecycle\":true,\"id9ScreenBootstrap\":true,\"nbtAudioFirst\":false},\n"
        + "  {\"id\":\"audi_mib\",\"brandName\":\"奥迪\",\"displayName\":\"奥迪 MMI / MIB3\",\"modelSubtitle\":\"MIB3 / MIB2 · 自动 mDNS 发现动态端口\",\"pairingHint\":\"在奥迪 MMI「已连接设备 → 手机应用」配对本手机并开启无线 Apple CarPlay\",\"verified\":false,\"btNames\":[\"Audi\",\"MMI\",\"AUDI_\"],\"models\":[\"MIB3\",\"MIB2\",\"MIB\"],\"manufacturers\":[\"Audi\",\"Aptiv\"],\"hevcPreferred\":true,\"supportsClusterAltScreen\":true,\"supportsDualManeuver\":true,\"supportsNavAudio101\":true,\"recommendedFps\":60,\"usesBmwVerifiedChannel4\":false,\"allowOutboundIap2\":true,\"preferMdnsAirplay\":true,\"registerCarPlayMarkerUuid\":true,\"supportsIpv6\":true,\"fallbackPorts\":[7000,7001,7100,17000]},\n"
        + "  {\"id\":\"vw_porsche_mib\",\"brandName\":\"大众 / 保时捷\",\"displayName\":\"大众 MIB / 保时捷 PCM\",\"modelSubtitle\":\"Discover / PCM · 标准 SDP + mDNS 发现\",\"pairingHint\":\"在大众 App-Connect 或保时捷 PCM「设备管理器」配对本手机并启用无线 CarPlay\",\"verified\":false,\"btNames\":[\"VW\",\"Volkswagen\",\"Porsche\",\"PCM\",\"Skoda\",\"SEAT\"],\"models\":[\"PCM\",\"Discover\",\"VW4131\",\"VW4211\"],\"manufacturers\":[\"Porsche\",\"Volkswagen\",\"VW\"],\"hevcPreferred\":true,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":true,\"supportsNavAudio101\":true,\"recommendedFps\":60,\"usesBmwVerifiedChannel4\":false,\"allowOutboundIap2\":true,\"preferMdnsAirplay\":true,\"registerCarPlayMarkerUuid\":true,\"supportsIpv6\":true,\"fallbackPorts\":[7000,7001,7100,17000]},\n"
        + "  {\"id\":\"mercedes_mbux\",\"brandName\":\"奔驰\",\"displayName\":\"奔驰 MBUX (NTG6 / NTG7)\",\"modelSubtitle\":\"MBUX · 保留蓝牙链路 + mDNS 自动发现\",\"pairingHint\":\"在奔驰 MBUX「电话 → 连接新设备」搜索本手机并启用 Apple CarPlay，连接期间保持蓝牙在线\",\"verified\":false,\"btNames\":[\"MBUX\",\"MB Bluetooth\",\"Mercedes\",\"Benz\"],\"models\":[\"MBUX\",\"NTG7\",\"NTG6\"],\"manufacturers\":[\"Mercedes\",\"Daimler\"],\"hevcPreferred\":true,\"supportsClusterAltScreen\":true,\"supportsDualManeuver\":true,\"supportsNavAudio101\":true,\"recommendedFps\":60,\"usesBmwVerifiedChannel4\":false,\"allowOutboundIap2\":false,\"preferMdnsAirplay\":true,\"registerCarPlayMarkerUuid\":true,\"supportsIpv6\":true,\"fallbackPorts\":[7000,7001,7100]},\n"
        + "  {\"id\":\"gm_cadillac\",\"brandName\":\"凯迪拉克 / 通用\",\"displayName\":\"凯迪拉克 / 别克 / 雪佛兰 (GM)\",\"modelSubtitle\":\"Cinemo 车机 · 主动 SDP + mDNS 发现\",\"pairingHint\":\"在通用/凯迪拉克中控「手机 → 添加手机」配对本手机并在弹窗允许 Apple CarPlay\",\"verified\":false,\"btNames\":[\"Cadillac\",\"MyBuick\",\"Buick\",\"Chevrolet\",\"myChevrolet\",\"GMC\",\"GM \"],\"models\":[\"Cinemo\",\"Cadillac\",\"Buick\",\"Chevrolet\"],\"manufacturers\":[\"GM\",\"General Motors\",\"Cinemo\"],\"hevcPreferred\":true,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":true,\"supportsNavAudio101\":true,\"recommendedFps\":60,\"usesBmwVerifiedChannel4\":false,\"allowOutboundIap2\":true,\"preferMdnsAirplay\":true,\"registerCarPlayMarkerUuid\":true,\"supportsIpv6\":true,\"fallbackPorts\":[7000,7001,7100,17000]},\n"
        + "  {\"id\":\"toyota_entune\",\"brandName\":\"丰田 / 雷克萨斯\",\"displayName\":\"丰田 / 雷克萨斯 (航盛 / Entune)\",\"modelSubtitle\":\"T-Connect / 航盛车机 · 7000 优先 + mDNS 发现\",\"pairingHint\":\"在丰田/雷克萨斯中控「蓝牙与设备 → 搜索设备」配对本手机并开启 Apple CarPlay\",\"verified\":false,\"btNames\":[\"TOYOTA\",\"LEXUS\",\"CAR MULTIMEDIA\",\"Entune\"],\"models\":[\"Toyota\",\"Lexus\",\"Entune\",\"T-Connect\",\"Hangsheng\"],\"manufacturers\":[\"Toyota\",\"Lexus\",\"Denso\",\"Panasonic\",\"Hangsheng\"],\"hevcPreferred\":false,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":false,\"supportsNavAudio101\":false,\"recommendedFps\":30,\"usesBmwVerifiedChannel4\":false,\"allowOutboundIap2\":true,\"preferMdnsAirplay\":true,\"registerCarPlayMarkerUuid\":true,\"supportsIpv6\":false,\"fallbackPorts\":[7000,7001,7100]},\n"
        + "  {\"id\":\"honda_connect\",\"brandName\":\"本田\",\"displayName\":\"本田 Honda Connect / Alpine HFT1\",\"modelSubtitle\":\"HFT1 / Honda Connect · mDNS + 多端口回退\",\"pairingHint\":\"在本田车机「智能手机连接 → Apple CarPlay」添加本手机并确认无线连接\",\"verified\":false,\"btNames\":[\"HandsFreeLink\",\"Honda\",\"HFT1\",\"Acura\"],\"models\":[\"Honda\",\"Civic\",\"Accord\",\"HFT1\"],\"manufacturers\":[\"Honda\",\"Alpine\"],\"hevcPreferred\":false,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":false,\"supportsNavAudio101\":false,\"recommendedFps\":30,\"usesBmwVerifiedChannel4\":false,\"allowOutboundIap2\":true,\"preferMdnsAirplay\":true,\"registerCarPlayMarkerUuid\":true,\"supportsIpv6\":false,\"fallbackPorts\":[7000,7001,7100,17000]},\n"
        + "  {\"id\":\"lincoln_sync4\",\"brandName\":\"林肯 / 福特\",\"displayName\":\"林肯 / 福特 SYNC4\",\"modelSubtitle\":\"SYNC4 · 被动入站守候 + mDNS 发现\",\"pairingHint\":\"在福特/林肯 SYNC4「电话列表 → 添加电话」搜索本手机并确认启用 Apple CarPlay\",\"verified\":false,\"btNames\":[\"SYNC\",\"Lincoln\",\"Ford\"],\"models\":[\"SYNC4\",\"SYNC\"],\"manufacturers\":[\"Ford\",\"Lincoln\"],\"hevcPreferred\":true,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":true,\"supportsNavAudio101\":true,\"recommendedFps\":60,\"usesBmwVerifiedChannel4\":false,\"allowOutboundIap2\":false,\"preferMdnsAirplay\":true,\"registerCarPlayMarkerUuid\":true,\"supportsIpv6\":true,\"fallbackPorts\":[7000,7001,7100]},\n"
        + "  {\"id\":\"citroen_generic\",\"brandName\":\"雪铁龙 / 标致\",\"displayName\":\"雪铁龙 / 标致 (Stellantis / Marelli)\",\"modelSubtitle\":\"My Citroën / NAC · 标准无线 CarPlay\",\"pairingHint\":\"在车机蓝牙设备管理中搜索本手机，勾选电话与 Apple CarPlay 权限\",\"verified\":false,\"btNames\":[\"Citroen\",\"Citroën\",\"Peugeot\",\"DS \",\"NAC\"],\"models\":[\"Citroen\",\"Peugeot\",\"Marelli\"],\"manufacturers\":[\"Stellantis\",\"PSA\",\"Marelli\"],\"hevcPreferred\":false,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":false,\"supportsNavAudio101\":false,\"recommendedFps\":30,\"usesBmwVerifiedChannel4\":false,\"allowOutboundIap2\":true,\"preferMdnsAirplay\":true,\"registerCarPlayMarkerUuid\":true,\"supportsIpv6\":false,\"fallbackPorts\":[7000,7001,7100]},\n"
        + "  {\"id\":\"motorcycle_generic\",\"brandName\":\"摩托车\",\"displayName\":\"摩托车 CarPlay 仪表 / 车机\",\"modelSubtitle\":\"本田金翼 / 宝马摩托 / 通用摩托 CarPlay 屏\",\"pairingHint\":\"在摩托仪表蓝牙界面配对本手机并选择 CarPlay，连接后可熄灭手机屏防晒省电\",\"verified\":false,\"btNames\":[\"Gold Wing\",\"Motorrad\",\"Chigee\",\"CarPuride\",\"Moto\"],\"models\":[\"GoldWing\",\"Chigee\",\"CarPuride\"],\"manufacturers\":[\"Chigee\",\"CarPuride\"],\"hevcPreferred\":false,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":false,\"supportsNavAudio101\":false,\"recommendedFps\":30,\"usesBmwVerifiedChannel4\":false,\"allowOutboundIap2\":true,\"preferMdnsAirplay\":true,\"registerCarPlayMarkerUuid\":true,\"supportsIpv6\":false,\"fallbackPorts\":[7000,7001,7100,5000]},\n"
        + "  {\"id\":\"generic_carplay\",\"brandName\":\"通用车机\",\"displayName\":\"通用无线 CarPlay / 后装大屏 / 盒子\",\"modelSubtitle\":\"AutoKit / Carlinkit / 其他支持无线 CarPlay 的车机\",\"pairingHint\":\"点击「开启 CarPlay 广播」后，在车机或盒子蓝牙列表搜索本手机并连接，自动 mDNS 发现端口\",\"verified\":false,\"btNames\":[\"AutoKit\",\"Carlinkit\",\"CarPlay\",\"SmartBox\",\"CP-\"],\"models\":[],\"manufacturers\":[],\"hevcPreferred\":true,\"supportsClusterAltScreen\":false,\"supportsDualManeuver\":true,\"supportsNavAudio101\":false,\"recommendedFps\":60,\"usesBmwVerifiedChannel4\":false,\"allowOutboundIap2\":true,\"preferMdnsAirplay\":true,\"registerCarPlayMarkerUuid\":true,\"supportsIpv6\":true,\"fallbackPorts\":[7000,7001,7100,17000,5000]}\n"
        + "]";

    private static volatile List<HeadunitProfile> cachedProfiles;
    private static volatile boolean usingRemoteProfiles = false;

    private HeadunitProfileRegistry() {}

    public static List<HeadunitProfile> loadBuiltInProfiles() {
        List<HeadunitProfile> cur = cachedProfiles;
        if (cur == null) {
            cur = Collections.unmodifiableList(parseProfilesJson(BUILTIN_PROFILES_JSON));
            cachedProfiles = cur;
        }
        return cur;
    }

    public static boolean isUsingRemoteProfiles() {
        return usingRemoteProfiles;
    }

    public static void resetToBuiltInProfiles() {
        cachedProfiles = Collections.unmodifiableList(parseProfilesJson(BUILTIN_PROFILES_JSON));
        usingRemoteProfiles = false;
    }

    /**
     * Parses and merges a remote {@code profiles/headunits.json} catalog over built-in profiles.
     * Existing IDs are updated in place (while keeping {@code bmw_mgu} baseline safety intact),
     * and brand-new community profiles are inserted ahead of {@code generic_carplay}.
     * Returns the merged profile count, or {@code 0} if {@code remoteJson} is invalid/empty.
     */
    public static int applyRemoteProfilesJson(String remoteJson) {
        List<HeadunitProfile> remote = parseProfilesJson(remoteJson);
        if (remote.isEmpty()) {
            return 0;
        }
        List<HeadunitProfile> builtIn = parseProfilesJson(BUILTIN_PROFILES_JSON);
        java.util.LinkedHashMap<String, HeadunitProfile> merged = new java.util.LinkedHashMap<>();
        for (HeadunitProfile p : builtIn) {
            merged.put(p.id.toLowerCase(Locale.ROOT), p);
        }
        HeadunitProfile genericTail = merged.remove(PROFILE_GENERIC);
        for (HeadunitProfile rp : remote) {
            if (rp == null || rp.id == null || rp.id.trim().isEmpty()) continue;
            String key = rp.id.toLowerCase(Locale.ROOT);
            if (PROFILE_GENERIC.equals(key)) {
                genericTail = rp;
                continue;
            }
            if (PROFILE_BMW_MGU.equals(key)) {
                // Protect verified BMW baseline flags from accidental remote downgrade
                HeadunitProfile base = merged.get(PROFILE_BMW_MGU);
                if (base != null && !rp.usesBmwVerifiedChannel4) {
                    continue;
                }
            }
            merged.put(key, rp.connectionPolicy());
        }
        if (genericTail != null) {
            merged.put(PROFILE_GENERIC, genericTail);
        }
        List<HeadunitProfile> finalList = Collections.unmodifiableList(new ArrayList<>(merged.values()));
        cachedProfiles = finalList;
        usingRemoteProfiles = true;
        return finalList.size();
    }

    public static HeadunitProfile byId(String profileId) {
        if (profileId == null || profileId.trim().isEmpty()
                || PROFILE_AUTO.equalsIgnoreCase(profileId.trim())) {
            return null;
        }
        String target = profileId.trim().toLowerCase(Locale.ROOT);
        for (HeadunitProfile p : loadBuiltInProfiles()) {
            if (p.id.equalsIgnoreCase(target)) {
                return p;
            }
        }
        return null;
    }

    public static HeadunitProfile genericProfile() {
        HeadunitProfile g = byId(PROFILE_GENERIC);
        if (g != null) return g;
        return new HeadunitProfile(PROFILE_GENERIC, Collections.emptyList(), Collections.emptyList(),
            true, false, true, false, 60);
    }

    public static HeadunitProfile bmwBaselineProfile() {
        HeadunitProfile b = byId(PROFILE_BMW_MGU);
        return b != null ? b : genericProfile();
    }

    /**
     * Infers a built-in headunit profile from Bluetooth peer name and/or MAC address.
     * Preserves verified BMW {@code 62:36} fast-path matching first.
     */
    public static HeadunitProfile matchByBluetooth(String btName, String btAddress) {
        if (VerifiedChannel.matches(btAddress)) {
            return bmwBaselineProfile();
        }
        String normName = btName != null ? btName.trim().toLowerCase(Locale.ROOT) : "";
        if (normName.isEmpty()) {
            return null;
        }
        // Check more specific profiles (e.g. bmw_id9, bmw_nbt) before generic BMW/CarPlay keywords
        HeadunitProfile bmwFallback = null;
        for (HeadunitProfile p : loadBuiltInProfiles()) {
            if (PROFILE_GENERIC.equals(p.id)) continue;
            for (String kw : p.btNameKeywords) {
                String k = kw.toLowerCase(Locale.ROOT);
                if (!k.isEmpty() && normName.contains(k)) {
                    if (PROFILE_BMW_MGU.equals(p.id)) {
                        bmwFallback = p;
                    } else {
                        return p;
                    }
                }
            }
        }
        if (bmwFallback != null) {
            return bmwFallback;
        }
        HeadunitProfile gen = genericProfile();
        for (String kw : gen.btNameKeywords) {
            String k = kw.toLowerCase(Locale.ROOT);
            if (!k.isEmpty() && normName.contains(k)) {
                return gen;
            }
        }
        return null;
    }

    /**
     * Resolves the effective headunit profile given the user's preference ({@code "auto"} or explicit
     * profile ID) and the currently selected Bluetooth peer's name &amp; MAC address.
     */
    public static HeadunitProfile resolveForSelection(String selectedProfileId, String btName, String btAddress) {
        HeadunitProfile explicit = byId(selectedProfileId);
        if (explicit != null) {
            return explicit;
        }
        HeadunitProfile byBt = matchByBluetooth(btName, btAddress);
        if (byBt != null) {
            return byBt;
        }
        return genericProfile();
    }

    public static String displayLabelForPreference(String selectedProfileId, HeadunitProfile effectiveProfile) {
        HeadunitProfile eff = effectiveProfile != null ? effectiveProfile : genericProfile();
        if (selectedProfileId == null || selectedProfileId.trim().isEmpty()
                || PROFILE_AUTO.equalsIgnoreCase(selectedProfileId.trim())) {
            return "自动识别 · " + eff.brandName;
        }
        return eff.displayName;
    }

    /**
     * Derives an isolated HAP credential storage slot per vehicle while keeping {@code "default"}
     * for the verified BMW baseline and legacy single-vehicle sessions so existing paired keys
     * are never lost on upgrade.
     */
    public static String resolveHapPairingSlot(boolean loopbackOverride, String peerBtAddress, String profileId) {
        if (loopbackOverride) {
            return "loopback";
        }
        if (peerBtAddress == null || peerBtAddress.trim().isEmpty()
                || VerifiedChannel.matches(peerBtAddress)) {
            return "default";
        }
        StringBuilder hex = new StringBuilder(12);
        String trimmed = peerBtAddress.trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) {
                hex.append(c);
            }
        }
        if (hex.length() == 12) {
            return "car_" + hex;
        }
        return "default";
    }

    public static List<HeadunitProfile> parseProfilesJson(String json) {
        List<HeadunitProfile> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) {
            return out;
        }
        int idx = 0;
        while (idx < json.length()) {
            int open = json.indexOf('{', idx);
            if (open < 0) break;
            int close = findMatchingBrace(json, open);
            if (close < 0) break;
            String obj = json.substring(open, close + 1);
            String id = extractString(obj, "id", PROFILE_GENERIC);
            String brandName = extractString(obj, "brandName", "");
            String displayName = extractString(obj, "displayName", "");
            String modelSubtitle = extractString(obj, "modelSubtitle", "");
            String pairingHint = extractString(obj, "pairingHint", "");
            boolean verified = extractBoolean(obj, "verified", PROFILE_BMW_MGU.equals(id));
            List<String> btNames = extractStringArray(obj, "btNames");
            List<String> models = extractStringArray(obj, "models");
            List<String> mfrs = extractStringArray(obj, "manufacturers");
            boolean hevc = extractBoolean(obj, "hevcPreferred", false);
            boolean alt = extractBoolean(obj, "supportsClusterAltScreen", false);
            boolean dual = extractBoolean(obj, "supportsDualManeuver", false);
            boolean nav101 = extractBoolean(obj, "supportsNavAudio101", false);
            int fps = extractInt(obj, "recommendedFps", 30);
            boolean ch4 = extractBoolean(obj, "usesBmwVerifiedChannel4",
                PROFILE_BMW_MGU.equals(id) || "bmw_nbt".equals(id));
            boolean outboundIap2 = extractBoolean(obj, "allowOutboundIap2", true);
            boolean preferMdns = extractBoolean(obj, "preferMdnsAirplay", !PROFILE_BMW_MGU.equals(id));
            boolean markerUuid = extractBoolean(obj, "registerCarPlayMarkerUuid", !PROFILE_BMW_MGU.equals(id));
            boolean ipv6 = extractBoolean(obj, "supportsIpv6", true);
            List<Integer> fallbackPorts = extractIntArray(obj, "fallbackPorts");
            boolean openEa = extractBoolean(obj, "openEaSessions",
                PROFILE_BMW_MGU.equals(id) || "audi_mib".equals(id) || PROFILE_GENERIC.equals(id));
            boolean txId = extractBoolean(obj, "sendTransportIdentifier",
                !PROFILE_BMW_ID9.equals(id) && !PROFILE_BMW_NBT.equals(id));
            boolean keepCall = extractBoolean(obj, "keepCallAudioProfile", false);
            boolean screenLife = extractBoolean(obj, "useScreenResourceLifecycle",
                PROFILE_BMW_MGU.equals(id) || PROFILE_BMW_ID9.equals(id)
                    || PROFILE_BMW_NBT.equals(id) || "mercedes_mbux".equals(id));
            boolean id9Boot = extractBoolean(obj, "id9ScreenBootstrap", PROFILE_BMW_ID9.equals(id));
            boolean nbtFirst = extractBoolean(obj, "nbtAudioFirst", PROFILE_BMW_NBT.equals(id));
            out.add(new HeadunitProfile(
                id, brandName, displayName, modelSubtitle, pairingHint, verified,
                btNames, models, mfrs, hevc, alt, dual, nav101, fps,
                ch4, outboundIap2, preferMdns, markerUuid, ipv6, fallbackPorts,
                openEa, txId, keepCall, screenLife, id9Boot, nbtFirst).connectionPolicy());
            idx = close + 1;
        }
        return out;
    }

    public static HeadunitProfile match(String model, String manufacturer, String sourceVersion) {
        List<HeadunitProfile> profiles = loadBuiltInProfiles();
        String normModel = model != null ? model.trim().toLowerCase(Locale.ROOT) : "";
        String normMfr = manufacturer != null ? manufacturer.trim().toLowerCase(Locale.ROOT) : "";
        String normSrc = sourceVersion != null ? sourceVersion.trim().toLowerCase(Locale.ROOT) : "";

        HeadunitProfile generic = null;
        for (HeadunitProfile p : profiles) {
            if (PROFILE_GENERIC.equals(p.id)) {
                generic = p;
                continue;
            }
            for (String mk : p.modelKeywords) {
                String k = mk.toLowerCase(Locale.ROOT);
                if ((!normModel.isEmpty() && normModel.contains(k))
                        || (!normSrc.isEmpty() && normSrc.contains(k))) {
                    return p;
                }
            }
        }
        for (HeadunitProfile p : profiles) {
            if (PROFILE_GENERIC.equals(p.id)) continue;
            for (String mfrK : p.manufacturerKeywords) {
                String k = mfrK.toLowerCase(Locale.ROOT);
                if (!normMfr.isEmpty() && normMfr.contains(k)) {
                    return p;
                }
            }
        }
        return generic != null
            ? generic
            : new HeadunitProfile(PROFILE_GENERIC, Collections.emptyList(), Collections.emptyList(),
                true, false, true, false, 60);
    }

    public static CapabilityAssessment assess(
            HeadunitProfile profile,
            boolean phoneHasHevc,
            boolean infoType102,
            boolean infoType101,
            boolean infoAltDisplay) {
        HeadunitProfile eff = profile != null
            ? profile
            : match(null, null, null);
        String codec = (eff.hevcPreferred && phoneHasHevc) ? "hevc" : "h264";
        boolean altReady = eff.supportsClusterAltScreen && infoAltDisplay;
        boolean navReady = eff.supportsNavAudio101 && infoType101;
        return new CapabilityAssessment(
            eff.id, codec, eff.recommendedFps, infoType102, navReady, altReady, eff.supportsDualManeuver);
    }

    /** Returns true when {@code /info} identifies a BMW IDC23 (iDrive 9) head unit. */
    public static boolean isIdc23BmwModel(String model, String manufacturer) {
        if (model == null) return false;
        String trimmedModel = model.trim();
        if (!trimmedModel.startsWith("IDC23-") || !trimmedModel.contains("-BMW-")) {
            return false;
        }
        return manufacturer == null || manufacturer.trim().isEmpty()
            || manufacturer.trim().equalsIgnoreCase("BMW");
    }

    /** Model-level quirk: suppress {@code disableBluetooth} on IDC23-U12-BMW-26-11. */
    public static boolean shouldSuppressDisableBluetoothForModel(String profileId, String headunitModel) {
        String m = headunitModel != null ? headunitModel.trim() : "";
        return "IDC23-U12-BMW-26-11".equals(m);
    }

    /** Model-level quirk: use pre-RECORD screen bootstrap on IDC23 except 26-11. */
    public static boolean shouldUsePreRecordScreenBootstrap(HeadunitProfile profile, String headunitModel) {
        return profile != null
            && profile.id9ScreenBootstrap
            && !shouldSuppressDisableBluetoothForModel(profile.id, headunitModel);
    }

    /** Model-level quirk: IDC23-G68-BMW-25-07 ignores type=103 SETUP and must use type=102 AAC-LC. */
    public static boolean shouldPreferType102OverType103(String headunitModel) {
        String m = headunitModel != null ? headunitModel.trim() : "";
        return "IDC23-G68-BMW-25-07".equals(m);
    }

    private static int findMatchingBrace(String s, int openIdx) {
        int depth = 0;
        boolean inStr = false;
        for (int i = openIdx; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' && (i == 0 || s.charAt(i - 1) != '\\')) {
                inStr = !inStr;
            } else if (!inStr) {
                if (c == '{') depth++;
                else if (c == '}') {
                    depth--;
                    if (depth == 0) return i;
                }
            }
        }
        return -1;
    }

    private static String extractString(String obj, String key, String fallback) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"");
        Matcher m = p.matcher(obj);
        return m.find() ? m.group(1) : fallback;
    }

    private static boolean extractBoolean(String obj, String key, boolean fallback) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)");
        Matcher m = p.matcher(obj);
        return m.find() ? "true".equals(m.group(1)) : fallback;
    }

    private static int extractInt(String obj, String key, int fallback) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(\\d+)");
        Matcher m = p.matcher(obj);
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) {}
        }
        return fallback;
    }

    private static List<String> extractStringArray(String obj, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[([^\\]]*)\\]");
        Matcher m = p.matcher(obj);
        if (!m.find()) return Collections.emptyList();
        String inner = m.group(1).trim();
        if (inner.isEmpty()) return Collections.emptyList();
        List<String> list = new ArrayList<>();
        Matcher itemM = Pattern.compile("\"([^\"]+)\"").matcher(inner);
        while (itemM.find()) {
            list.add(itemM.group(1));
        }
        return list;
    }

    private static List<Integer> extractIntArray(String obj, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\\[([^\\]]*)\\]");
        Matcher m = p.matcher(obj);
        if (!m.find()) return Collections.emptyList();
        String inner = m.group(1).trim();
        if (inner.isEmpty()) return Collections.emptyList();
        List<Integer> list = new ArrayList<>();
        Matcher itemM = Pattern.compile("(\\d+)").matcher(inner);
        while (itemM.find()) {
            try {
                list.add(Integer.parseInt(itemM.group(1)));
            } catch (NumberFormatException ignored) {}
        }
        return list;
    }
}
