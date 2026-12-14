// Copyright (C) 2026 yuangr / CarBridge Contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package dev.carbridge.probe.domain;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Java bounded DNS-SD / mDNS (224.0.0.251:5353) advertiser and query responder
 * for _carplay-ctrl._tcp and _iap2._tcp on the active Wi-Fi subnet.
 */
public final class MdnsCarPlayResponder implements AutoCloseable {
    public static final String MDNS_GROUP = "224.0.0.251";
    public static final int MDNS_PORT = 5353;
    public static final int MAX_DNS_PACKET_BYTES = 1500;
    private static final int MAX_QUESTIONS = 16;
    private static final int MAX_ANSWERS = 12;
    private static final int MAX_TOTAL_RRS = 32;
    private static final int MAX_POINTER_JUMPS = 16;
    private static final int MAX_PEER_PACKET_LOGS = 20;
    public static final int MAX_SELF_PROBE_LOGS = 4;
    public static final int MAX_SELF_ANNOUNCE_LOGS = 12;

    public static final class ParsedDns {
        public final boolean isResponse;
        public final List<String> questions;
        public final boolean matchesCarPlayQuery;
        public final int anCount;
        public final int arCount;
        public final List<String> answers;

        ParsedDns(boolean isResponse, List<String> questions, boolean matchesCarPlayQuery) {
            this(isResponse, questions, matchesCarPlayQuery, 0, 0, Collections.emptyList());
        }

        ParsedDns(
                boolean isResponse,
                List<String> questions,
                boolean matchesCarPlayQuery,
                int anCount,
                int arCount,
                List<String> answers) {
            this.isResponse = isResponse;
            this.questions = questions;
            this.matchesCarPlayQuery = matchesCarPlayQuery;
            this.anCount = anCount;
            this.arCount = arCount;
            this.answers = answers != null ? answers : Collections.emptyList();
        }
    }

    private final String localIp;
    private final int servicePort;
    private final String deviceId;
    private final String clientUuid;
    private final String instanceName;
    private final String hostLabel;
    private final boolean observeOnly;
    private final ProbeSession.Log log;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private MulticastSocket socket;
    private InetAddress localAddr;
    private InetAddress groupAddr;
    private Set<String> selfAddressKeys = Collections.emptySet();
    private Thread rxThread;
    private byte[] cachedAnnouncement;

    public MdnsCarPlayResponder(String localIp, int servicePort, String deviceId, String clientUuid, ProbeSession.Log log) {
        this(localIp, servicePort, deviceId, clientUuid, false, log);
    }

    public MdnsCarPlayResponder(
            String localIp,
            int servicePort,
            String deviceId,
            String clientUuid,
            boolean observeOnly,
            ProbeSession.Log log) {
        this.localIp = localIp;
        this.servicePort = servicePort;
        this.deviceId = (deviceId != null && !deviceId.trim().isEmpty()) ? deviceId.trim() : RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID;
        this.clientUuid = (clientUuid != null && !clientUuid.trim().isEmpty())
            ? clientUuid.trim() : PairingProbe.DEFAULT_PERSISTENT_PAIRING_ID;
        this.instanceName = "iPhone";
        this.hostLabel = "iPhone";
        this.observeOnly = observeOnly;
        this.log = log != null ? log : (stage, detail) -> {};
    }

    public void start() {
        if (closed.get() || socket != null || servicePort <= 0 || servicePort > 65535) {
            return;
        }
        localAddr = RtspRunState.parseNonLoopbackIpv4(localIp);
        if (localAddr == null) {
            return;
        }
        try {
            selfAddressKeys = collectLocalInterfaceAddressKeys();
            byte[] linkLocalIpv6 = findLinkLocalIpv6Bytes(localAddr);
            if (!observeOnly) {
                cachedAnnouncement = buildAnnouncementPacket(
                    instanceName, hostLabel, localAddr.getHostAddress(), linkLocalIpv6, servicePort, deviceId, clientUuid);
            }
            groupAddr = InetAddress.getByName(MDNS_GROUP);
            MulticastSocket ms = createBoundMulticastSocket(localAddr);
            if (ms == null) {
                return;
            }
            socket = ms;
            rxThread = new Thread(this::runReceiveLoop, "CarPlay-mDNS-Responder");
            rxThread.setDaemon(true);
            rxThread.start();
            if (!observeOnly) {
                announceNow();
            }
            log.event("MDNS_RESPONDER_STARTED", "localIp=" + localAddr.getHostAddress()
                + " ipv6=" + (linkLocalIpv6 != null) + " port=" + servicePort
                + " boundPort=" + ms.getLocalPort() + " observeOnly=" + observeOnly);
        } catch (Throwable t) {
            log.event("MDNS_RESPONDER_WARN", "exception=" + t.getClass().getSimpleName());
            close();
        }
    }

    private MulticastSocket createBoundMulticastSocket(InetAddress bindAddr) {
        MulticastSocket ms = null;
        try {
            ms = new MulticastSocket(null);
            ms.setReuseAddress(true);
            ms.bind(new InetSocketAddress(MDNS_PORT));
        } catch (IOException portBusy) {
            if (ms != null) {
                try { ms.close(); } catch (Exception ignored) {}
            }
            try {
                ms = new MulticastSocket();
                ms.setReuseAddress(true);
            } catch (IOException e) {
                log.event("MDNS_RESPONDER_WARN", "exception=" + e.getClass().getSimpleName());
                return null;
            }
        }
        try {
            ms.setTimeToLive(255);
            ms.setSoTimeout(1000);
            NetworkInterface nif = NetworkInterface.getByInetAddress(bindAddr);
            if (nif != null) {
                ms.setNetworkInterface(nif);
                ms.joinGroup(new InetSocketAddress(groupAddr, MDNS_PORT), nif);
            } else {
                ms.setInterface(bindAddr);
                ms.joinGroup(groupAddr);
            }
        } catch (IOException e) {
            log.event("MDNS_RESPONDER_WARN", "join_exception=" + e.getClass().getSimpleName());
        }
        return ms;
    }

    public void announceNow() {
        MulticastSocket ms = socket;
        byte[] pkt = cachedAnnouncement;
        if (observeOnly || closed.get() || ms == null || ms.isClosed() || pkt == null || groupAddr == null) {
            return;
        }
        try {
            ms.send(new DatagramPacket(pkt, pkt.length, groupAddr, MDNS_PORT));
            log.event("MDNS_ANNOUNCE_SENT", "port=" + servicePort + " len=" + pkt.length);
        } catch (IOException e) {
            log.event("MDNS_ANNOUNCE_WARN", "exception=" + e.getClass().getSimpleName());
        }
    }

    private void runReceiveLoop() {
        byte[] buf = new byte[MAX_DNS_PACKET_BYTES];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        int peerLogs = 0;
        int selfProbeLogs = 0;
        int selfAnnounceLogs = 0;
        String ipLiteral = localAddr != null ? localAddr.getHostAddress() : null;
        while (!closed.get() && socket != null && !socket.isClosed()) {
            try {
                pkt.setLength(buf.length);
                socket.receive(pkt);
                InetAddress fromAddr = pkt.getAddress();
                int len = pkt.getLength();
                if (isSelfAddress(fromAddr, localAddr, selfAddressKeys)) {
                    ParsedDns selfParsed = parseDnsPacket(buf, len, hostLabel);
                    if (selfParsed != null
                            && shouldLogSelfPacket(selfParsed.isResponse, selfProbeLogs, selfAnnounceLogs)
                            && isCarPlayRelevantPacket(selfParsed, hostLabel, ipLiteral)) {
                        if (selfParsed.isResponse) {
                            selfAnnounceLogs++;
                        } else {
                            selfProbeLogs++;
                        }
                        log.event("MDNS_SELF_PACKET", "from=" + fromAddr.getHostAddress()
                            + " qr=" + (selfParsed.isResponse ? "1" : "0")
                            + " q=" + selfParsed.questions
                            + " an=" + selfParsed.anCount
                            + " ar=" + selfParsed.arCount
                            + " rr=" + selfParsed.answers);
                    }
                    continue;
                }
                ParsedDns parsed = parseDnsPacket(buf, len, hostLabel);
                if (parsed == null) {
                    continue;
                }
                if (peerLogs < MAX_PEER_PACKET_LOGS
                        && (!parsed.questions.isEmpty() || !parsed.answers.isEmpty() || !parsed.isResponse)) {
                    peerLogs++;
                    log.event("MDNS_PEER_PACKET", "from=" + fromAddr.getHostAddress()
                        + " qr=" + (parsed.isResponse ? "1" : "0")
                        + " questions=" + parsed.questions
                        + " an=" + parsed.anCount
                        + " ar=" + parsed.arCount
                        + (parsed.answers.isEmpty() ? "" : " rr=" + parsed.answers));
                }
                if (!observeOnly && parsed.matchesCarPlayQuery && cachedAnnouncement != null) {
                    socket.send(new DatagramPacket(cachedAnnouncement, cachedAnnouncement.length, groupAddr, MDNS_PORT));
                    if (pkt.getPort() > 0 && pkt.getPort() != MDNS_PORT) {
                        socket.send(new DatagramPacket(cachedAnnouncement, cachedAnnouncement.length, fromAddr, pkt.getPort()));
                    }
                    log.event("MDNS_QUERY_ANSWERED", "to=" + fromAddr.getHostAddress() + ":" + pkt.getPort() + " port=" + servicePort);
                }
            } catch (SocketTimeoutException idle) {
                // Periodic check
            } catch (IOException e) {
                if (!closed.get() && socket != null && !socket.isClosed()) {
                    log.event("MDNS_RX_WARN", "exception=" + e.getClass().getSimpleName());
                }
                break;
            }
        }
    }

    public static boolean isSelfAddress(InetAddress addr, InetAddress primaryIpv4) {
        return isSelfAddress(addr, primaryIpv4, null);
    }

    private static boolean isSelfAddress(InetAddress addr, InetAddress primaryIpv4, Set<String> cachedKeys) {
        if (addr == null || addr.isLoopbackAddress() || addr.isAnyLocalAddress()) {
            return true;
        }
        if (primaryIpv4 != null && primaryIpv4.equals(addr)) {
            return true;
        }
        String key = normalizeAddressKey(addr);
        if (cachedKeys != null && key != null && cachedKeys.contains(key)) {
            return true;
        }
        try {
            if (NetworkInterface.getByInetAddress(addr) != null) {
                return true;
            }
        } catch (Throwable ignored) {}
        try {
            InetAddress unscoped = InetAddress.getByAddress(addr.getAddress());
            if (NetworkInterface.getByInetAddress(unscoped) != null) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static String normalizeAddressKey(InetAddress addr) {
        if (addr == null) {
            return null;
        }
        String host = addr.getHostAddress();
        if (host == null) {
            return null;
        }
        int pct = host.indexOf('%');
        if (pct >= 0) {
            host = host.substring(0, pct);
        }
        return host.toLowerCase(Locale.ROOT);
    }

    private static Set<String> collectLocalInterfaceAddressKeys() {
        Set<String> keys = new HashSet<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    String k = normalizeAddressKey(addrs.nextElement());
                    if (k != null) {
                        keys.add(k);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return Collections.unmodifiableSet(keys);
    }

    private static byte[] findLinkLocalIpv6Bytes(InetAddress primaryIpv4) {
        if (primaryIpv4 == null) {
            return null;
        }
        try {
            NetworkInterface nif = NetworkInterface.getByInetAddress(primaryIpv4);
            if (nif == null) {
                return null;
            }
            Enumeration<InetAddress> addrs = nif.getInetAddresses();
            while (addrs.hasMoreElements()) {
                InetAddress addr = addrs.nextElement();
                if (addr instanceof Inet6Address && addr.isLinkLocalAddress()) {
                    byte[] raw = addr.getAddress();
                    if (raw != null && raw.length == 16) {
                        return raw;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static byte[] buildAnnouncementPacket(
            String instanceName,
            String hostLabel,
            String ipv4Literal,
            int port,
            String deviceId,
            String clientUuid) {
        return buildAnnouncementPacket(instanceName, hostLabel, ipv4Literal, null, port, deviceId, clientUuid);
    }

    public static byte[] buildAnnouncementPacket(
            String instanceName,
            String hostLabel,
            String ipv4Literal,
            byte[] ipv6Bytes,
            int port,
            String deviceId,
            String clientUuid) {
        InetAddress ip = RtspRunState.parseLiteralIpv4(ipv4Literal);
        if (ip == null) {
            throw new IllegalArgumentException("valid literal IPv4 required");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port out of range");
        }
        boolean hasIpv6 = ipv6Bytes != null && ipv6Bytes.length == 16;
        String inst = (instanceName != null && !instanceName.trim().isEmpty()) ? instanceName.trim() : "iPhone";
        String host = (hostLabel != null && !hostLabel.trim().isEmpty()) ? hostLabel.trim() : "iPhone";
        String devId = (deviceId != null && !deviceId.trim().isEmpty()) ? deviceId.trim() : RtspRunState.DEFAULT_CONTROLLER_DEVICE_ID;
        String uuid = (clientUuid != null && !clientUuid.trim().isEmpty()) ? clientUuid.trim() : PairingProbe.DEFAULT_PERSISTENT_PAIRING_ID;

        String hostFqdn = host + ".local.";
        String carplayPtrTarget = inst + "._carplay-ctrl._tcp.local.";
        String iap2PtrTarget = inst + "._iap2._tcp.local.";
        byte[] txtRdata = encodeTxtRecords("txtvers=1", "id=" + devId, "deviceid=" + devId, "uuid=" + uuid, "srcvers=566.25.21");

        ByteArrayOutputStream out = new ByteArrayOutputStream(832);
        // Header: ID=0, Flags=0x8400 (QR=1, AA=1), QD=0, AN=9 (or 10 with AAAA), NS=0, AR=0
        writeU16(out, 0);
        writeU16(out, 0x8400);
        writeU16(out, 0);
        writeU16(out, hasIpv6 ? 10 : 9);
        writeU16(out, 0);
        writeU16(out, 0);

        writePtrRecord(out, "_services._dns-sd._udp.local.", 0x0001, 4500, "_carplay-ctrl._tcp.local.");
        writePtrRecord(out, "_services._dns-sd._udp.local.", 0x0001, 4500, "_iap2._tcp.local.");
        writePtrRecord(out, "_carplay-ctrl._tcp.local.", 0x0001, 4500, carplayPtrTarget);
        writePtrRecord(out, "_iap2._tcp.local.", 0x0001, 4500, iap2PtrTarget);
        writeSrvRecord(out, carplayPtrTarget, 0x8001, 120, port, hostFqdn);
        writeRawRecord(out, carplayPtrTarget, 16, 0x8001, 4500, txtRdata);
        writeSrvRecord(out, iap2PtrTarget, 0x8001, 120, port, hostFqdn);
        writeRawRecord(out, iap2PtrTarget, 16, 0x8001, 4500, txtRdata);
        writeRawRecord(out, hostFqdn, 1, 0x8001, 120, ip.getAddress());
        if (hasIpv6) {
            writeRawRecord(out, hostFqdn, 28, 0x8001, 120, ipv6Bytes);
        }
        return out.toByteArray();
    }

    public static ParsedDns parseDnsPacket(byte[] buf, int len, String hostLabel) {
        if (buf == null || len < 12 || len > MAX_DNS_PACKET_BYTES || len > buf.length) {
            return null;
        }
        boolean isResponse = (buf[2] & 0x80) != 0;
        int qdCount = ((buf[4] & 0xFF) << 8) | (buf[5] & 0xFF);
        int anCount = ((buf[6] & 0xFF) << 8) | (buf[7] & 0xFF);
        int nsCount = ((buf[8] & 0xFF) << 8) | (buf[9] & 0xFF);
        int arCount = ((buf[10] & 0xFF) << 8) | (buf[11] & 0xFF);
        int toRead = Math.min(qdCount, MAX_QUESTIONS);
        List<String> questions = new ArrayList<>();
        List<String> answers = new ArrayList<>();
        int pos = 12;
        boolean matches = false;
        String baseLabel = ((hostLabel != null && !hostLabel.trim().isEmpty()) ? hostLabel.trim() : "iPhone")
            .toLowerCase(Locale.ROOT);
        String targetHostPrefix = baseLabel + ".local";
        String carplayInstanceTarget = baseLabel + "._carplay-ctrl._tcp.local";
        String iap2InstanceTarget = baseLabel + "._iap2._tcp.local";

        for (int i = 0; i < toRead && pos < len; i++) {
            StringBuilder qname = new StringBuilder();
            int nextPos = readQName(buf, len, pos, qname);
            if (nextPos < 0 || nextPos + 4 > len) {
                return null;
            }
            int qtype = ((buf[nextPos] & 0xFF) << 8) | (buf[nextPos + 1] & 0xFF);
            String lower = qname.toString().toLowerCase(Locale.ROOT);
            questions.add(lower);
            if (!isResponse && (lower.equals("_carplay-ctrl._tcp.local")
                    || lower.equals("_iap2._tcp.local")
                    || lower.equals("_services._dns-sd._udp.local")
                    || lower.equals(targetHostPrefix)
                    || ((lower.equals(carplayInstanceTarget)
                        || lower.equals(iap2InstanceTarget)) && !(nsCount > 0 && qtype == 255)))) {
                matches = true;
            }
            pos = nextPos + 4; // QTYPE (2) + QCLASS (2)
        }
        if (qdCount <= MAX_QUESTIONS) {
            int totalRrs = Math.min(anCount + nsCount + arCount, MAX_TOTAL_RRS);
            for (int r = 0; r < totalRrs && pos < len; r++) {
                StringBuilder owner = new StringBuilder();
                int nextPos = readQName(buf, len, pos, owner);
                if (nextPos < 0 || nextPos + 10 > len) {
                    break;
                }
                int rtype = ((buf[nextPos] & 0xFF) << 8) | (buf[nextPos + 1] & 0xFF);
                int rdlen = ((buf[nextPos + 8] & 0xFF) << 8) | (buf[nextPos + 9] & 0xFF);
                int rdataStart = nextPos + 10;
                if (rdataStart + rdlen > len) {
                    break;
                }
                if (answers.size() < MAX_ANSWERS) {
                    String ownerLower = owner.toString().toLowerCase(Locale.ROOT);
                    if (rtype == 12) {
                        StringBuilder target = new StringBuilder();
                        int tEnd = readQName(buf, len, rdataStart, target);
                        if (tEnd > rdataStart && tEnd <= rdataStart + rdlen) {
                            answers.add("PTR:" + ownerLower + "->" + target.toString().toLowerCase(Locale.ROOT));
                        }
                    } else if (rtype == 33 && rdlen >= 7) {
                        int srvPort = ((buf[rdataStart + 4] & 0xFF) << 8) | (buf[rdataStart + 5] & 0xFF);
                        StringBuilder target = new StringBuilder();
                        int tEnd = readQName(buf, len, rdataStart + 6, target);
                        if (tEnd > rdataStart + 6 && tEnd <= rdataStart + rdlen) {
                            answers.add("SRV:" + ownerLower + "->" + target.toString().toLowerCase(Locale.ROOT) + ":" + srvPort);
                        }
                    } else if (rtype == 1 && rdlen == 4) {
                        String ipStr = (buf[rdataStart] & 0xFF) + "." + (buf[rdataStart + 1] & 0xFF)
                            + "." + (buf[rdataStart + 2] & 0xFF) + "." + (buf[rdataStart + 3] & 0xFF);
                        answers.add("A:" + ownerLower + "->" + ipStr);
                    } else if (rtype == 28 && rdlen == 16) {
                        answers.add("AAAA:" + ownerLower + "->v6");
                    } else if (rtype == 16) {
                        answers.add("TXT:" + ownerLower + "->[" + summarizeSanitizedTxt(buf, rdataStart, rdlen) + "]");
                    }
                }
                pos = rdataStart + rdlen;
            }
        }
        return new ParsedDns(isResponse, questions, matches, anCount, arCount, answers);
    }

    /** Bounds self-originated probe (qr=0) and announcement (qr=1) logs separately so probes cannot starve announcements. */
    public static boolean shouldLogSelfPacket(boolean isResponse, int selfProbeLogs, int selfAnnounceLogs) {
        return isResponse ? (selfAnnounceLogs < MAX_SELF_ANNOUNCE_LOGS) : (selfProbeLogs < MAX_SELF_PROBE_LOGS);
    }

    /** Returns whether a parsed mDNS packet references CarPlay, iAP2, AirPlay, or the controller host label. */
    public static boolean isCarPlayRelevantPacket(ParsedDns parsed, String hostLabel) {
        return isCarPlayRelevantPacket(parsed, hostLabel, null);
    }

    /** Returns whether a parsed mDNS packet references CarPlay/iAP2/AirPlay, controller host label, or local IPv4 A record. */
    public static boolean isCarPlayRelevantPacket(ParsedDns parsed, String hostLabel, String localIpv4) {
        if (parsed == null) {
            return false;
        }
        String baseLabel = ((hostLabel != null && !hostLabel.trim().isEmpty()) ? hostLabel.trim() : "iPhone")
            .toLowerCase(Locale.ROOT);
        String hostPrefix = baseLabel + ".";
        for (String q : parsed.questions) {
            String lower = q.toLowerCase(Locale.ROOT);
            if (lower.contains("_carplay-ctrl") || lower.contains("_iap2") || lower.contains("_airplay")
                    || lower.contains(hostPrefix)) {
                return true;
            }
        }
        String ipSuffix = (parsed.isResponse && localIpv4 != null && !localIpv4.isEmpty()) ? ("->" + localIpv4) : null;
        for (String a : parsed.answers) {
            String lower = a.toLowerCase(Locale.ROOT);
            if (lower.contains("_carplay-ctrl") || lower.contains("_iap2") || lower.contains("_airplay")
                    || lower.contains(hostPrefix)
                    || (ipSuffix != null && a.startsWith("A:") && a.endsWith(ipSuffix))) {
                return true;
            }
        }
        return false;
    }

    /** Summarizes TXT RDATA while masking device identifiers and redacting UUIDs/secrets. */
    private static String summarizeSanitizedTxt(byte[] buf, int offset, int rdlen) {
        StringBuilder sb = new StringBuilder();
        int p = offset;
        int end = offset + rdlen;
        while (p < end) {
            int itemLen = buf[p++] & 0xFF;
            if (itemLen == 0 || p + itemLen > end) {
                break;
            }
            String entry = new String(buf, p, itemLen, StandardCharsets.UTF_8);
            p += itemLen;
            if (sb.length() > 0) {
                sb.append(',');
            }
            int eq = entry.indexOf('=');
            if (eq > 0) {
                String key = entry.substring(0, eq).toLowerCase(Locale.ROOT);
                String val = entry.substring(eq + 1);
                if ("id".equals(key) || "deviceid".equals(key) || "mac".equals(key) || "btmac".equals(key)) {
                    sb.append(key).append('=').append(InfoDescriptorParser.maskDeviceId(val));
                } else if (("txtvers".equals(key) || "srcvers".equals(key)) && val.length() <= 24) {
                    sb.append(key).append('=').append(val);
                } else {
                    sb.append(key).append("=len:").append(val.length());
                }
            } else {
                sb.append("flag:len:").append(entry.length());
            }
        }
        return sb.toString();
    }

    /**
     * Reads a DNS name enforcing strictly backward compression jumps and hop/length caps
     * so cyclic or malformed compression pointers never loop.
     */
    private static int readQName(byte[] buf, int len, int startOffset, StringBuilder out) {
        int pos = startOffset;
        int endPos = -1;
        int jumps = 0;
        int jumpCeiling = startOffset;
        while (pos < len) {
            int labelLen = buf[pos] & 0xFF;
            if (labelLen == 0) {
                return endPos >= 0 ? endPos : (pos + 1);
            }
            if ((labelLen & 0xC0) == 0xC0) {
                if (pos + 1 >= len || ++jumps > MAX_POINTER_JUMPS) {
                    return -1;
                }
                int ptr = ((labelLen & 0x3F) << 8) | (buf[pos + 1] & 0xFF);
                if (ptr < 12 || ptr >= pos || ptr >= jumpCeiling) {
                    return -1;
                }
                if (endPos < 0) {
                    endPos = pos + 2;
                }
                jumpCeiling = ptr;
                pos = ptr;
                continue;
            }
            if ((labelLen & 0xC0) != 0) {
                return -1;
            }
            if (pos + 1 + labelLen > len) {
                return -1;
            }
            if (out.length() > 0) {
                out.append('.');
            }
            if (out.length() + labelLen > 253) {
                return -1;
            }
            out.append(new String(buf, pos + 1, labelLen, StandardCharsets.US_ASCII));
            pos += 1 + labelLen;
        }
        return -1;
    }

    private static void writePtrRecord(ByteArrayOutputStream out, String name, int dnsClass, int ttl, String target) {
        byte[] rdata = encodeName(target);
        writeRawRecord(out, name, 12, dnsClass, ttl, rdata);
    }

    private static void writeSrvRecord(ByteArrayOutputStream out, String name, int dnsClass, int ttl, int port, String target) {
        ByteArrayOutputStream rdata = new ByteArrayOutputStream(64);
        writeU16(rdata, 0);
        writeU16(rdata, 0);
        writeU16(rdata, port);
        byte[] encodedTarget = encodeName(target);
        rdata.write(encodedTarget, 0, encodedTarget.length);
        writeRawRecord(out, name, 33, dnsClass, ttl, rdata.toByteArray());
    }

    private static void writeRawRecord(ByteArrayOutputStream out, String name, int type, int dnsClass, int ttl, byte[] rdata) {
        byte[] owner = encodeName(name);
        out.write(owner, 0, owner.length);
        writeU16(out, type);
        writeU16(out, dnsClass);
        writeU32(out, ttl);
        writeU16(out, rdata.length);
        out.write(rdata, 0, rdata.length);
    }

    private static byte[] encodeName(String domain) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        String trimmed = domain.endsWith(".") ? domain.substring(0, domain.length() - 1) : domain;
        if (!trimmed.isEmpty()) {
            for (String label : trimmed.split("\\.")) {
                byte[] b = label.getBytes(StandardCharsets.UTF_8);
                if (b.length > 63) {
                    throw new IllegalArgumentException("DNS label exceeds 63 bytes");
                }
                out.write(b.length);
                out.write(b, 0, b.length);
            }
        }
        out.write(0);
        return out.toByteArray();
    }

    private static byte[] encodeTxtRecords(String... entries) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(128);
        for (String e : entries) {
            byte[] b = e.getBytes(StandardCharsets.UTF_8);
            if (b.length > 255) {
                throw new IllegalArgumentException("TXT attribute exceeds 255 bytes");
            }
            out.write(b.length);
            out.write(b, 0, b.length);
        }
        return out.toByteArray();
    }

    private static void writeU16(ByteArrayOutputStream out, int v) {
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream out, int v) {
        out.write((v >> 24) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    public boolean isObserveOnly() {
        return observeOnly;
    }

    public boolean isRunning() {
        return !closed.get() && socket != null && !socket.isClosed();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (socket != null) {
            try { socket.close(); } catch (Exception ignored) {}
        }
        if (rxThread != null) {
            rxThread.interrupt();
        }
    }
}
