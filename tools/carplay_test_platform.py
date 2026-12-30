#!/usr/bin/env python3
"""
Persistent Windows CarPlay / AirPlay 2 Head-Unit Test Platform.

Runs always-on BMW-compatible CarPlay listeners on Windows:
  - TCP 7000 : RTSP Control + HAP Pair-Setup/Pair-Verify + /info + SETUP + RECORD + TEARDOWN
  - TCP 5001 : HAP Events channel (auto sequence or manual Web Console triggers)
  - TCP 6030 : AirPlay 2 Screen DataStream (ChaCha20-Poly1305 AEAD & plaintext) + Live FFmpeg H.264 decode
  - TCP 6040 : AirPlay 2 MainHighAudio (type=102, AAC-LC 48kHz stereo, ChaCha20-Poly1305 RTP PT=103)
  - UDP 6020 : AirPlay RTCP Timing responder (0xD2 -> 0xD3)
  - UDP 5020 : KeepAlive 4-byte UDP watchdog responder
  - TCP 8765 : Interactive Web Dashboard + MJPEG live stream + JSON telemetry API
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import io
import json
import os
import plistlib
import queue
import socket
import struct
import subprocess
import sys
import threading
import time
import traceback
from collections import deque
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import av  # type: ignore
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305
from PIL import Image, ImageDraw, ImageStat  # type: ignore

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

DISPLAY_UUID_ALT_BMW_IC = "dd44b566-fa53-4893-b573-b6344b262958"

from carplay_bench_receiver import (  # noqa: E402
    DISPLAY_UUID_PRIMARY,
    G_3072,
    G_3072_MINIMAL,
    G_3072_PADDED,
    KNOWN_DONGLE_HARDCODED_MAC,
    N_3072,
    N_3072_BYTES,
    TAG_ENCRYPTED_DATA,
    TAG_ERROR,
    TAG_FLAGS,
    TAG_IDENTIFIER,
    TAG_METHOD,
    TAG_PROOF,
    TAG_PUBLIC_KEY,
    TAG_SALT,
    TAG_SIGNATURE,
    TAG_STATE,
    TLV_ERR_AUTHENTICATION,
    BufferedTransportReader,
    HapEncryptedTransport,
    encode_hap_nonce,
    hkdf_sha512,
    parse_avcc_record,
    recv_exact,
    tlv8_encode,
    tlv8_parse,
)


def parse_hvc1_or_hvcc_record(data: bytes) -> Dict[str, Any]:
    """Parse an ISO BMFF hvc1 SampleEntry box or raw hvcC record into VPS/SPS/PPS lists."""
    dims: Optional[List[int]] = None
    hvcc = data
    if len(data) >= 94 and data[4:8] == b"hvc1":
        w, h = struct.unpack(">HH", data[32:36])
        if w > 0 and h > 0:
            dims = [w, h]
        if data[90:94] == b"hvcC":
            hvcc = data[94:]
        else:
            idx = data.find(b"hvcC", 86)
            if idx < 0:
                raise ValueError(f"hvc1 missing nested hvcC box (len={len(data)})")
            hvcc = data[idx + 4 :]

    if len(hvcc) < 23 or hvcc[0] != 1:
        raise ValueError(f"Invalid hvcC version/len: len={len(hvcc)} v={hvcc[0] if hvcc else None}")

    nal_size_len = (hvcc[21] & 0x03) + 1
    num_arrays = hvcc[22]
    pos = 23
    vps_list: List[bytes] = []
    sps_list: List[bytes] = []
    pps_list: List[bytes] = []
    param_nals: List[bytes] = []

    for _ in range(num_arrays):
        if pos + 3 > len(hvcc):
            raise ValueError("Truncated NALU array header in hvcC")
        nal_type = hvcc[pos] & 0x3F
        num_nalus = struct.unpack(">H", hvcc[pos + 1 : pos + 3])[0]
        pos += 3
        for _ in range(num_nalus):
            if pos + 2 > len(hvcc):
                raise ValueError("Truncated NALU length in hvcC")
            ln = struct.unpack(">H", hvcc[pos : pos + 2])[0]
            pos += 2
            if pos + ln > len(hvcc):
                raise ValueError("Truncated NALU bytes in hvcC")
            nal = hvcc[pos : pos + ln]
            pos += ln
            param_nals.append(nal)
            if nal_type == 32:
                vps_list.append(nal)
            elif nal_type == 33:
                sps_list.append(nal)
            elif nal_type == 34:
                pps_list.append(nal)

    return {
        "codec": "hevc",
        "configurationVersion": hvcc[0],
        "profileIndication": hvcc[1] & 0x1F,
        "levelIndication": hvcc[12],
        "nalSizeLen": nal_size_len,
        "vpsList": vps_list,
        "spsList": sps_list,
        "ppsList": pps_list,
        "paramNals": param_nals,
        "dims": dims,
    }


IAP2_MSG_IDENTIFICATION_INFO = 0x1D01
IAP2_MSG_IDENTIFICATION_ACCEPTED = 0x1D02
IAP2_MSG_START_ROUTE_GUIDANCE = 0x5200
IAP2_MSG_ROUTE_GUIDANCE_UPDATE = 0x5201
IAP2_MSG_ROUTE_GUIDANCE_MANEUVER = 0x5202
IAP2_MSG_STOP_ROUTE_GUIDANCE = 0x5203
IAP2_MSG_ROUTE_GUIDANCE_LANE = 0x5204


def build_iap2_tlv(tlv_id: int, value: bytes = b"") -> bytes:
    return struct.pack(">HH", 4 + len(value), tlv_id & 0xFFFF) + value


def build_iap2_ctrl_msg(msg_id: int, body: bytes = b"") -> bytes:
    return struct.pack(">BBHH", 0x40, 0x40, 6 + len(body), msg_id & 0xFFFF) + body


def build_bmw_hud_identification_msg(
    component_id: int = 1,
    road_max: int = 64,
    dst_max: int = 64,
    after_max: int = 64,
    desc_max: int = 64,
    man_cap: int = 2,
    lane_cap: int = 12,
    allow_5204: bool = True,
) -> bytes:
    """Build a BMW MGU22/MGU-59 aligned 0x1D01 IdentificationInformation control message."""
    recv_ids = [IAP2_MSG_ROUTE_GUIDANCE_UPDATE, IAP2_MSG_ROUTE_GUIDANCE_MANEUVER]
    if allow_5204:
        recv_ids.append(IAP2_MSG_ROUTE_GUIDANCE_LANE)
    recv_bytes = b"".join(struct.pack(">H", mid) for mid in recv_ids)
    comp_sub = b"".join([
        build_iap2_tlv(0x0000, struct.pack(">H", component_id)),
        build_iap2_tlv(0x0002, struct.pack(">H", road_max)),
        build_iap2_tlv(0x0003, struct.pack(">H", dst_max)),
        build_iap2_tlv(0x0004, struct.pack(">H", after_max)),
        build_iap2_tlv(0x0005, struct.pack(">H", desc_max)),
        build_iap2_tlv(0x0006, struct.pack(">H", man_cap)),
        build_iap2_tlv(0x0008, struct.pack(">H", lane_cap)),
    ])
    body = b"".join([
        build_iap2_tlv(0x0007, recv_bytes),
        build_iap2_tlv(0x001E, comp_sub),
    ])
    return build_iap2_ctrl_msg(IAP2_MSG_IDENTIFICATION_INFO, body)


def build_start_route_guidance_msg(
    component_id: int = 1,
    req_source_name: bool = True,
    req_supports_rg: bool = True,
    req_exit_info: bool = False,
) -> bytes:
    parts = [build_iap2_tlv(0x0000, struct.pack(">H", component_id))]
    if req_source_name:
        parts.append(build_iap2_tlv(0x0001, b""))
    if req_supports_rg:
        parts.append(build_iap2_tlv(0x0002, b""))
    if req_exit_info:
        parts.append(build_iap2_tlv(0x0003, b""))
    return build_iap2_ctrl_msg(IAP2_MSG_START_ROUTE_GUIDANCE, b"".join(parts))


def build_stop_route_guidance_msg(component_id: int = 1) -> bytes:
    return build_iap2_ctrl_msg(
        IAP2_MSG_STOP_ROUTE_GUIDANCE,
        build_iap2_tlv(0x0000, struct.pack(">H", component_id)),
    )


def unwrap_iap2_control_payload(raw: bytes) -> Optional[bytes]:
    if not raw:
        return None
    if len(raw) >= 6 and raw[0] == 0x40 and raw[1] == 0x40:
        return raw
    if len(raw) >= 16 and raw[0] == 0xFF and raw[1] == 0x5A:
        frame_len = struct.unpack(">H", raw[2:4])[0]
        end = min(len(raw), frame_len)
        if end >= 16:
            payload = raw[9 : end - 1]
            if len(payload) >= 6 and payload[0] == 0x40 and payload[1] == 0x40:
                return payload
    return None


def parse_iap2_tlvs(payload: bytes, offset: int = 6) -> List[Tuple[int, bytes]]:
    if len(payload) < offset:
        return []
    limit = len(payload)
    if offset == 6 and len(payload) >= 6 and payload[0] == 0x40 and payload[1] == 0x40:
        declared = struct.unpack(">H", payload[2:4])[0]
        limit = min(len(payload), declared)
    out: List[Tuple[int, bytes]] = []
    pos = offset
    while pos + 4 <= limit:
        tlv_len, tlv_id = struct.unpack(">HH", payload[pos : pos + 4])
        if tlv_len < 4 or pos + tlv_len > limit:
            break
        out.append((tlv_id, payload[pos + 4 : pos + tlv_len]))
        pos += tlv_len
    return out


def _decode_iap2_utf8(val: bytes) -> str:
    return val.rstrip(b"\x00").decode("utf-8", errors="replace")


def decode_iap2_route_guidance_msg(raw: bytes) -> Optional[Dict[str, Any]]:
    ctrl = unwrap_iap2_control_payload(raw)
    if not ctrl or len(ctrl) < 6:
        return None
    declared, msg_id = struct.unpack(">HH", ctrl[2:6])
    tlvs = parse_iap2_tlvs(ctrl, 6)
    base: Dict[str, Any] = {
        "msg_id": msg_id,
        "msg_hex": f"0x{msg_id:04X}",
        "len": min(len(ctrl), declared),
    }
    if msg_id == IAP2_MSG_IDENTIFICATION_ACCEPTED:
        base["kind"] = "identification_accepted"
        return base

    if msg_id == IAP2_MSG_ROUTE_GUIDANCE_UPDATE:
        base["kind"] = "route_guidance_update"
        seen_ids: List[int] = []
        for tid, val in tlvs:
            seen_ids.append(tid)
            if tid == 0x0000 and len(val) == 2:
                base["component_id"] = struct.unpack(">H", val)[0]
            elif tid == 0x0001 and len(val) == 1:
                base["route_state"] = val[0]
            elif tid == 0x0002 and len(val) == 1:
                base["maneuver_state"] = val[0]
            elif tid == 0x0003:
                base["current_road_name"] = _decode_iap2_utf8(val)
            elif tid == 0x0004:
                base["destination_name"] = _decode_iap2_utf8(val)
            elif tid == 0x0005 and len(val) == 8:
                base["eta"] = struct.unpack(">Q", val)[0]
            elif tid == 0x0006 and len(val) == 8:
                base["time_remaining"] = struct.unpack(">Q", val)[0]
            elif tid == 0x0007 and len(val) == 4:
                base["distance_remaining"] = struct.unpack(">I", val)[0]
            elif tid == 0x0008:
                base["distance_string"] = _decode_iap2_utf8(val)
            elif tid == 0x0009 and len(val) == 1:
                base["distance_units"] = val[0]
            elif tid == 0x000A and len(val) == 4:
                base["dist_to_maneuver"] = struct.unpack(">I", val)[0]
            elif tid == 0x000B:
                base["dist_to_maneuver_string"] = _decode_iap2_utf8(val)
            elif tid == 0x000C and len(val) == 1:
                base["dist_to_maneuver_units"] = val[0]
            elif tid == 0x000D:
                base["maneuver_list"] = [
                    struct.unpack(">H", val[i : i + 2])[0]
                    for i in range(0, len(val) - (len(val) % 2), 2)
                ]
            elif tid == 0x000E and len(val) == 2:
                base["maneuver_count"] = struct.unpack(">H", val)[0]
            elif tid == 0x0010 and len(val) == 2:
                base["lane_guidance_index"] = struct.unpack(">H", val)[0]
            elif tid == 0x0011 and len(val) == 2:
                base["lane_guidance_total_count"] = struct.unpack(">H", val)[0]
            elif tid == 0x0012 and len(val) == 1:
                base["lane_guidance_showing"] = bool(val[0])
            elif tid == 0x0013:
                base["source_name"] = _decode_iap2_utf8(val)
            elif tid == 0x0014 and len(val) == 1:
                base["source_supports_rg"] = bool(val[0])
        seen_set = set(seen_ids)
        base["has_bmw_4field_gate"] = {0x0005, 0x0007, 0x0008, 0x0009}.issubset(seen_set)
        if 0x000E in seen_ids and 0x000D in seen_ids:
            base["order_0e_before_0d"] = seen_ids.index(0x000E) < seen_ids.index(0x000D)
        return base

    if msg_id == IAP2_MSG_ROUTE_GUIDANCE_MANEUVER:
        base["kind"] = "maneuver_update"
        for tid, val in tlvs:
            if tid == 0x0000 and len(val) == 2:
                base["component_id"] = struct.unpack(">H", val)[0]
            elif tid == 0x0001 and len(val) == 2:
                base["index"] = struct.unpack(">H", val)[0]
            elif tid == 0x0002:
                base["description"] = _decode_iap2_utf8(val)
            elif tid == 0x0003 and len(val) == 1:
                base["maneuver_type"] = val[0]
            elif tid == 0x0004:
                base["after_road_name"] = _decode_iap2_utf8(val)
            elif tid == 0x0005 and len(val) == 4:
                base["distance_between"] = struct.unpack(">I", val)[0]
            elif tid == 0x0006:
                base["distance_string"] = _decode_iap2_utf8(val)
            elif tid == 0x0007 and len(val) == 1:
                base["distance_units"] = val[0]
            elif tid == 0x0008 and len(val) == 1:
                base["driving_side"] = val[0]
            elif tid == 0x0009 and len(val) == 1:
                base["junction_type"] = val[0]
        return base

    if msg_id == IAP2_MSG_ROUTE_GUIDANCE_LANE:
        base["kind"] = "lane_guidance_update"
        lanes: List[Dict[str, Any]] = []
        for tid, val in tlvs:
            if tid == 0x0000 and len(val) == 2:
                base["component_id"] = struct.unpack(">H", val)[0]
            elif tid == 0x0001 and len(val) == 2:
                base["index"] = struct.unpack(">H", val)[0]
            elif tid == 0x0002:
                lane_info: Dict[str, Any] = {"angles": []}
                for sub_id, sub_val in parse_iap2_tlvs(val, 0):
                    if sub_id == 0x0000 and len(sub_val) == 2:
                        lane_info["position"] = struct.unpack(">H", sub_val)[0]
                    elif sub_id == 0x0001 and len(sub_val) == 1:
                        lane_info["status"] = sub_val[0]
                    elif sub_id == 0x0002 and len(sub_val) == 2:
                        lane_info["angles"].append(struct.unpack(">h", sub_val)[0])
                    elif sub_id == 0x0003 and len(sub_val) == 2:
                        lane_info["highlighted_angle"] = struct.unpack(">h", sub_val)[0]
                lanes.append(lane_info)
            elif tid == 0x0003:
                base["description"] = _decode_iap2_utf8(val)
        base["lane_count"] = len(lanes)
        base["lanes"] = lanes
        return base

    base["kind"] = "other"
    return base


def build_touch_hid_descriptor(max_x: int = 2732, max_y: int = 794) -> bytes:
    """Build a BMW MGU-48-compatible USB HID Touch Digitizer report descriptor (5-byte report)."""
    mx = max(1, min(65535, int(max_x)))
    my = max(1, min(65535, int(max_y)))
    return (
        bytes.fromhex("050D0904A101050D0922A102050D09331500250175019501810275079501810105010930150026")
        + struct.pack("<H", mx)
        + bytes.fromhex("7510950181020931150026")
        + struct.pack("<H", my)
        + bytes.fromhex("751095018102C0C0")
    )


def build_hardkey_hid_descriptor() -> bytes:
    """Build a BMW MGU-48-compatible USB HID HardKey / iDrive Knob report descriptor (4-byte report)."""
    return bytes.fromhex(
        "05010908A1010509090115002501750195018102050C7501950181010A2402"
        "150025017501950181027505950181010501093009311581257F750895028102"
        "050109381581257F750895018106C0"
    )


def detect_lan_ipv4s() -> List[str]:
    ips: List[str] = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and not ip.startswith("169.254.") and ip not in ips:
                ips.append(ip)
    except OSError:
        pass
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        if ip and not ip.startswith("127.") and ip not in ips:
            ips.insert(0, ip)
    except OSError:
        pass
    return ips


def _plane_bytes_tight(plane: Any, width: int, height: int) -> bytes:
    raw = bytes(plane)
    stride = plane.line_size
    if stride == width:
        return raw[: width * height]
    buf = bytearray(width * height)
    for y in range(height):
        src_off = y * stride
        dst_off = y * width
        buf[dst_off : dst_off + width] = raw[src_off : src_off + width]
    return bytes(buf)


def make_idle_jpeg(title: str, subtitle: str) -> bytes:
    img = Image.new("RGB", (960, 280), (15, 20, 28))
    draw = ImageDraw.Draw(img)
    draw.rectangle([12, 12, 947, 267], outline=(48, 66, 94), width=2)
    draw.text((40, 95), title, fill=(224, 232, 245))
    draw.text((40, 130), subtitle, fill=(134, 155, 184))
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=85)
    return buf.getvalue()


class LiveVideoHub:
    """Thread-safe holder for live JPEG preview frames and decoder telemetry."""

    def __init__(
        self,
        state_dir: Path,
        idle_title: str = "CarPlay Head-Unit Test Platform Ready",
        idle_subtitle: str = "Waiting for H.264 stream on TCP dataPort (6030)...",
    ):
        self.state_dir = state_dir
        self.state_dir.mkdir(parents=True, exist_ok=True)
        self.cond = threading.Condition()
        self.frame_seq = 0
        self.idle_jpeg = make_idle_jpeg(idle_title, idle_subtitle)
        self.current_jpeg = self.idle_jpeg
        self._preview_cond = threading.Condition()
        self._pending_frame: Optional[av.VideoFrame] = None
        self._last_stats_ts = 0.0
        self._stats_samples = 0
        self.reset_stream_stats()
        threading.Thread(
            target=self._preview_worker,
            name="VideoPreviewWorker",
            daemon=True,
        ).start()

    def reset_stream_stats(self) -> None:
        with self._preview_cond:
            self._pending_frame = None
        with self.cond:
            self._last_stats_ts = 0.0
            self._stats_samples = 0
            self.active = False
            self.encrypted = False
            self.codec = "h264"
            self.stream_conn_id = 1
            self.stream_peer: Optional[str] = None
            self.video_config_count = 0
            self.video_config_dims: Optional[List[int]] = None
            self.video_config_flags: Optional[int] = None
            self.first_frame_has_idr: Optional[bool] = None
            self.last_frame_ts: Optional[int] = None
            self.non_monotonic_ts_count = 0
            self.video_frames_rx = 0
            self.decoded_frames = 0
            self.keepalive_count = 0
            self.keepalive_with_body_count = 0
            self.wire_bytes = 0
            self.plain_bytes = 0
            self.nonce_counter = 0
            self.width = 0
            self.height = 0
            self.sps_dims: Optional[List[int]] = None
            self.profile = 0
            self.level = 0
            self.nal_type_counts: Dict[str, int] = {}
            self.latest_sender_stats: Optional[Dict[str, Any]] = None
            self.decode_errors: List[str] = []
            self.stream_errors: List[str] = []
            self.stream_warnings: List[str] = []
            self.y_stats: Optional[Dict[str, float]] = None
            self.u_stats: Optional[Dict[str, float]] = None
            self.v_stats: Optional[Dict[str, float]] = None
            self.all_black: Optional[bool] = None
            self.all_flat: Optional[bool] = None
            self.animating: Optional[bool] = None
            self._seen_md5s: set[str] = set()
            self._fps_window_t0 = time.monotonic()
            self._fps_window_frames = 0
            self._fps_window_bytes = 0
            self.live_fps = 0.0
            self.live_kbps = 0.0
            self.current_jpeg = self.idle_jpeg
            self.frame_seq += 1
            self.cond.notify_all()

    def publish_decoded_frame(self, av_frame: av.VideoFrame, wire_bytes: int) -> None:
        w, h = av_frame.width, av_frame.height
        now = time.monotonic()
        with self.cond:
            self.active = True
            self.decoded_frames += 1
            self.width = w
            self.height = h
            self._fps_window_frames += 1
            self._fps_window_bytes += wire_bytes
            dt = now - self._fps_window_t0
            if dt >= 0.5:
                self.live_fps = round(self._fps_window_frames / dt, 1)
                self.live_kbps = round((self._fps_window_bytes * 8.0) / (dt * 1000.0), 1)
                self._fps_window_t0 = now
                self._fps_window_frames = 0
                self._fps_window_bytes = 0
        with self._preview_cond:
            self._pending_frame = av_frame
            self._preview_cond.notify()

    def _preview_worker(self) -> None:
        while True:
            with self._preview_cond:
                while self._pending_frame is None:
                    self._preview_cond.wait(timeout=1.0)
                frame = self._pending_frame
                self._pending_frame = None

            try:
                w, h = frame.width, frame.height
                target_w = 1280 if w > 1280 else w
                target_h = max(2, (int(round(h * target_w / float(w))) // 2) * 2)
                rgb_img = frame.reformat(width=target_w, height=target_h, format="rgb24").to_image()
                jbuf = io.BytesIO()
                rgb_img.save(jbuf, format="JPEG", quality=75)
                jpeg_bytes = jbuf.getvalue()

                now = time.monotonic()
                need_stats = self._stats_samples < 3 or (now - self._last_stats_ts) >= 0.5
                y_st = u_st = v_st = None
                y_md5 = None
                if need_stats:
                    sw = 640 if w > 640 else w
                    sh = max(2, (int(round(h * sw / float(w))) // 2) * 2)
                    yuv = frame.reformat(width=sw, height=sh, format="yuv420p")
                    y_bytes = _plane_bytes_tight(yuv.planes[0], sw, sh)
                    u_bytes = _plane_bytes_tight(yuv.planes[1], sw // 2, sh // 2)
                    v_bytes = _plane_bytes_tight(yuv.planes[2], sw // 2, sh // 2)
                    y_st = ImageStat.Stat(Image.frombytes("L", (sw, sh), y_bytes))
                    u_st = ImageStat.Stat(Image.frombytes("L", (sw // 2, sh // 2), u_bytes))
                    v_st = ImageStat.Stat(Image.frombytes("L", (sw // 2, sh // 2), v_bytes))
                    y_md5 = hashlib.md5(y_bytes).hexdigest()[:12]

                with self.cond:
                    if need_stats and y_st is not None and u_st is not None and v_st is not None:
                        self._stats_samples += 1
                        self._last_stats_ts = now
                        if y_md5 is not None:
                            self._seen_md5s.add(y_md5)
                            self.animating = len(self._seen_md5s) > 1
                        y_mn, y_mx = y_st.extrema[0]
                        u_mn, u_mx = u_st.extrema[0]
                        v_mn, v_mx = v_st.extrema[0]
                        self.y_stats = {
                            "min": int(y_mn),
                            "max": int(y_mx),
                            "mean": round(float(y_st.mean[0]), 2),
                            "std": round(float(y_st.stddev[0]), 2),
                        }
                        self.u_stats = {
                            "min": int(u_mn),
                            "max": int(u_mx),
                            "mean": round(float(u_st.mean[0]), 2),
                            "std": round(float(u_st.stddev[0]), 2),
                        }
                        self.v_stats = {
                            "min": int(v_mn),
                            "max": int(v_mx),
                            "mean": round(float(v_st.mean[0]), 2),
                            "std": round(float(v_st.stddev[0]), 2),
                        }
                        self.all_black = y_mx <= 16
                        self.all_flat = self.y_stats["std"] == 0.0

                    self.current_jpeg = jpeg_bytes
                    self.frame_seq += 1
                    self.cond.notify_all()
            except Exception:
                pass

    def snapshot_telemetry(self) -> Dict[str, Any]:
        with self.cond:
            return {
                "active": self.active,
                "encrypted": self.encrypted,
                "codec": self.codec,
                "stream_conn_id": self.stream_conn_id,
                "stream_peer": self.stream_peer,
                "video_config_count": self.video_config_count,
                "video_config_dims": self.video_config_dims,
                "video_config_flags": self.video_config_flags,
                "first_frame_has_idr": self.first_frame_has_idr,
                "last_frame_ts": self.last_frame_ts,
                "non_monotonic_ts_count": self.non_monotonic_ts_count,
                "video_frames_rx": self.video_frames_rx,
                "decoded_frames": self.decoded_frames,
                "keepalive_count": self.keepalive_count,
                "keepalive_with_body_count": self.keepalive_with_body_count,
                "wire_bytes": self.wire_bytes,
                "plain_bytes": self.plain_bytes,
                "nonce_counter": self.nonce_counter,
                "width": self.width,
                "height": self.height,
                "sps_dims": self.sps_dims,
                "profile": self.profile,
                "level": self.level,
                "nal_type_counts": dict(self.nal_type_counts),
                "latest_sender_stats": self.latest_sender_stats,
                "y": self.y_stats,
                "u": self.u_stats,
                "v": self.v_stats,
                "all_black": self.all_black,
                "all_flat": self.all_flat,
                "animating": self.animating,
                "live_fps": self.live_fps,
                "live_kbps": self.live_kbps,
                "decode_errors": self.decode_errors[-10:],
                "stream_errors": self.stream_errors[-10:],
                "stream_warnings": self.stream_warnings[-10:],
            }


def build_adts_header(frame_len: int, sample_rate_idx: int = 3, channels: int = 2, profile_lc: int = 1) -> bytes:
    """Build a 7-byte MPEG-4 ADTS header wrapping one raw AAC-LC access unit (idx=3 -> 48000Hz)."""
    adts_len = 7 + max(0, int(frame_len))
    b0 = 0xFF
    b1 = 0xF1  # MPEG-4, Layer=0, protection_absent=1 (no CRC)
    b2 = ((profile_lc & 0x03) << 6) | ((sample_rate_idx & 0x0F) << 2) | ((channels >> 2) & 0x01)
    b3 = ((channels & 0x03) << 6) | ((adts_len >> 11) & 0x03)
    b4 = (adts_len >> 3) & 0xFF
    b5 = ((adts_len & 0x07) << 5) | 0x1F
    b6 = 0xFC
    return bytes((b0, b1, b2, b3, b4, b5, b6))


class AudioStreamHub:
    """Decrypts AirPlay 2 buffered MainHighAudio (type=102) RTP PT=103 frames and fans out ADTS AAC."""

    def __init__(self) -> None:
        self.cond = threading.Condition()
        self.active = False
        self.shk: Optional[bytes] = None
        self.stream_conn_id = 0
        self.packets_rx = 0
        self.decrypt_ok = 0
        self.decrypt_errors = 0
        self.wire_bytes = 0
        self.plain_bytes = 0
        self.last_pt = 0
        self.last_seq = 0
        self.last_ts = 0
        self.live_kbps = 0.0
        self.audio_level_pct = 0
        self.errors: List[str] = []
        self._subscribers: List[queue.Queue[bytes]] = []
        self._pcm_subscribers: List[queue.Queue[bytes]] = []
        self._kbps_t0 = time.monotonic()
        self._kbps_bytes = 0
        self._aac_ctx: Any = None
        self._pcm_resampler: Any = None

    def reset_session(self, shk: Optional[bytes] = None, stream_conn_id: int = 0) -> None:
        with self.cond:
            self.active = False
            if shk is not None:
                self.shk = bytes(shk)
            if stream_conn_id:
                self.stream_conn_id = int(stream_conn_id)
            self.packets_rx = 0
            self.decrypt_ok = 0
            self.decrypt_errors = 0
            self.wire_bytes = 0
            self.plain_bytes = 0
            self.last_pt = 0
            self.last_seq = 0
            self.last_ts = 0
            self.live_kbps = 0.0
            self.audio_level_pct = 0
            self.errors.clear()
            self._kbps_t0 = time.monotonic()
            self._kbps_bytes = 0
            self._aac_ctx = None
            self._pcm_resampler = None

    def subscribe(self) -> queue.Queue[bytes]:
        q: queue.Queue[bytes] = queue.Queue(maxsize=24)
        with self.cond:
            self._subscribers.append(q)
        return q

    def unsubscribe(self, q: queue.Queue[bytes]) -> None:
        with self.cond:
            if q in self._subscribers:
                self._subscribers.remove(q)

    def subscribe_pcm(self) -> queue.Queue[bytes]:
        q: queue.Queue[bytes] = queue.Queue(maxsize=8)
        with self.cond:
            self._pcm_subscribers.append(q)
        return q

    def unsubscribe_pcm(self, q: queue.Queue[bytes]) -> None:
        with self.cond:
            if q in self._pcm_subscribers:
                self._pcm_subscribers.remove(q)

    def _push_subscribers_locked(self, frame: bytes) -> None:
        for q in list(self._subscribers):
            if q.full():
                try:
                    q.get_nowait()
                except queue.Empty:
                    pass
            try:
                q.put_nowait(frame)
            except queue.Full:
                pass

    def _push_pcm_subscribers_locked(self, pcm: bytes) -> None:
        for q in list(self._pcm_subscribers):
            if q.full():
                try:
                    q.get_nowait()
                except queue.Empty:
                    pass
            try:
                q.put_nowait(pcm)
            except queue.Full:
                pass

    def _decode_adts_to_pcm_and_level(self, adts_frame: bytes) -> Tuple[bytes, int]:
        try:
            if self._aac_ctx is None:
                self._aac_ctx = av.CodecContext.create("aac", "r")
            if self._pcm_resampler is None:
                self._pcm_resampler = av.AudioResampler(format="s16", layout="stereo", rate=48000)
            frames = self._aac_ctx.decode(av.Packet(adts_frame))
            pcm_chunks: List[bytes] = []
            peak = 0.0
            for fr in frames:
                resampled = self._pcm_resampler.resample(fr)
                for rfr in resampled:
                    if not rfr.planes:
                        continue
                    expected_bytes = rfr.samples * 4
                    raw = bytes(rfr.planes[0])[:expected_bytes]
                    if not raw:
                        continue
                    pcm_chunks.append(raw)
                    # Sample up to 64 int16 entries across the frame for fast level estimation.
                    total_samples = len(raw) // 2
                    if total_samples > 0:
                        step = max(1, total_samples // 64)
                        for idx in range(0, total_samples, step):
                            val = abs(struct.unpack_from("<h", raw, idx * 2)[0]) / 32768.0
                            if val > peak:
                                peak = val
            pcm_bytes = b"".join(pcm_chunks)
            lvl = min(100, int(round(peak * 140.0))) if pcm_chunks else self.audio_level_pct
            return pcm_bytes, lvl
        except Exception:
            return b"", self.audio_level_pct

    def process_packet(self, body: bytes) -> Optional[bytes]:
        if len(body) < 12 + 16 + 8 + 1:
            with self.cond:
                self.packets_rx += 1
                self.decrypt_errors += 1
                if len(self.errors) < 20:
                    self.errors.append(f"Short audio packet len={len(body)}")
            return None

        rtp_hdr = body[:12]
        pt = rtp_hdr[1] & 0x7F
        seq, rtp_ts, _ssrc = struct.unpack(">HII", rtp_hdr[2:12])
        aad = rtp_hdr[4:12]
        cipher_and_tag = body[12:-8]
        nonce12 = b"\x00\x00\x00\x00" + body[-8:]

        with self.cond:
            shk = self.shk
        if not shk or len(shk) != 32:
            with self.cond:
                self.packets_rx += 1
                self.decrypt_errors += 1
                if len(self.errors) < 20:
                    self.errors.append("Missing 32B shk for audio decrypt")
            return None

        try:
            plain_aac = ChaCha20Poly1305(shk).decrypt(nonce12, cipher_and_tag, aad)
        except Exception as exc:
            with self.cond:
                self.packets_rx += 1
                self.decrypt_errors += 1
                if len(self.errors) < 20:
                    self.errors.append(f"Audio AEAD fail seq={seq}: {type(exc).__name__}")
            return None

        adts = build_adts_header(len(plain_aac)) + plain_aac
        pcm_bytes, lvl = self._decode_adts_to_pcm_and_level(adts)
        now = time.monotonic()
        with self.cond:
            self.active = True
            self.packets_rx += 1
            self.decrypt_ok += 1
            self.wire_bytes += 2 + len(body)
            self.plain_bytes += len(plain_aac)
            self.last_pt = pt
            self.last_seq = seq
            self.last_ts = rtp_ts
            self.audio_level_pct = lvl
            self._kbps_bytes += len(plain_aac)
            dt = now - self._kbps_t0
            if dt >= 0.5:
                self.live_kbps = round((self._kbps_bytes * 8.0) / (dt * 1000.0), 1)
                self._kbps_t0 = now
                self._kbps_bytes = 0
            self._push_subscribers_locked(adts)
            if pcm_bytes:
                self._push_pcm_subscribers_locked(pcm_bytes)
            self.cond.notify_all()
        return adts

    def snapshot(self) -> Dict[str, Any]:
        with self.cond:
            return {
                "active": self.active,
                "stream_conn_id": self.stream_conn_id,
                "has_shk": bool(self.shk),
                "packets_rx": self.packets_rx,
                "decrypt_ok": self.decrypt_ok,
                "decrypt_errors": self.decrypt_errors,
                "wire_bytes": self.wire_bytes,
                "plain_bytes": self.plain_bytes,
                "last_pt": self.last_pt,
                "last_seq": self.last_seq,
                "last_ts": self.last_ts,
                "live_kbps": self.live_kbps,
                "audio_level_pct": self.audio_level_pct,
                "subscribers": len(self._subscribers) + len(self._pcm_subscribers),
                "pcm_subscribers": len(self._pcm_subscribers),
                "errors": list(self.errors[-10:]),
            }


class TelephonyAudioHub:
    """Duplex CarPlay telephony (type=100 audioType=telephony) UDP/RTP AEAD hub."""

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.active: bool = False
        self.stream_conn_id: int = 0
        self.audio_format: int = 0
        self.sample_rate: int = 16000
        self.spf: int = 320
        self.ct: int = 8
        self.client_ip: str = ""
        self.client_data_port: int = 0
        self.client_control_port: int = 0
        self.observed_peer: Optional[Tuple[str, int]] = None
        self.dl_aead: Optional[ChaCha20Poly1305] = None
        self.ul_aead: Optional[ChaCha20Poly1305] = None
        self.dl_packets_rx: int = 0
        self.dl_bytes_rx: int = 0
        self.dl_decrypt_ok: int = 0
        self.dl_decrypt_errors: int = 0
        self.dl_last_pt: int = 0
        self.dl_last_seq: int = 0
        self.dl_last_ts: int = 0
        self.dl_last_payload_len: int = 0
        self.rtcp_sync_rx: int = 0
        self.ul_packets_tx: int = 0
        self.ul_bytes_tx: int = 0
        self.ul_tx_errors: int = 0
        self.setup_count: int = 0
        self.teardown_count: int = 0
        self.errors: List[str] = []

    def reset_session(self) -> None:
        with self.lock:
            self.active = False
            self.stream_conn_id = 0
            self.audio_format = 0
            self.sample_rate = 16000
            self.spf = 320
            self.ct = 8
            self.client_ip = ""
            self.client_data_port = 0
            self.client_control_port = 0
            self.observed_peer = None
            self.dl_aead = None
            self.ul_aead = None
            self.dl_packets_rx = 0
            self.dl_bytes_rx = 0
            self.dl_decrypt_ok = 0
            self.dl_decrypt_errors = 0
            self.dl_last_pt = 0
            self.dl_last_seq = 0
            self.dl_last_ts = 0
            self.dl_last_payload_len = 0
            self.rtcp_sync_rx = 0
            self.ul_packets_tx = 0
            self.ul_bytes_tx = 0
            self.ul_tx_errors = 0
            self.setup_count = 0
            self.teardown_count = 0
            self.errors = []

    def arm(
        self,
        shared_secret: Optional[bytes],
        stream_conn_id: int,
        audio_format: int,
        sample_rate: int,
        spf: int,
        ct: int,
        client_ip: str,
        client_data_port: int,
        client_control_port: int,
    ) -> bool:
        dl_aead: Optional[ChaCha20Poly1305] = None
        ul_aead: Optional[ChaCha20Poly1305] = None
        if shared_secret and len(shared_secret) >= 32:
            salt = f"DataStream-Salt{stream_conn_id}".encode("ascii")
            dl_key = hkdf_sha512(shared_secret, salt, b"DataStream-Output-Encryption-Key", 32)
            ul_key = hkdf_sha512(shared_secret, salt, b"DataStream-Input-Encryption-Key", 32)
            dl_aead = ChaCha20Poly1305(dl_key)
            ul_aead = ChaCha20Poly1305(ul_key)
        with self.lock:
            self.active = dl_aead is not None
            self.stream_conn_id = stream_conn_id
            self.audio_format = audio_format
            self.sample_rate = sample_rate if sample_rate > 0 else 16000
            self.spf = spf if spf > 0 else 320
            self.ct = ct
            self.client_ip = client_ip
            self.client_data_port = client_data_port
            self.client_control_port = client_control_port
            self.observed_peer = None
            self.dl_aead = dl_aead
            self.ul_aead = ul_aead
            self.dl_packets_rx = 0
            self.dl_bytes_rx = 0
            self.dl_decrypt_ok = 0
            self.dl_decrypt_errors = 0
            self.dl_last_pt = 0
            self.dl_last_seq = 0
            self.dl_last_ts = 0
            self.dl_last_payload_len = 0
            self.rtcp_sync_rx = 0
            self.ul_packets_tx = 0
            self.ul_bytes_tx = 0
            self.ul_tx_errors = 0
            self.setup_count += 1
            self.errors = []
        return dl_aead is not None

    def teardown(self) -> None:
        with self.lock:
            if self.active:
                self.teardown_count += 1
            self.active = False
            self.dl_aead = None
            self.ul_aead = None

    def process_downlink_packet(self, raw: bytes, addr: Tuple[str, int]) -> bool:
        with self.lock:
            self.dl_packets_rx += 1
            self.dl_bytes_rx += len(raw)
            self.observed_peer = addr
            aead = self.dl_aead
            if aead is None or len(raw) < 36:
                self.dl_decrypt_errors += 1
                if len(self.errors) < 20:
                    self.errors.append(
                        f"DL pkt rejected: armed={aead is not None} len={len(raw)}"
                    )
                return False
            v_p_x_cc, m_pt, seq, ts, _ssrc = struct.unpack(">BBHII", raw[:12])
            aad = raw[4:12]
            nonce8 = raw[-8:]
            nonce12 = b"\x00\x00\x00\x00" + nonce8
            ct_and_tag = raw[12:-8]
        try:
            plain = aead.decrypt(nonce12, ct_and_tag, aad)
        except Exception as exc:
            with self.lock:
                self.dl_decrypt_errors += 1
                if len(self.errors) < 20:
                    self.errors.append(f"DL AEAD fail seq={seq}: {exc}")
            return False
        with self.lock:
            self.dl_decrypt_ok += 1
            self.dl_last_pt = m_pt & 0x7F
            self.dl_last_seq = seq
            self.dl_last_ts = ts
            self.dl_last_payload_len = len(plain)
        return True

    def process_rtcp_sync(self, raw: bytes, addr: Tuple[str, int]) -> None:
        with self.lock:
            self.rtcp_sync_rx += 1

    def build_uplink_packet(
        self, seq: int, rtp_ts: int, nonce_val: int, payload: bytes, ssrc: int = 0x54454C31
    ) -> Optional[bytes]:
        with self.lock:
            aead = self.ul_aead
        if aead is None:
            return None
        rtp_hdr = struct.pack(">BBHII", 0x80, 96, seq & 0xFFFF, rtp_ts & 0xFFFFFFFF, ssrc & 0xFFFFFFFF)
        aad = rtp_hdr[4:12]
        nonce8 = struct.pack("<Q", nonce_val)
        nonce12 = b"\x00\x00\x00\x00" + nonce8
        ct_and_tag = aead.encrypt(nonce12, payload, aad)
        return rtp_hdr + ct_and_tag + nonce8

    def record_uplink_tx(self, wire_len: int) -> None:
        with self.lock:
            self.ul_packets_tx += 1
            self.ul_bytes_tx += wire_len

    def record_uplink_error(self, err: str) -> None:
        with self.lock:
            self.ul_tx_errors += 1
            if len(self.errors) < 20:
                self.errors.append(err)

    def get_uplink_target(self) -> Optional[Tuple[str, int]]:
        with self.lock:
            if self.observed_peer is not None:
                return self.observed_peer
            if self.client_ip and self.client_data_port > 0:
                return (self.client_ip, self.client_data_port)
            return None

    def snapshot(self) -> Dict[str, Any]:
        with self.lock:
            return {
                "active": self.active,
                "stream_conn_id": self.stream_conn_id,
                "audio_format": self.audio_format,
                "sample_rate": self.sample_rate,
                "spf": self.spf,
                "ct": self.ct,
                "client_ip": self.client_ip,
                "client_data_port": self.client_data_port,
                "client_control_port": self.client_control_port,
                "observed_peer": (
                    f"{self.observed_peer[0]}:{self.observed_peer[1]}"
                    if self.observed_peer is not None
                    else None
                ),
                "dl_packets_rx": self.dl_packets_rx,
                "dl_bytes_rx": self.dl_bytes_rx,
                "dl_decrypt_ok": self.dl_decrypt_ok,
                "dl_decrypt_errors": self.dl_decrypt_errors,
                "dl_last_pt": self.dl_last_pt,
                "dl_last_seq": self.dl_last_seq,
                "dl_last_ts": self.dl_last_ts,
                "dl_last_payload_len": self.dl_last_payload_len,
                "rtcp_sync_rx": self.rtcp_sync_rx,
                "ul_packets_tx": self.ul_packets_tx,
                "ul_bytes_tx": self.ul_bytes_tx,
                "ul_tx_errors": self.ul_tx_errors,
                "setup_count": self.setup_count,
                "teardown_count": self.teardown_count,
                "errors": list(self.errors[-10:]),
            }


class ActiveSessionContext:
    """Mutable state for the current (or latest) CarPlay RTSP/Events/Stream session."""

    def __init__(self, session_num: int):
        self.session_num = session_num
        self.connected = False
        self.peer_addr = ""
        self.started_utc = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        self.ended_utc: Optional[str] = None
        self.srp_salt: Optional[bytes] = None
        self.srp_verifier: Optional[int] = None
        self.srp_b: Optional[int] = None
        self.srp_B_bytes: Optional[bytes] = None
        self.srp_K: Optional[bytes] = None
        self.pv_server_x_pub: Optional[bytes] = None
        self.pv_client_x_pub: Optional[bytes] = None
        self.pv_verify_key: Optional[bytes] = None
        self.pv_pending_shared: Optional[bytes] = None
        self.hap_shared_secret: Optional[bytes] = None
        self.pair_setup_ok = False
        self.pair_verify_ok = False
        self.control_encrypted = False
        self.auth_setup_seen = False
        self.session_setup_seen = False
        self.info_served = False
        self.record_seen = False
        self.stream_setup_seen = False
        self.stream_setup_count = 0
        self.stream_teardown_count = 0
        self.teardown_received = False
        self.stream_conn_id = 1
        self.seen_stream_conn_ids: List[int] = []
        self.reused_stream_conn_id: bool = False
        self.session_uuid = ""
        self.expected_display_dims: List[int] = [2732, 794]
        self.client_setup_features: List[str] = []
        self.client_commands: List[Dict[str, Any]] = []
        self.take_1_sent_mono: Optional[float] = None
        self.post_take_modes_fight: bool = False
        self.strict_rejected_setup: List[str] = []
        self.accepted_setup_clean: Optional[bool] = None
        self.timing_rx: int = 0
        self.timing_tx: int = 0
        self.keepalive_udp_rx: int = 0
        self.hid_touch_tx: int = 0
        self.hid_hardkey_tx: int = 0
        self.hid_input_mode_seen: Optional[int] = None
        self.disable_bluetooth_seen: bool = False
        self.iap2_tunnel_setup_seen: bool = False
        self.iap2_tunnel_port: int = 0
        self.iap2_tunnel_connected: bool = False
        self.iap2_tunnel_handshake_ok: bool = False
        self.iap2_tunnel_mode: str = ""
        self.hud_state: Dict[str, Any] = {
            "subscribed": False,
            "component_id": 1,
            "ident_sent": False,
            "ident_accepted": False,
            "start_sent": False,
            "rx_total": 0,
            "rx_1d02": 0,
            "rx_5201": 0,
            "rx_5202": 0,
            "rx_5204": 0,
            "latest_5201": None,
            "maneuvers": {},
            "latest_5204": None,
            "recent_events": [],
        }
        self.audio_setup_seen: bool = False
        self.audio_stream_conn_id: int = 0
        self.audio_shk: Optional[bytes] = None
        self.audio_data_port: int = 0
        self.telephony_setup_seen: bool = False
        self.telephony_stream_conn_id: int = 0
        self.telephony_data_port: int = 0
        self.telephony_control_port: int = 0
        self.telephony_stop_event: Optional[threading.Event] = None
        self.scenario_state: Dict[str, Any] = {
            "running": False,
            "status": "idle",
            "steps": [],
            "started_utc": None,
            "ended_utc": None,
        }
        self.crypto_checks: Dict[str, Any] = {}
        self.protocol_findings: List[str] = []
        self.rtsp_history: List[Dict[str, Any]] = []

        self.control_sock: Optional[socket.socket] = None
        self.control_reader: Optional[BufferedTransportReader] = None
        self.control_write_lock = threading.Lock()
        self.control_next_cseq = 1

        self.event_sock: Optional[socket.socket] = None
        self.event_hap: Optional[HapEncryptedTransport] = None
        self.event_lock = threading.Lock()
        self.event_next_cseq = 1
        self.events_sent: List[Dict[str, Any]] = []
        self.event_acks: List[Dict[str, Any]] = []


class CarPlayTestPlatform:
    """Always-on multi-session CarPlay simulated head unit + Web Dashboard."""

    def __init__(self, args: argparse.Namespace):
        self.args = args
        self.state_dir = Path(args.state_dir).resolve()
        self.state_dir.mkdir(parents=True, exist_ok=True)
        self.pairing_file = self.state_dir / "pairing.json"
        self.latest_h264_path = self.state_dir / "latest_session.h264"
        self.latest_alt_h264_path = self.state_dir / "latest_alt_session.h264"
        self.latest_aac_path = self.state_dir / "latest_session.aac"
        self.latest_report_path = self.state_dir / "latest_report.json"

        self.config_lock = threading.Lock()
        self.config: Dict[str, Any] = {
            "mode": args.mode,
            "omit_echo_conn_id": args.omit_echo_conn_id,
            "strict_reject_nonstandard": bool(getattr(args, "strict_reject_nonstandard", False)),
            "auto_events": args.auto_events,
            "events_key_dir": "catplay",
        }

        self.paired_controllers: Dict[str, bytes] = {}
        self.accessory_id = b"AA:BB:CC:DD:EE:FF"
        self._load_or_init_pairing()

        self.video_hub = LiveVideoHub(self.state_dir)
        self.alt_video_hub = LiveVideoHub(
            self.state_dir,
            "Instrument Cluster (altScreen · type=111)",
            "Waiting for secondary map stream on TCP altPort (6031)...",
        )
        self.audio_hub = AudioStreamHub()
        self.telephony_hub = TelephonyAudioHub()
        self.logs: deque[Dict[str, Any]] = deque(maxlen=200)
        self.log_lock = threading.Lock()

        self.session_lock = threading.Lock()
        self.session_seq = 0
        self.session = ActiveSessionContext(0)

        self.timing_packets_rx = 0
        self.timing_packets_tx = 0
        self.keepalive_udp_rx = 0
        self.ports_bound: Dict[str, int] = {}
        self.stop_event = threading.Event()
        self._self_test_proc: Optional[subprocess.Popen[str]] = None
        self._scenario_lock = threading.Lock()
        self._data_lock = threading.Lock()
        self._active_data_sock: Optional[socket.socket] = None
        self._alt_data_lock = threading.Lock()
        self._active_alt_data_sock: Optional[socket.socket] = None
        self._audio_lock = threading.Lock()
        self._active_audio_sock: Optional[socket.socket] = None
        self._telephony_udp_sock: Optional[socket.socket] = None

    def log(self, level: str, stage: str, msg: str) -> None:
        entry = {
            "ts": time.strftime("%H:%M:%S"),
            "level": level,
            "stage": stage,
            "msg": msg,
        }
        with self.log_lock:
            self.logs.append(entry)
        print(f"[{entry['ts']}][{stage}] {msg}", flush=True)

    def _load_or_init_pairing(self) -> None:
        if self.pairing_file.exists():
            try:
                saved = json.loads(self.pairing_file.read_text(encoding="utf-8"))
                self.acc_ed_priv = Ed25519PrivateKey.from_private_bytes(bytes.fromhex(saved["accessory_seed"]))
                for cid, ltpk_hex in saved.get("controllers", {}).items():
                    self.paired_controllers[cid] = bytes.fromhex(ltpk_hex)
            except Exception:
                self.acc_ed_priv = Ed25519PrivateKey.generate()
        else:
            self.acc_ed_priv = Ed25519PrivateKey.generate()
        self.acc_ed_pub = self.acc_ed_priv.public_key().public_bytes(
            serialization.Encoding.Raw, serialization.PublicFormat.Raw
        )
        self._save_pairing()

    def _save_pairing(self) -> None:
        seed_raw = self.acc_ed_priv.private_bytes(
            serialization.Encoding.Raw,
            serialization.PrivateFormat.Raw,
            serialization.NoEncryption(),
        )
        data = {
            "accessory_seed": seed_raw.hex(),
            "controllers": {k: v.hex() for k, v in self.paired_controllers.items()},
        }
        self.pairing_file.write_text(json.dumps(data, indent=2), encoding="utf-8")

    def clear_pairing(self) -> None:
        self.paired_controllers.clear()
        self._save_pairing()
        self.log("INFO", "PAIRING_CLEARED", "Cleared all paired controller LTPKs (next connection will run SRP-6a M1-M6)")

    def _info_bplist(self, s: Optional[ActiveSessionContext] = None) -> bytes:
        with self.config_lock:
            mode = self.config["mode"]
        primary_disp: Dict[str, Any] = {
            "uuid": DISPLAY_UUID_PRIMARY,
            "type": 110,
            "features": 0xA if mode == "viewareas" else 14,
            "primaryInputDevice": 1,
            "maxFPS": 60,
            "widthPhysical": 292,
            "heightPhysical": 109,
            "physicalWidth": 292,
            "physicalHeight": 109,
        }
        displays: List[Dict[str, Any]]
        if mode == "viewareas":
            primary_disp["widthPixels"] = 2736
            primary_disp["heightPixels"] = 800
            primary_disp["initialViewArea"] = 0
            primary_disp["viewAreas"] = [
                {
                    "widthPixels": 2736,
                    "heightPixels": 798,
                    "originXPixels": 0,
                    "originYPixels": 0,
                    "viewAreaStatusBarEdge": 3,
                    "viewAreaSupportsFocusTransfer": True,
                    "safeArea": {
                        "widthPixels": 2732,
                        "heightPixels": 794,
                        "originXPixels": 4,
                        "originYPixels": 4,
                    },
                }
            ]
            disp_cluster = {
                "uuid": "dd44b566-fa53-4893-b573-b6344b262958",
                "type": 111,
                "widthPixels": 1920,
                "heightPixels": 900,
                "widthPhysical": 240,
                "heightPhysical": 112,
                "maxFPS": 60,
                "initialViewArea": 0,
                "viewAreas": [
                    {
                        "widthPixels": 1920,
                        "heightPixels": 900,
                        "originXPixels": 0,
                        "originYPixels": 0,
                        "safeArea": {
                            "widthPixels": 1920,
                            "heightPixels": 900,
                            "originXPixels": 0,
                            "originYPixels": 0,
                        },
                    }
                ],
            }
            if getattr(self.args, "ix_cluster_safe_area", False):
                disp_cluster["viewAreas"][0]["safeArea"] = {
                    "widthPixels": 612,
                    "heightPixels": 526,
                    "originXPixels": 514,
                    "originYPixels": 192,
                }
            disp_hud = {
                "uuid": "513c7fee-d270-4ee2-8c85-514d425899e4",
                "type": 111,
                "widthPixels": 1930,
                "heightPixels": 716,
                "widthPhysical": 240,
                "heightPhysical": 90,
                "maxFPS": 60,
                "initialViewArea": 0,
                "viewAreas": [
                    {
                        "widthPixels": 1930,
                        "heightPixels": 716,
                        "originXPixels": 0,
                        "originYPixels": 0,
                        "safeArea": {
                            "widthPixels": 1930,
                            "heightPixels": 716,
                            "originXPixels": 0,
                            "originYPixels": 0,
                        },
                    }
                ],
            }
            displays = [primary_disp, disp_cluster, disp_hud]
            exp_w, exp_h = 2736, 800
            if s is not None:
                s.expected_display_dims = [2736, 800]
        else:
            exp_w, exp_h = 2732, 794
            primary_disp["widthPixels"] = 2732
            primary_disp["heightPixels"] = 794
            displays = [primary_disp]
            if s is not None:
                s.expected_display_dims = [2732, 794]

        info = {
            "deviceID": "AA:BB:CC:DD:EE:FF",
            "macAddress": "AA:BB:CC:DD:EE:FF",
            "model": "MGU-48",
            "manufacturer": "BMW Group",
            "name": "CarPlay",
            "sourceVersion": "450.14",
            "features": 0x6104040280,
            "statusFlags": 0x4,
            "keepAliveLowPower": True,
            "keepAliveSendStatsAsBody": True,
            "limitedUI": False,
            "nightMode": True,
            "rightHandDrive": False,
            "extendedFeatures": ["vocoderInfo", "enhancedRequestCarUI"],
            "modes": {
                "appStates": [
                    {"appStateID": 1, "entity": 0},
                    {"appStateID": 2, "entity": 0},
                    {"appStateID": 3, "entity": 0},
                ],
                "initialPermanentEntity": [
                    {"resourceID": 1, "entity": 2},
                    {"resourceID": 2, "entity": 2},
                ],
                "resources": [
                    {"resourceID": 1, "entity": 2, "permanentEntity": 2},
                    {"resourceID": 2, "entity": 2, "permanentEntity": 2},
                ],
            },
            "audioFormats": [
                {
                    "type": 100,
                    "audioType": "speechRecognition",
                    "audioInputFormats": 0x30000010,
                    "audioOutputFormats": 0x30000010,
                },
                {
                    "type": 100,
                    "audioType": "telephony",
                    "audioInputFormats": 0x30000000,
                    "audioOutputFormats": 0x30000000,
                },
                {"type": 101, "audioInputFormats": 0x1000000, "audioOutputFormats": 0x1000000},
                {"type": 102, "audioType": "media", "audioOutputFormats": 0x00800000},
            ],
            "audioLatencies": [
                {"type": 100, "inputLatencyMicros": 0, "outputLatencyMicros": 50000, "audioType": "default"},
                {"type": 100, "inputLatencyMicros": 96000, "outputLatencyMicros": 72000, "audioType": "telephony"},
                {"type": 101, "inputLatencyMicros": 0, "outputLatencyMicros": 50000, "audioType": "media"},
                {"type": 102, "outputLatencyMicros": 191000, "audioType": "media"},
            ],
            "hidDevices": [
                {
                    "uuid": "hid-touchscreen-main",
                    "name": "TouchInputDescriptor",
                    "displayUUID": DISPLAY_UUID_PRIMARY,
                    "hidCountryCode": 0,
                    "hidVendorID": 0x1A96,
                    "hidProductID": 0x4D31,
                    "hidDescriptor": build_touch_hid_descriptor(exp_w, exp_h),
                },
                {
                    "uuid": "hid-knob-controller",
                    "name": "HardKeyInputDescriptor",
                    "displayUUID": DISPLAY_UUID_PRIMARY,
                    "hidCountryCode": 0,
                    "hidVendorID": 0x1A96,
                    "hidProductID": 0x4D31,
                    "hidDescriptor": build_hardkey_hid_descriptor(),
                },
            ],
            "pk": self.acc_ed_pub,
            "pi": "e8d7f570-1234-4a5b-9abc-001122334455",
            "bluetoothIDs": ["9C:DF:03:25:62:36"],
            "displays": displays,
        }
        return plistlib.dumps(info, fmt=plistlib.FMT_BINARY)

    def _build_rtsp_response(
        self,
        proto: str,
        status: str,
        cseq: Optional[str],
        content_type: Optional[str] = None,
        body: bytes = b"",
        extra_headers: Optional[List[str]] = None,
    ) -> bytes:
        lines = [f"{proto} {status}"]
        if cseq is not None:
            lines.append(f"CSeq: {cseq}")
        lines.append("Server: AirTunes/450.14")
        if extra_headers:
            lines.extend(extra_headers)
        if body:
            if content_type:
                lines.append(f"Content-Type: {content_type}")
            lines.append(f"Content-Length: {len(body)}")
        else:
            lines.append("Content-Length: 0")
        return ("\r\n".join(lines) + "\r\n\r\n").encode("ascii") + body

    def _handle_pair_setup(self, s: ActiveSessionContext, body: bytes) -> Tuple[str, bytes]:
        tlv = tlv8_parse(body)
        state = tlv.get(TAG_STATE, b"\x00")[0]

        if state == 1:
            method = tlv.get(TAG_METHOD, b"\x00")[0]
            flags = tlv.get(TAG_FLAGS, b"\x00")[0] if TAG_FLAGS in tlv else 0
            s.crypto_checks["pair_setup_m1"] = {"method": method, "flags": flags}

            s.srp_salt = os.urandom(16)
            inner = hashlib.sha512(b"Pair-Setup:3939").digest()
            x = int.from_bytes(hashlib.sha512(s.srp_salt + inner).digest(), "big")
            s.srp_verifier = pow(G_3072, x, N_3072)
            k = int.from_bytes(hashlib.sha512(N_3072_BYTES + G_3072_PADDED).digest(), "big")
            while True:
                s.srp_b = int.from_bytes(os.urandom(32), "big")
                if s.srp_b <= 0:
                    continue
                B = (k * s.srp_verifier + pow(G_3072, s.srp_b, N_3072)) % N_3072
                if B % N_3072 == 0:
                    continue
                B_bytes = B.to_bytes(384, "big")
                if B_bytes[0] != 0:
                    s.srp_B_bytes = B_bytes
                    break

            self.log("INFO", "PAIR_SETUP", f"M1 -> M2 sent (method={method}, flags={flags})")
            return "200 OK", tlv8_encode(
                [(TAG_STATE, b"\x02"), (TAG_PUBLIC_KEY, s.srp_B_bytes), (TAG_SALT, s.srp_salt)]
            )

        if state == 3:
            if not (s.srp_salt and s.srp_verifier and s.srp_b and s.srp_B_bytes):
                return "400 Bad Request", b""
            a_pub_bytes = tlv.get(TAG_PUBLIC_KEY, b"")
            client_m1 = tlv.get(TAG_PROOF, b"")
            if len(a_pub_bytes) != 384 or len(client_m1) != 64:
                s.crypto_checks["pair_setup_m3"] = "invalid_lengths"
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))])
            A = int.from_bytes(a_pub_bytes, "big")
            if A % N_3072 == 0:
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))])

            u = int.from_bytes(hashlib.sha512(a_pub_bytes + s.srp_B_bytes).digest(), "big")
            S = pow((A * pow(s.srp_verifier, u, N_3072)) % N_3072, s.srp_b, N_3072)
            K = hashlib.sha512(S.to_bytes(384, "big")).digest()
            s.srp_K = K

            hn = hashlib.sha512(N_3072_BYTES).digest()
            hg = hashlib.sha512(G_3072_MINIMAL).digest()
            hxor = bytes(a ^ b for a, b in zip(hn, hg))
            hu = hashlib.sha512(b"Pair-Setup").digest()
            expected_m1 = hashlib.sha512(hxor + hu + s.srp_salt + a_pub_bytes + s.srp_B_bytes + K).digest()
            if not hmac.compare_digest(client_m1, expected_m1):
                s.crypto_checks["pair_setup_m3"] = "proof_mismatch"
                self.log("WARN", "PAIR_SETUP", "M3 proof mismatch")
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))])

            server_m2 = hashlib.sha512(a_pub_bytes + client_m1 + K).digest()
            s.crypto_checks["pair_setup_m3"] = "verified_ok"
            self.log("INFO", "PAIR_SETUP", "M3 verified -> M4 proof sent")
            return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_PROOF, server_m2)])

        if state == 5:
            if not s.srp_K:
                return "400 Bad Request", b""
            enc = tlv.get(TAG_ENCRYPTED_DATA, b"")
            session_key = hkdf_sha512(s.srp_K, b"Pair-Setup-Encrypt-Salt", b"Pair-Setup-Encrypt-Info", 32)
            try:
                plain = ChaCha20Poly1305(session_key).decrypt(b"\x00\x00\x00\x00PS-Msg05", enc, None)
            except Exception as exc:
                s.crypto_checks["pair_setup_m5"] = f"decrypt_failed:{exc}"
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x06"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))])

            inner = tlv8_parse(plain)
            ctrl_id_bytes = inner.get(TAG_IDENTIFIER, b"")
            ctrl_ltpk = inner.get(TAG_PUBLIC_KEY, b"")
            ctrl_sig = inner.get(TAG_SIGNATURE, b"")
            ctrl_x = hkdf_sha512(
                s.srp_K, b"Pair-Setup-Controller-Sign-Salt", b"Pair-Setup-Controller-Sign-Info", 32
            )
            try:
                Ed25519PublicKey.from_public_bytes(ctrl_ltpk).verify(ctrl_sig, ctrl_x + ctrl_id_bytes + ctrl_ltpk)
            except Exception as exc:
                s.crypto_checks["pair_setup_m5"] = f"ed25519_failed:{exc}"
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x06"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))])

            ctrl_id = ctrl_id_bytes.decode("utf-8", errors="replace")
            self.paired_controllers[ctrl_id] = ctrl_ltpk
            self._save_pairing()
            s.pair_setup_ok = True
            s.crypto_checks["pair_setup_m5"] = f"verified_and_saved:{ctrl_id}"
            self.log("INFO", "PAIR_SETUP", f"M5 verified & paired controller: {ctrl_id}")

            acc_x = hkdf_sha512(
                s.srp_K, b"Pair-Setup-Accessory-Sign-Salt", b"Pair-Setup-Accessory-Sign-Info", 32
            )
            acc_sig = self.acc_ed_priv.sign(acc_x + self.accessory_id + self.acc_ed_pub)
            m6_inner = tlv8_encode(
                [(TAG_IDENTIFIER, self.accessory_id), (TAG_PUBLIC_KEY, self.acc_ed_pub), (TAG_SIGNATURE, acc_sig)]
            )
            m6_enc = ChaCha20Poly1305(session_key).encrypt(b"\x00\x00\x00\x00PS-Msg06", m6_inner, None)
            return "200 OK", tlv8_encode([(TAG_STATE, b"\x06"), (TAG_ENCRYPTED_DATA, m6_enc)])

        return "400 Bad Request", b""

    def _handle_pair_verify(self, s: ActiveSessionContext, body: bytes) -> Tuple[str, bytes, Optional[bytes]]:
        tlv = tlv8_parse(body)
        state = tlv.get(TAG_STATE, b"\x00")[0]

        if state == 1:
            client_x_pub = tlv.get(TAG_PUBLIC_KEY, b"")
            if len(client_x_pub) != 32:
                return "400 Bad Request", b"", None
            server_x_priv = X25519PrivateKey.generate()
            server_x_pub = server_x_priv.public_key().public_bytes(
                serialization.Encoding.Raw, serialization.PublicFormat.Raw
            )
            shared = server_x_priv.exchange(X25519PublicKey.from_public_bytes(client_x_pub))
            vkey = hkdf_sha512(shared, b"Pair-Verify-Encrypt-Salt", b"Pair-Verify-Encrypt-Info", 32)
            s.pv_server_x_pub = server_x_pub
            s.pv_client_x_pub = client_x_pub
            s.pv_verify_key = vkey
            s.pv_pending_shared = shared

            msg = server_x_pub + self.accessory_id + client_x_pub
            sig = self.acc_ed_priv.sign(msg)
            inner = tlv8_encode([(TAG_IDENTIFIER, self.accessory_id), (TAG_SIGNATURE, sig)])
            enc = ChaCha20Poly1305(vkey).encrypt(b"\x00\x00\x00\x00PV-Msg02", inner, None)
            s.crypto_checks["pair_verify_m1"] = "sent_m2"
            return (
                "200 OK",
                tlv8_encode([(TAG_STATE, b"\x02"), (TAG_PUBLIC_KEY, server_x_pub), (TAG_ENCRYPTED_DATA, enc)]),
                None,
            )

        if state == 3:
            if not (s.pv_verify_key and s.pv_server_x_pub and s.pv_client_x_pub and s.pv_pending_shared):
                return "400 Bad Request", b"", None
            enc = tlv.get(TAG_ENCRYPTED_DATA, b"")
            try:
                plain = ChaCha20Poly1305(s.pv_verify_key).decrypt(b"\x00\x00\x00\x00PV-Msg03", enc, None)
            except Exception as exc:
                s.crypto_checks["pair_verify_m3"] = f"decrypt_failed:{exc}"
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))]), None

            inner = tlv8_parse(plain)
            ctrl_id_bytes = inner.get(TAG_IDENTIFIER, b"")
            ctrl_sig = inner.get(TAG_SIGNATURE, b"")
            ctrl_id = ctrl_id_bytes.decode("utf-8", errors="replace")
            ltpk = self.paired_controllers.get(ctrl_id)
            if ltpk is None:
                s.crypto_checks["pair_verify_m3"] = f"unknown_controller:{ctrl_id}"
                self.log("WARN", "PAIR_VERIFY", f"Rejected unpaired controller id={ctrl_id}")
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))]), None

            msg = s.pv_client_x_pub + ctrl_id_bytes + s.pv_server_x_pub
            try:
                Ed25519PublicKey.from_public_bytes(ltpk).verify(ctrl_sig, msg)
            except Exception as exc:
                s.crypto_checks["pair_verify_m3"] = f"ed25519_failed:{exc}"
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))]), None

            s.pair_verify_ok = True
            s.hap_shared_secret = s.pv_pending_shared
            s.crypto_checks["pair_verify_m3"] = f"verified_ok:{ctrl_id}"
            self.log("INFO", "PAIR_VERIFY", f"M3/M4 verified OK -> Control HAP AEAD enabled (id={ctrl_id})")
            return "200 OK", tlv8_encode([(TAG_STATE, b"\x04")]), s.hap_shared_secret

        return "400 Bad Request", b"", None

    def _audit_setup_plist(self, s: ActiveSessionContext, path: str, req: Dict[str, Any], pl: Dict[str, Any]) -> None:
        dev_id = pl.get("deviceID") or req["headers"].get("x-apple-device-id")
        if dev_id == KNOWN_DONGLE_HARDCODED_MAC:
            finding = f"SETUP {path}: hardcoded commercial dongle MAC {KNOWN_DONGLE_HARDCODED_MAC}"
            if finding not in s.protocol_findings:
                s.protocol_findings.append(finding)
        if "streams" in pl and "screenStreams" in pl:
            finding = f"SETUP {path}: non-standard dual keys (streams + screenStreams)"
            if finding not in s.protocol_findings:
                s.protocol_findings.append(finding)
        for sk in ("streams", "screenStreams"):
            if isinstance(pl.get(sk), list):
                for item in pl[sk]:
                    if isinstance(item, dict) and "uuid" in item and "displayUUID" in item:
                        finding = f"SETUP {path} ({sk}): sent both uuid and displayUUID"
                        if finding not in s.protocol_findings:
                            s.protocol_findings.append(finding)

    def send_event_to_active_session(
        self,
        ev_type: str,
        params: Optional[Dict[str, Any]] = None,
        quiet: bool = False,
    ) -> Dict[str, Any]:
        with self.session_lock:
            s = self.session
        if ev_type == "TEARDOWN":
            return self.send_control_teardown()

        payload: Dict[str, Any] = {"type": ev_type}
        if params:
            payload["params"] = params

        transfer_types: Dict[int, int] = {}
        if ev_type == "requestUI":
            # A head-unit requestUI invites Controller to reclaim UI, ending any prior take(1) hold window.
            s.take_1_sent_mono = None
        elif ev_type == "changeModes" and isinstance(params, dict):
            for item in params.get("resources") or []:
                if isinstance(item, dict) and "resourceID" in item and "transferType" in item:
                    rid = int(item["resourceID"])
                    tt = int(item["transferType"])
                    transfer_types[rid] = tt
                    if rid == 1 and tt == 1:
                        s.take_1_sent_mono = time.monotonic()
                        s.post_take_modes_fight = False
                    elif rid == 1 and tt in (2, 4):
                        s.take_1_sent_mono = None

        with s.event_lock:
            if not s.event_sock:
                return {"ok": False, "error": "No active eventPort (5001) connection"}
            cseq = s.event_next_cseq
            s.event_next_cseq += 1
            body = plistlib.dumps(payload, fmt=plistlib.FMT_BINARY)
            hdr = (
                f"POST /command RTSP/1.0\r\n"
                f"CSeq: {cseq}\r\n"
                f"Content-Type: application/x-apple-binary-plist\r\n"
                f"Content-Length: {len(body)}\r\n\r\n"
            ).encode("ascii")
            raw = hdr + body
            try:
                if s.event_hap is not None:
                    s.event_hap.write_all(raw)
                else:
                    s.event_sock.sendall(raw)
                if not quiet:
                    ev_rec: Dict[str, Any] = {"cseq": cseq, "type": ev_type}
                    if transfer_types:
                        ev_rec["transfer_types"] = transfer_types
                    if isinstance(params, dict) and "url" in params:
                        ev_rec["url"] = params.get("url")
                    s.events_sent.append(ev_rec)
                    self.log("INFO", "EVENT_TX", f"Sent {ev_type} (cseq={cseq}) on eventPort={self.ports_bound.get('event')}")

                reader = BufferedTransportReader(s.event_sock)
                reader.hap = s.event_hap
                ack = reader.read_http_message()
                ack_body = None
                if ack and ack["body"]:
                    try:
                        ack_body = plistlib.loads(ack["body"])
                    except Exception as exc:
                        ack_body = {"parse_error": str(exc)}
                ack_rec: Dict[str, Any] = {
                    "cseq": cseq,
                    "type": ev_type,
                    "ack": ack["start_line"] if ack else None,
                    "body_len": len(ack["body"]) if ack else 0,
                    "ack_body": ack_body,
                }
                if transfer_types:
                    ack_rec["transfer_types"] = transfer_types
                if not quiet:
                    s.event_acks.append(ack_rec)
                    self.log("INFO", "EVENT_ACK", f"Ack for {ev_type}: {ack_rec['ack']} body={ack_rec['body_len']}B")
                return {"ok": True, "ack": ack_rec}
            except Exception as exc:
                self.log("WARN", "EVENT_ERR", f"Failed sending {ev_type}: {type(exc).__name__}: {exc}")
                return {"ok": False, "error": f"{type(exc).__name__}: {exc}"}

    def send_hid_touch(
        self,
        down: bool,
        x: Optional[int] = None,
        y: Optional[int] = None,
        norm_x: Optional[float] = None,
        norm_y: Optional[float] = None,
        tap: bool = False,
    ) -> Dict[str, Any]:
        with self.session_lock:
            s = self.session
            dims = list(s.expected_display_dims or [2732, 794])
        max_x = max(1, int(dims[0]))
        max_y = max(1, int(dims[1]))
        if x is not None:
            xi = max(0, min(max_x, int(round(float(x)))))
        elif norm_x is not None:
            xi = max(0, min(max_x, int(round(max(0.0, min(1.0, float(norm_x))) * max_x))))
        else:
            xi = max_x // 2
        if y is not None:
            yi = max(0, min(max_y, int(round(float(y)))))
        elif norm_y is not None:
            yi = max(0, min(max_y, int(round(max(0.0, min(1.0, float(norm_y))) * max_y))))
        else:
            yi = max_y // 2

        if tap:
            r_down = self.send_event_to_active_session(
                "hidSendReport",
                {"uuid": "hid-touchscreen-main", "hidReport": struct.pack("<BHH", 1, xi, yi)},
                quiet=True,
            )
            if not r_down.get("ok"):
                return r_down
            time.sleep(0.035)
            r_up = self.send_event_to_active_session(
                "hidSendReport",
                {"uuid": "hid-touchscreen-main", "hidReport": struct.pack("<BHH", 0, xi, yi)},
                quiet=True,
            )
            if r_up.get("ok"):
                s.hid_touch_tx += 2
            return {**r_up, "x": xi, "y": yi, "max_x": max_x, "max_y": max_y, "tap": True}

        report = struct.pack("<BHH", 1 if down else 0, xi, yi)
        res = self.send_event_to_active_session(
            "hidSendReport",
            {"uuid": "hid-touchscreen-main", "hidReport": report},
            quiet=True,
        )
        if res.get("ok"):
            s.hid_touch_tx += 1
        return {**res, "x": xi, "y": yi, "max_x": max_x, "max_y": max_y, "down": bool(down)}

    def send_hid_hardkey(self, action: str) -> Dict[str, Any]:
        act = str(action or "").strip().lower()
        sequences: Dict[str, List[bytes]] = {
            "select": [struct.pack("<Bbbb", 0x01, 0, 0, 0), struct.pack("<Bbbb", 0x00, 0, 0, 0)],
            "back": [struct.pack("<Bbbb", 0x04, 0, 0, 0), struct.pack("<Bbbb", 0x00, 0, 0, 0)],
            "scroll_up": [struct.pack("<Bbbb", 0x00, 0, 0, -1)],
            "scroll_down": [struct.pack("<Bbbb", 0x00, 0, 0, 1)],
            "swipe_left": [struct.pack("<Bbbb", 0x00, -1, 0, 0)],
            "swipe_right": [struct.pack("<Bbbb", 0x00, 1, 0, 0)],
            "swipe_up": [struct.pack("<Bbbb", 0x00, 0, -1, 0)],
            "swipe_down": [struct.pack("<Bbbb", 0x00, 0, 1, 0)],
        }
        frames = sequences.get(act)
        if not frames:
            return {"ok": False, "error": f"Unknown hardkey action: {action}"}
        with self.session_lock:
            s = self.session
        last_res: Dict[str, Any] = {"ok": False, "error": "No frames"}
        for idx, rep in enumerate(frames):
            if idx > 0:
                time.sleep(0.03)
            last_res = self.send_event_to_active_session(
                "hidSendReport",
                {"uuid": "hid-knob-controller", "hidReport": rep},
                quiet=True,
            )
            if not last_res.get("ok"):
                return last_res
            s.hid_hardkey_tx += 1
        self.log("INFO", "HID_HARDKEY_TX", f"Sent hardkey action={act} packets={len(frames)}")
        return {**last_res, "action": act, "packets": len(frames)}

    def _record_iap2_hud_message(self, s: ActiveSessionContext, raw_data: bytes) -> None:
        decoded = decode_iap2_route_guidance_msg(raw_data)
        if not decoded:
            return
        hud = s.hud_state
        hud["rx_total"] += 1
        msg_id = decoded["msg_id"]
        if msg_id == IAP2_MSG_IDENTIFICATION_ACCEPTED:
            hud["rx_1d02"] += 1
            hud["ident_accepted"] = True
            self.log("INFO", "IAP2_HUD_RX", "0x1D02 IdentificationAccepted")
        elif msg_id == IAP2_MSG_ROUTE_GUIDANCE_UPDATE:
            hud["rx_5201"] += 1
            hud["latest_5201"] = decoded
            self.log(
                "INFO",
                "IAP2_HUD_RX",
                f"0x5201 state={decoded.get('route_state')} road={decoded.get('current_road_name', '')} "
                f"remM={decoded.get('distance_remaining')} segM={decoded.get('dist_to_maneuver')} "
                f"manCnt={decoded.get('maneuver_count')} gate4={decoded.get('has_bmw_4field_gate')} "
                f"0eBefore0d={decoded.get('order_0e_before_0d')}",
            )
        elif msg_id == IAP2_MSG_ROUTE_GUIDANCE_MANEUVER:
            hud["rx_5202"] += 1
            slot = str(decoded.get("index", 0))
            hud["maneuvers"][slot] = decoded
            self.log(
                "INFO",
                "IAP2_HUD_RX",
                f"0x5202 slot={slot} type={decoded.get('maneuver_type')} "
                f"after={decoded.get('after_road_name', '')} desc={decoded.get('description', '')}",
            )
        elif msg_id == IAP2_MSG_ROUTE_GUIDANCE_LANE:
            hud["rx_5204"] += 1
            hud["latest_5204"] = decoded
            self.log(
                "INFO",
                "IAP2_HUD_RX",
                f"0x5204 index={decoded.get('index')} lanes={decoded.get('lane_count')}",
            )
        ev = dict(decoded)
        ev["ts_utc"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
        hud["recent_events"] = (hud["recent_events"] + [ev])[-15:]

    def start_hud_route_guidance(
        self,
        component_id: int = 1,
        allow_5204: bool = True,
    ) -> Dict[str, Any]:
        with self.session_lock:
            s = self.session
        if not s.event_sock:
            return {"ok": False, "error": "No active eventPort (5001) connection"}
        cid = max(1, int(component_id))
        ident_res = None
        if not s.hud_state.get("ident_sent"):
            ident_msg = build_bmw_hud_identification_msg(component_id=cid, allow_5204=allow_5204)
            ident_res = self.send_event_to_active_session("iAPSendMessage", {"data": ident_msg})
            if not ident_res.get("ok"):
                return {"ok": False, "error": f"0x1D01 failed: {ident_res.get('error')}"}
            s.hud_state["ident_sent"] = True
            time.sleep(0.15)
        start_msg = build_start_route_guidance_msg(component_id=cid)
        start_res = self.send_event_to_active_session("iAPSendMessage", {"data": start_msg})
        if not start_res.get("ok"):
            return {"ok": False, "error": f"0x5200 failed: {start_res.get('error')}"}
        s.hud_state["subscribed"] = True
        s.hud_state["start_sent"] = True
        s.hud_state["component_id"] = cid
        self.log("INFO", "IAP2_HUD_SUBSCRIBE", f"Sent 0x1D01+0x5200 comp={cid} allow_5204={allow_5204}")
        return {"ok": True, "component_id": cid, "ident_ack": ident_res, "start_ack": start_res}

    def stop_hud_route_guidance(self, component_id: int = 1) -> Dict[str, Any]:
        with self.session_lock:
            s = self.session
        if not s.event_sock:
            return {"ok": False, "error": "No active eventPort (5001) connection"}
        cid = max(1, int(component_id))
        stop_msg = build_stop_route_guidance_msg(component_id=cid)
        res = self.send_event_to_active_session("iAPSendMessage", {"data": stop_msg})
        if res.get("ok"):
            s.hud_state["subscribed"] = False
            self.log("INFO", "IAP2_HUD_STOP", f"Sent 0x5203 comp={cid}")
        return res

    def send_control_teardown(self) -> Dict[str, Any]:
        with self.session_lock:
            s = self.session
            reader = s.control_reader
        if reader is None or not s.connected:
            return {"ok": False, "error": "No active RTSP control connection"}
        with s.control_write_lock:
            cseq = s.control_next_cseq
            s.control_next_cseq += 1
            msg = (
                f"TEARDOWN rtsp://127.0.0.1/ RTSP/1.0\r\n"
                f"CSeq: {cseq}\r\n"
                f"Server: AirTunes/450.14\r\n"
                f"Content-Length: 0\r\n\r\n"
            ).encode("ascii")
            try:
                reader.write_all(msg)
                self.log("INFO", "RTSP_TX", f"Sent server-initiated TEARDOWN (cseq={cseq})")
                return {"ok": True}
            except Exception as exc:
                return {"ok": False, "error": f"{type(exc).__name__}: {exc}"}

    def _trigger_auto_events(self, s: ActiveSessionContext) -> None:
        with self.config_lock:
            if not self.config["auto_events"]:
                return
            mode = self.config["mode"]

        def worker():
            time.sleep(0.18)
            for _ in range(30):
                if s.event_sock is not None or not s.connected or self.stop_event.is_set():
                    break
                time.sleep(0.05)
            if not s.connected or s.event_sock is None:
                return
            self.send_event_to_active_session("forceKeyFrame")
            time.sleep(0.40)
            if not s.connected:
                return
            if mode == "viewareas":
                self.send_event_to_active_session("changeUIContext", {"uuid": DISPLAY_UUID_PRIMARY})
                time.sleep(0.30)
                if s.connected:
                    self.send_event_to_active_session("requestUI")
            else:
                self.send_event_to_active_session("requestUI", {"url": "mobilephone:"})

        t = threading.Thread(target=worker, daemon=True)
        t.start()
        return t

    @staticmethod
    def _extract_res_by_id(ack_body: Any, rid: int) -> Optional[Dict[str, Any]]:
        if not isinstance(ack_body, dict):
            return None
        params = ack_body.get("params")
        if not isinstance(params, dict):
            return None
        for r in params.get("resources") or []:
            if isinstance(r, dict) and r.get("resourceID") == rid:
                return r
        return None

    @staticmethod
    def _extract_res1(ack_body: Any) -> Optional[Dict[str, Any]]:
        return CarPlayTestPlatform._extract_res_by_id(ack_body, 1)

    @staticmethod
    def _extract_res2(ack_body: Any) -> Optional[Dict[str, Any]]:
        return CarPlayTestPlatform._extract_res_by_id(ack_body, 2)

    def compute_conformance_scorecard(
        self, s: ActiveSessionContext, video_snap: Dict[str, Any]
    ) -> Dict[str, Any]:
        items: List[Dict[str, str]] = []

        def add_item(key: str, label: str, status: str, detail: str) -> None:
            items.append({"key": key, "label": label, "status": status, "detail": detail})

        # 1. HAP crypto
        stream_errs = video_snap.get("stream_errors") or []
        rx_frames = int(video_snap.get("video_frames_rx") or 0)
        if stream_errs:
            add_item("hap_crypto", "HAP 全链路加密", "FAIL", f"stream_errors={stream_errs[0]}")
        elif s.pair_verify_ok and s.control_encrypted and (s.event_hap is not None) and video_snap.get("encrypted"):
            add_item("hap_crypto", "HAP 全链路加密", "PASS", f"Pair-Verify + Control/Events/DataStream-Salt{video_snap.get('stream_conn_id')} AEAD 正常")
        elif rx_frames > 0 and not video_snap.get("encrypted"):
            add_item("hap_crypto", "HAP 全链路加密", "FAIL", "收到明文视频帧，未启用 DataStream AEAD")
        else:
            add_item("hap_crypto", "HAP 全链路加密", "PENDING", "等待会话建立与加密流激活")

        # 2. Video decode quality
        dec_errs = video_snap.get("decode_errors") or []
        dec_frames = int(video_snap.get("decoded_frames") or 0)
        if dec_errs:
            add_item("video_decode", "FFmpeg 实时解码与像素", "FAIL", f"decode_errors={dec_errs[0]}")
        elif dec_frames > 0 and video_snap.get("all_black"):
            add_item("video_decode", "FFmpeg 实时解码与像素", "FAIL", f"decoded={dec_frames} 但全黑帧 (y.max<=16)")
        elif dec_frames > 0 and (video_snap.get("all_flat") or not video_snap.get("animating")):
            add_item("video_decode", "FFmpeg 实时解码与像素", "WARN", f"decoded={dec_frames} 非黑但画面平坦或静止 (synthetic fallback?)")
        elif dec_frames > 0:
            y = video_snap.get("y") or {}
            add_item("video_decode", "FFmpeg 实时解码与像素", "PASS", f"decoded={dec_frames}, Y={y.get('min')}..{y.get('max')} std={y.get('std')}, animating=true")
        else:
            add_item("video_decode", "FFmpeg 实时解码与像素", "PENDING", "尚未解码出视频帧")

        # 3. Resolution match
        exp_dims = list(s.expected_display_dims or [])
        cfg_dims = video_snap.get("video_config_dims")
        sps_dims = video_snap.get("sps_dims")
        if cfg_dims and sps_dims and exp_dims:
            if cfg_dims == exp_dims and sps_dims == exp_dims:
                add_item("resolution_match", "协商分辨率一致", "PASS", f"期望={exp_dims[0]}x{exp_dims[1]}, avcC/SPS 一致")
            else:
                add_item("resolution_match", "协商分辨率一致", "FAIL", f"期望={exp_dims}, avcC={cfg_dims}, SPS={sps_dims}")
        else:
            add_item("resolution_match", "协商分辨率一致", "PENDING", "等待 VideoConfig 与 SPS 解析")

        # 4. Single VideoConfig
        vc_cnt = int(video_snap.get("video_config_count") or 0)
        if vc_cnt == 1:
            add_item("single_video_config", "单次 VideoConfig (avcC)", "PASS", "流生命周期内仅发送 1 次 avcC")
        elif vc_cnt > 1:
            add_item("single_video_config", "单次 VideoConfig (avcC)", "WARN", f"中途重复发送 avcC (video_config_count={vc_cnt})")
        else:
            add_item("single_video_config", "单次 VideoConfig (avcC)", "PENDING", "等待 avcC 包")

        # 5. Bitstream framing
        first_idr = video_snap.get("first_frame_has_idr")
        vc_flags = video_snap.get("video_config_flags")
        non_mono = int(video_snap.get("non_monotonic_ts_count") or 0)
        if rx_frames == 0 or vc_cnt == 0:
            add_item("bitstream_framing", "帧头与首帧 IDR 规范", "PENDING", "等待首帧视频到达")
        else:
            issues = []
            if first_idr is False:
                issues.append("首帧不含 IDR(5)")
            if video_snap.get("encrypted") and vc_flags != 0x04:
                issues.append(f"加密流 VideoConfig flags=0x{0 if vc_flags is None else vc_flags:02x} (应为0x04)")
            if non_mono > 0:
                issues.append(f"时间戳倒退 {non_mono} 次")
            if issues:
                status = "FAIL" if first_idr is False else "WARN"
                add_item("bitstream_framing", "帧头与首帧 IDR 规范", status, "; ".join(issues))
            else:
                add_item("bitstream_framing", "帧头与首帧 IDR 规范", "PASS", f"首帧含 IDR, VideoConfig flags=0x{0 if vc_flags is None else vc_flags:02x}, NTP 单调")

        # 6. SETUP /1 schema & monotonic streamConnectionID
        dual_findings = [f for f in s.protocol_findings if "dual keys" in f or "uuid and displayUUID" in f]
        if s.reused_stream_conn_id:
            add_item("setup_stream_schema", "SETUP /1 键名合规", "FAIL", "同会话重入复用 streamConnectionID (DataStream-Salt Nonce 复用风险)")
        elif s.accepted_setup_clean is True and not dual_findings:
            add_item("setup_stream_schema", "SETUP /1 键名合规", "PASS", "仅使用标准单一 streams 键且无 uuid 重复")
        elif s.accepted_setup_clean is True and s.strict_rejected_setup:
            add_item("setup_stream_schema", "SETUP /1 键名合规", "WARN", f"严格拒绝 {len(s.strict_rejected_setup)} 次双键请求后已回退成功")
        elif not s.stream_setup_seen and s.strict_rejected_setup:
            add_item("setup_stream_schema", "SETUP /1 键名合规", "FAIL", "双键 SETUP /1 被严格拒绝且无合规候选接续")
        elif s.stream_setup_seen:
            add_item("setup_stream_schema", "SETUP /1 键名合规", "WARN", dual_findings[0] if dual_findings else "存在非标 SETUP /1 字段")
        else:
            add_item("setup_stream_schema", "SETUP /1 键名合规", "PENDING", "等待 SETUP /1")

        # 7. Device identity (hardcoded MAC)
        mac_findings = [f for f in s.protocol_findings if KNOWN_DONGLE_HARDCODED_MAC in f]
        if not s.session_setup_seen:
            add_item("device_identity", "设备身份标识 (deviceID)", "PENDING", "等待 SETUP /")
        elif mac_findings:
            add_item("device_identity", "设备身份标识 (deviceID)", "WARN", f"仍携带硬编码商业盒子 MAC {KNOWN_DONGLE_HARDCODED_MAC}")
        else:
            add_item("device_identity", "设备身份标识 (deviceID)", "PASS", "未使用硬编码商业盒子 MAC")

        # 8. requestUI -> modesChanged
        req_ui_sent = any(ev.get("type") == "requestUI" for ev in s.events_sent)
        modes_cmds = [c for c in s.client_commands if c.get("type") == "modesChanged"]
        has_controller_takeover = False
        for c in modes_cmds:
            p = c.get("params")
            if isinstance(p, dict):
                for r in p.get("resources") or []:
                    if isinstance(r, dict) and r.get("resourceID") == 1 and r.get("entity") == 1:
                        has_controller_takeover = True
        if not req_ui_sent:
            add_item("request_ui_modes", "requestUI 抢屏时序", "PENDING", "尚未下发 requestUI 事件")
        elif has_controller_takeover:
            add_item("request_ui_modes", "requestUI 抢屏时序", "PASS", "收到 requestUI 后客户端正确上报 modesChanged (entity=1)")
        else:
            add_item("request_ui_modes", "requestUI 抢屏时序", "FAIL", "已下发 requestUI 但未收到客户端 modesChanged (entity=1)")

        # 9. changeModes ACKs & no post-take fight
        cm_acks = [a for a in s.event_acks if a.get("type") == "changeModes"]
        if not cm_acks:
            add_item("change_modes_acks", "borrow/unborrow/take 应答", "PENDING", "尚未测试 changeModes 事件")
        elif s.post_take_modes_fight:
            add_item("change_modes_acks", "borrow/unborrow/take 应答", "FAIL", "收到 take(1) 后客户端非法回发 modesChanged 反抢主屏")
        else:
            bad_acks: List[str] = []
            verified_types: List[str] = []
            for a in cm_acks:
                tt_map = a.get("transfer_types") or {}
                tt1 = tt_map.get(1)
                res1 = self._extract_res1(a.get("ack_body"))
                if res1 is None:
                    bad_acks.append(f"cseq={a.get('cseq')} 缺少 resourceID=1 应答")
                    continue
                res2 = self._extract_res2(a.get("ack_body"))
                if res2 is not None and 2 not in tt_map:
                    e2, p2 = res2.get("entity"), res2.get("permanentEntity")
                    allowed_audio = {(1, 1), (2, 2)} if s.audio_setup_seen else {(2, 2)}
                    if (e2, p2) not in allowed_audio:
                        bad_acks.append(f"MainAudio 应维持 {'(1,1)/(2,2)' if s.audio_setup_seen else '(2,2)'} 实为 ({e2},{p2})")
                ent, perm = res1.get("entity"), res1.get("permanentEntity")
                if tt1 == 3:
                    if (ent, perm) != (2, 1):
                        bad_acks.append(f"borrow(3) 应为 (2,1) 实为 ({ent},{perm})")
                    else:
                        verified_types.append("borrow(3)")
                elif tt1 == 4:
                    if (ent, perm) != (1, 1):
                        bad_acks.append(f"unborrow(4) 应为 (1,1) 实为 ({ent},{perm})")
                    else:
                        verified_types.append("unborrow(4)")
                elif tt1 == 1:
                    if (ent, perm) != (2, 2):
                        bad_acks.append(f"take(1) 应为 (2,2) 实为 ({ent},{perm})")
                    else:
                        verified_types.append("take(1)")
            if bad_acks:
                add_item("change_modes_acks", "borrow/unborrow/take 应答", "FAIL", "; ".join(bad_acks))
            else:
                add_item("change_modes_acks", "borrow/unborrow/take 应答", "PASS", f"已校验通过: {', '.join(verified_types)}")

        # 10. KeepAlive & Timing
        ka_body = int(video_snap.get("keepalive_with_body_count") or 0)
        is_loopback = s.peer_addr.startswith("127.0.0.1:")
        if ka_body > 0 and (s.timing_rx > 0 or is_loopback):
            note = "USB回环(仅TCP)" if (is_loopback and s.timing_rx == 0) else f"NTP {s.timing_rx}/{s.timing_tx}, UDP_KA {s.keepalive_udp_rx}"
            add_item("keepalive_timing", "KeepAliveWithBody 与对钟", "PASS", f"Op5统计心跳={ka_body} ({note})")
        elif ka_body > 0:
            add_item("keepalive_timing", "KeepAliveWithBody 与对钟", "WARN", f"Op5={ka_body}, 但未收到 UDP Timing 6020 包")
        else:
            add_item("keepalive_timing", "KeepAliveWithBody 与对钟", "PENDING", "等待 KeepAliveWithBody (Op5) 心跳")

        summary = {"pass": 0, "warn": 0, "fail": 0, "pending": 0}
        for it in items:
            st_key = it["status"].lower()
            if st_key in summary:
                summary[st_key] += 1
        return {"summary": summary, "items": items}

    def run_bmw_scenario(self) -> Dict[str, Any]:
        with self.session_lock:
            s = self.session
        if not s.connected or s.event_sock is None:
            return {"ok": False, "error": "No active CarPlay session with connected eventPort (5001)"}
        if not self._scenario_lock.acquire(blocking=False):
            return {"ok": False, "error": "Scenario already running"}

        s.scenario_state = {
            "running": True,
            "status": "running",
            "steps": [],
            "started_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "ended_utc": None,
        }

        def record_step(name: str, ok: Optional[bool], detail: str) -> None:
            s.scenario_state["steps"].append({"name": name, "ok": ok, "detail": detail})
            result = "SKIP" if ok is None else "PASS" if ok else "FAIL"
            self.log("WARN" if ok is False else "INFO", "BMW_SCENARIO", f"{name}: {result} - {detail}")

        def worker() -> None:
            try:
                # Step 1: forceKeyFrame (must defer before requestUI if not streaming yet)
                if self.video_hub.video_frames_rx == 0:
                    prev_setup1 = s.stream_setup_count
                    res1 = self.send_event_to_active_session("forceKeyFrame", {"uuid": DISPLAY_UUID_PRIMARY})
                    time.sleep(0.25)
                    ok1 = bool(res1.get("ok")) and s.stream_setup_count == prev_setup1
                    record_step(
                        "1. forceKeyFrame 接管前延后建流",
                        ok1,
                        f"ack={bool(res1.get('ok'))}, stream_setup_count={s.stream_setup_count} (expected {prev_setup1})",
                    )
                else:
                    hub = self.video_hub
                    key_types = ("19", "20", "21") if hub.codec == "hevc" else ("5",)
                    before = sum(hub.nal_type_counts.get(kind, 0) for kind in key_types)
                    prev_setup1 = s.stream_setup_count
                    res1 = self.send_event_to_active_session("forceKeyFrame", {"uuid": DISPLAY_UUID_PRIMARY})
                    deadline = time.monotonic() + 2.5
                    after = before
                    while time.monotonic() < deadline and s.connected:
                        after = sum(hub.nal_type_counts.get(kind, 0) for kind in key_types)
                        if after > before:
                            break
                        time.sleep(0.05)
                    record_step("1. forceKeyFrame 已建流刷新关键帧",
                                bool(res1.get("ok")) and after > before and s.stream_setup_count == prev_setup1,
                                f"key_nals={before}->{after}, setups={prev_setup1}->{s.stream_setup_count}")
                if not s.connected:
                    return

                # Step 2: requestUI(url="") -> expect modesChanged(entity=1) AND video stream active
                cmd_idx_before = len(s.client_commands)
                res2 = self.send_event_to_active_session("requestUI", {"url": ""})
                deadline = time.monotonic() + 2.5
                got_modes = False
                while time.monotonic() < deadline and s.connected:
                    for cmd in s.client_commands[cmd_idx_before:]:
                        if cmd.get("type") == "modesChanged":
                            for r in (cmd.get("params") or {}).get("resources") or []:
                                if isinstance(r, dict) and r.get("resourceID") == 1 and r.get("entity") == 1:
                                    got_modes = True
                    if got_modes and self.video_hub.video_frames_rx > 0:
                        break
                    time.sleep(0.08)
                ok2 = bool(res2.get("ok")) and got_modes and self.video_hub.video_frames_rx > 0
                record_step(
                    "2. requestUI(空url) 接管并建流",
                    ok2,
                    f"modesChanged={got_modes}, rx_frames={self.video_hub.video_frames_rx}",
                )
                if not s.connected:
                    return

                # Step 3: changeUIContext + borrow(3) (resourceID=1 only -> expect (2,1)).
                # Since v0.8.1 the client pauses frame pumping and keeps the live type=110 TCP socket
                # open (no stream TEARDOWN) so a following unborrow(4) can resume without SETUP.
                td_before3 = s.stream_teardown_count
                self.send_event_to_active_session("changeUIContext", {"url": "bmw://overlay"})
                time.sleep(0.15)
                res3 = self.send_event_to_active_session(
                    "changeModes",
                    {
                        "resources": [
                            {"resourceID": 1, "transferType": 3, "transferPriority": 500, "takeConstraint": 2, "borrowConstraint": 2},
                        ]
                    },
                )
                # Drain any frames already in flight before borrow ACK, then verify quiet window.
                time.sleep(0.2)
                rx_before3 = self.video_hub.video_frames_rx
                time.sleep(1.0)
                r1_b = self._extract_res1((res3.get("ack") or {}).get("ack_body"))
                paused3 = self.video_hub.video_frames_rx - rx_before3 <= 1
                ok3 = (
                    bool(res3.get("ok"))
                    and r1_b is not None
                    and r1_b.get("entity") == 2
                    and r1_b.get("permanentEntity") == 1
                    and s.stream_teardown_count == td_before3
                    and s.connected
                    and paused3
                )
                record_step(
                    "3. borrow(3) 车机暂借主屏并暂停推流(保活 TCP)",
                    ok3,
                    f"res1={r1_b}, stream_teardown {td_before3}->{s.stream_teardown_count}, "
                    f"paused={paused3} (rx {rx_before3}->{self.video_hub.video_frames_rx})",
                )
                if not s.connected:
                    return

                # Step 4: changeUIContext(mobilephone:) + unborrow(4) -> expect (1,1) and same-connection
                # resume (avcC refresh + IDR) without a new SETUP /1 (since v0.8.1).
                prev_setup4 = s.stream_setup_count
                prev_conn4 = s.stream_conn_id
                prev_cfg4 = self.video_hub.video_config_count
                prev_rx4 = self.video_hub.video_frames_rx
                self.send_event_to_active_session("changeUIContext", {"url": "mobilephone:"})
                time.sleep(0.15)
                res4 = self.send_event_to_active_session(
                    "changeModes", {"resources": [{"resourceID": 1, "transferType": 4}]}
                )
                deadline4 = time.monotonic() + 2.5
                resumed4 = False
                while time.monotonic() < deadline4 and s.connected:
                    if (
                        self.video_hub.video_config_count > prev_cfg4
                        and self.video_hub.video_frames_rx > prev_rx4
                        and self.video_hub.stream_conn_id == s.stream_conn_id
                    ):
                        resumed4 = True
                        break
                    time.sleep(0.08)
                r1_u = self._extract_res1((res4.get("ack") or {}).get("ack_body"))
                ok4 = (
                    bool(res4.get("ok"))
                    and r1_u is not None
                    and r1_u.get("entity") == 1
                    and r1_u.get("permanentEntity") == 1
                    and resumed4
                    and s.stream_setup_count == prev_setup4
                    and s.stream_conn_id == prev_conn4
                )
                record_step(
                    "4. unborrow(4) 归还主屏并原地刷新恢复",
                    ok4,
                    f"res1={r1_u}, setup_cnt {prev_setup4}->{s.stream_setup_count}, connId {prev_conn4}->{s.stream_conn_id}, "
                    f"avcC {prev_cfg4}->{self.video_hub.video_config_count}, rx {prev_rx4}->{self.video_hub.video_frames_rx}",
                )
                if not s.connected:
                    return

                # Step 5: requestUI(mobilephone:) -> expect client changeUIContext
                cmd_idx_before5 = len(s.client_commands)
                res5 = self.send_event_to_active_session("requestUI", {"url": "mobilephone:"})
                deadline = time.monotonic() + 0.8
                got_ctx = False
                while time.monotonic() < deadline and s.connected:
                    if any(c.get("type") == "changeUIContext" for c in s.client_commands[cmd_idx_before5:]):
                        got_ctx = True
                        break
                    time.sleep(0.08)
                ok5 = bool(res5.get("ok")) and got_ctx
                record_step("5. requestUI(url) 上下文响应", ok5, "客户端回送 changeUIContext" if got_ctx else "未收到 changeUIContext")
                if not s.connected:
                    return

                # Step 6: take(1) -> expect (2,2), NO fight-back, and stream-scoped TEARDOWN >= 1
                td_before = s.stream_teardown_count
                res6 = self.send_event_to_active_session(
                    "changeModes", {"resources": [{"resourceID": 1, "transferType": 1, "transferPriority": 500}]}
                )
                time.sleep(1.2)
                r1_t = self._extract_res1((res6.get("ack") or {}).get("ack_body"))
                ok6 = (
                    bool(res6.get("ok"))
                    and r1_t is not None
                    and r1_t.get("entity") == 2
                    and r1_t.get("permanentEntity") == 2
                    and not s.post_take_modes_fight
                    and s.stream_teardown_count > td_before
                )
                record_step(
                    "6. take(1) 拆流不反抢",
                    ok6,
                    f"res1={r1_t}, fight_back={s.post_take_modes_fight}, stream_teardown={s.stream_teardown_count}",
                )
                if not s.connected:
                    return

                # Step 7: re-entry requestUI -> fresh SETUP /1 with higher connId + VideoConfig + IDR
                prev_setup7 = s.stream_setup_count
                prev_conn7 = s.stream_conn_id
                prev_peer7 = self.video_hub.stream_peer
                res7 = self.send_event_to_active_session("requestUI", {"url": ""})
                deadline = time.monotonic() + 2.5
                reentry_ready = False
                reentry_cfg_count = 0
                while time.monotonic() < deadline and s.connected:
                    if s.stream_setup_count > prev_setup7 and s.stream_conn_id > prev_conn7:
                        if (
                            self.video_hub.stream_conn_id == s.stream_conn_id
                            and self.video_hub.stream_peer is not None
                            and self.video_hub.stream_peer != prev_peer7
                        ):
                            current_cfg_count = self.video_hub.video_config_count
                            if current_cfg_count > 0 and self.video_hub.video_frames_rx > 0:
                                reentry_cfg_count = current_cfg_count
                                reentry_ready = self.video_hub.first_frame_has_idr is True
                                break
                    time.sleep(0.08)
                ok7 = bool(res7.get("ok")) and reentry_ready and reentry_cfg_count == 1
                record_step(
                    "7. 退屏重入重建新流",
                    ok7,
                    f"setup_cnt {prev_setup7}->{s.stream_setup_count}, connId {prev_conn7}->{s.stream_conn_id}, "
                    f"peer={prev_peer7}->{self.video_hub.stream_peer}, startup_avcC={reentry_cfg_count}, "
                    f"first_idr={self.video_hub.first_frame_has_idr}, rx={self.video_hub.video_frames_rx}",
                )

                # Step 8: verify no unsupported SETUP /1 (type=130) after RECORD. disableBluetooth is
                # intentionally skipped when the default "preserve BT audio/HFP" switch is on, so only
                # the tunnel probe is asserted.
                deadline8 = time.monotonic() + 2.0
                while time.monotonic() < deadline8 and s.connected:
                    if s.disable_bluetooth_seen:
                        break
                    time.sleep(0.08)
                ok8 = bool(not s.iap2_tunnel_setup_seen)
                record_step(
                    "8. RECORD 后不发 type=130 干扰 /1（disableBluetooth 视保留蓝牙音频设置）",
                    ok8,
                    f"disable_bt={s.disable_bluetooth_seen}, tunnel_130_sent={s.iap2_tunnel_setup_seen}",
                )

                # Step 9: BMW instrument-cluster media -> map switch (altScreen stopUI -> showUI)
                if self.alt_video_hub.active and self.alt_video_hub.video_frames_rx > 0:
                    prev_alt_cid = self.alt_video_hub.stream_conn_id
                    prev_main_rx9 = self.video_hub.video_frames_rx
                    prev_td_cnt9 = s.stream_teardown_count
                    prev_alt_cfg9 = self.alt_video_hub.video_config_count
                    self.send_event_to_active_session("requestUI", {"url": "nowplaying:"})
                    time.sleep(0.25)
                    stop_ack = self.send_event_to_active_session("stopUI", {"uuid": DISPLAY_UUID_ALT_BMW_IC})
                    time.sleep(0.3)
                    quiet_start = self.alt_video_hub.video_frames_rx
                    time.sleep(0.9)
                    paused_alt_rx = self.alt_video_hub.video_frames_rx
                    paused_alt_dec = self.alt_video_hub.decoded_frames
                    paused_alt_active = self.alt_video_hub.active
                    paused_alt_cid = self.alt_video_hub.stream_conn_id
                    paused_td_cnt = s.stream_teardown_count
                    resume_start = time.monotonic()
                    show_ack = self.send_event_to_active_session(
                        "showUI",
                        {
                            "uuid": DISPLAY_UUID_ALT_BMW_IC,
                            "url": "maps:/car/instrumentcluster/map?showETA=yes&showCompass=user",
                        },
                    )
                    time.sleep(0.01)
                    key_ack = self.send_event_to_active_session("forceKeyFrame", {"uuid": DISPLAY_UUID_ALT_BMW_IC})
                    time.sleep(0.25)
                    self.send_event_to_active_session("requestUI", {"url": "maps:"})
                    resumed = False
                    for _ in range(30):
                        if (
                            self.alt_video_hub.active
                            and self.alt_video_hub.stream_conn_id == prev_alt_cid
                            and self.alt_video_hub.video_frames_rx >= paused_alt_rx + 2
                            and self.alt_video_hub.video_config_count > prev_alt_cfg9
                            and self.alt_video_hub.decoded_frames > paused_alt_dec
                            and self.alt_video_hub._last_stats_ts >= resume_start
                            and self.alt_video_hub.all_black is False
                            and self.video_hub.video_frames_rx > prev_main_rx9
                        ):
                            resumed = True
                            break
                        time.sleep(0.1)
                    ok9 = (
                        all(ack.get("ok") for ack in (stop_ack, show_ack, key_ack))
                        and paused_alt_active
                        and paused_alt_rx == quiet_start
                        and paused_alt_cid == prev_alt_cid
                        and paused_td_cnt == prev_td_cnt9 == s.stream_teardown_count
                        and resumed
                        and not self.alt_video_hub.decode_errors
                        and self.video_hub.active
                    )
                    record_step(
                        "9. 仪表盘多媒体切回地图(stopUI保活暂停->showUI+forceKeyFrame同流恢复)无黑屏且主屏不断流",
                        ok9,
                        f"alt_connId {prev_alt_cid}->{self.alt_video_hub.stream_conn_id}, "
                        f"td {prev_td_cnt9}->{s.stream_teardown_count}, "
                        f"alt_cfg {prev_alt_cfg9}->{self.alt_video_hub.video_config_count}, "
                        f"quiet_rx {quiet_start}->{paused_alt_rx}, alt_rx {paused_alt_rx}->{self.alt_video_hub.video_frames_rx}, "
                        f"alt_dec={paused_alt_dec}->{self.alt_video_hub.decoded_frames}, alt_black={self.alt_video_hub.all_black}, "
                        f"main_active={self.video_hub.active}, main_rx {prev_main_rx9}->{self.video_hub.video_frames_rx}",
                    )
                else:
                    record_step(
                        "9. 仪表盘多媒体切回地图(stopUI->showUI)无黑屏且主屏不断流",
                        None,
                        "skipped (altScreen type=111 not active in current mode/settings)",
                    )
            except Exception as exc:
                record_step("scenario_exception", False, f"{type(exc).__name__}: {exc}")
            finally:
                steps = s.scenario_state["steps"]
                failed = len(steps) != 9 or any(step["ok"] is False for step in steps)
                skipped = any(step["ok"] is None for step in steps)
                s.scenario_state["running"] = False
                s.scenario_state["status"] = "fail" if failed else "partial" if skipped else "pass"
                s.scenario_state["ended_utc"] = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
                self._save_session_report(s)
                self._scenario_lock.release()

        threading.Thread(target=worker, daemon=True).start()
        return {"ok": True}

    def _rtsp_server_loop(self, srv: socket.socket) -> None:
        srv.settimeout(1.0)
        while not self.stop_event.is_set():
            try:
                conn, addr = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(
                target=self._run_rtsp_connection,
                args=(conn, f"{addr[0]}:{addr[1]}"),
                daemon=True,
            ).start()

    def _run_rtsp_connection(self, conn: socket.socket, peer: str) -> None:
        try:
            self._handle_rtsp_client(conn, peer)
        except Exception as exc:
            self.log("ERROR", "RTSP_CRASH", f"Handler crashed ({peer}): {type(exc).__name__}: {exc}")
            traceback.print_exc()

    def _promote_rtsp_session(
        self, conn: socket.socket, reader: BufferedTransportReader, peer: str
    ) -> ActiveSessionContext:
        with self.session_lock:
            if self.session.control_sock is not None and self.session.control_sock is not conn:
                try:
                    self.session.control_sock.close()
                except OSError:
                    pass
            if self.session.event_sock is not None:
                try:
                    self.session.event_sock.close()
                except OSError:
                    pass
            self.session_seq += 1
            s = ActiveSessionContext(self.session_seq)
            with self.config_lock:
                s.expected_display_dims = [2736, 800] if self.config["mode"] == "viewareas" else [2732, 794]
            s.connected = True
            s.peer_addr = peer
            s.control_sock = conn
            s.control_reader = reader
            self.session = s

        conn.settimeout(30.0)
        self.video_hub.reset_stream_stats()
        self.alt_video_hub.reset_stream_stats()
        self.audio_hub.reset_session(None, 0)
        self.telephony_hub.reset_session()
        self.log("INFO", "RTSP_CONNECT", f"Session #{s.session_num} connected from {peer}")
        return s

    def _handle_rtsp_client(self, conn: socket.socket, peer: str) -> None:
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        conn.settimeout(5.0)
        reader = BufferedTransportReader(conn)
        s: Optional[ActiveSessionContext] = None

        try:
            while not self.stop_event.is_set():
                try:
                    msg = reader.read_http_message()
                except (EOFError, socket.timeout, OSError):
                    break
                if msg is None:
                    break

                start_line = msg["start_line"]
                if start_line.startswith(("RTSP/", "HTTP/")):
                    self.log("INFO", "RTSP_INBOUND_RSP", start_line)
                    continue

                parts = start_line.split(" ", 2)
                if len(parts) < 3:
                    break
                method, target, proto = parts[0], parts[1], parts[2]
                cseq = msg["headers"].get("cseq")
                ua = msg["headers"].get("user-agent", "")
                path = target
                if "://" in target:
                    after = target.split("://", 1)[1]
                    slash = after.find("/")
                    path = after[slash:] if slash >= 0 else "/"

                # Handle browser or HTTP health probes cleanly without displacing any active CarPlay session.
                if s is None and method == "GET" and path in ("/", "/favicon.ico"):
                    if path == "/favicon.ico":
                        rsp = self._build_rtsp_response(
                            "HTTP/1.1", "204 No Content", cseq, extra_headers=["Connection: close"]
                        )
                    else:
                        web_port = self.ports_bound.get("web", 8765)
                        info_html = (
                            "<!doctype html><html><head><meta charset='utf-8'>"
                            "<title>CarPlay RTSP Port 7000</title></head>"
                            "<body style='font-family:sans-serif;background:#0c1118;color:#e5ecf6;padding:24px;'>"
                            "<h2>TCP 7000 已连通 (CarPlay / AirTunes 450.14 RTSP 端口)</h2>"
                            "<p>该端口仅服务于 CarPlay RTSP/HAP 协议握手；如需查看实时画面与控制面板，请打开 Web 控制台 "
                            f"<a style='color:#38bdf8' href='http://127.0.0.1:{web_port}/'>http://127.0.0.1:{web_port}/</a>。</p>"
                            "</body></html>"
                        ).encode("utf-8")
                        rsp = self._build_rtsp_response(
                            "HTTP/1.1",
                            "200 OK",
                            cseq,
                            "text/html; charset=utf-8",
                            info_html,
                            extra_headers=["Connection: close"],
                        )
                    try:
                        conn.sendall(rsp)
                    except OSError:
                        pass
                    self.log("INFO", "RTSP_HTTP_PROBE", f"Answered browser probe {method} {path} from {peer}")
                    break

                is_carplay_req = (
                    method in ("OPTIONS", "SETUP", "RECORD", "TEARDOWN")
                    or (method == "GET" and path == "/info")
                    or (method == "POST" and path in ("/pair-setup", "/pair-verify", "/auth-setup", "/command", "/feedback"))
                )
                if s is None:
                    if not is_carplay_req:
                        rsp = self._build_rtsp_response(
                            proto if proto.startswith(("RTSP/", "HTTP/")) else "HTTP/1.1",
                            "501 Not Implemented",
                            cseq,
                            extra_headers=["Connection: close"],
                        )
                        try:
                            conn.sendall(rsp)
                        except OSError:
                            pass
                        break
                    s = self._promote_rtsp_session(conn, reader, peer)

                rec_entry: Dict[str, Any] = {
                    "method": method,
                    "path": path,
                    "cseq": cseq,
                    "ua": ua,
                    "hap": reader.hap is not None,
                    "len": len(msg["body"]),
                }
                encrypt_secret: Optional[bytes] = None
                resp_bytes = b""
                setup = plistlib.loads(msg["body"]) if method == "SETUP" and msg["body"] else {}
                streams_list = setup.get("streams") if isinstance(setup.get("streams"), list) else []
                is_alt_screen_setup = any(
                    isinstance(item, dict) and item.get("type") == 111 for item in streams_list
                )

                if method == "OPTIONS":
                    resp_bytes = self._build_rtsp_response(
                        proto,
                        "200 OK",
                        cseq,
                        extra_headers=[
                            "Public: ANNOUNCE, SETUP, RECORD, PAUSE, FLUSH, TEARDOWN, OPTIONS, GET_PARAMETER, SET_PARAMETER, POST, GET"
                        ],
                    )
                elif method == "POST" and path == "/pair-setup":
                    st_line, tlv_resp = self._handle_pair_setup(s, msg["body"])
                    resp_bytes = self._build_rtsp_response(proto, st_line, cseq, "application/octet-stream", tlv_resp)
                elif method == "POST" and path == "/pair-verify":
                    st_line, tlv_resp, secret = self._handle_pair_verify(s, msg["body"])
                    encrypt_secret = secret
                    resp_bytes = self._build_rtsp_response(proto, st_line, cseq, "application/octet-stream", tlv_resp)
                elif method == "POST" and path == "/auth-setup":
                    s.auth_setup_seen = True
                    resp_bytes = self._build_rtsp_response(proto, "200 OK", cseq, "application/octet-stream", b"\x00" * 32)
                elif method == "GET" and path == "/info":
                    s.info_served = True
                    resp_bytes = self._build_rtsp_response(
                        proto, "200 OK", cseq, "application/x-apple-binary-plist", self._info_bplist(s)
                    )
                elif method == "SETUP" and path == "/" and not is_alt_screen_setup:
                    pl = setup
                    s.session_setup_seen = True
                    s.session_uuid = str(pl.get("sessionUUID", ""))
                    if isinstance(pl.get("features"), list):
                        s.client_setup_features = [str(f) for f in pl["features"]]
                    rec_entry["keys"] = sorted(pl.keys())
                    self._audit_setup_plist(s, path, msg, pl)
                    with self.config_lock:
                        mode = self.config["mode"]
                    rsp_dict: Dict[str, Any] = {
                        "eventPort": self.ports_bound["event"],
                        "timingPort": self.ports_bound["timing"],
                        "keepAlivePort": self.ports_bound["keepalive"],
                    }
                    if mode == "viewareas" and "features" in pl:
                        rsp_dict["enabledFeatures"] = list(pl["features"])
                    resp_bytes = self._build_rtsp_response(
                        proto,
                        "200 OK",
                        cseq,
                        "application/x-apple-binary-plist",
                        plistlib.dumps(rsp_dict, fmt=plistlib.FMT_BINARY),
                    )
                    self.log("INFO", "RTSP_SETUP", f"Session SETUP / OK (mode={mode}, keys={rec_entry['keys']})")
                elif method == "SETUP":
                    pl = setup
                    rec_entry["keys"] = sorted(pl.keys())
                    is_iap2_tunnel_setup = any(
                        isinstance(it, dict) and it.get("type") == 130 for it in streams_list
                    )
                    is_telephony_setup = any(
                        isinstance(it, dict)
                        and it.get("type") == 100
                        and it.get("audioType") == "telephony"
                        for it in streams_list
                    )
                    is_mic_input_setup = any(
                        isinstance(it, dict)
                        and it.get("input") is True
                        and it.get("type") in (100, 107)
                        for it in streams_list
                    )
                    is_audio_setup = any(
                        isinstance(it, dict) and it.get("type") == 102 for it in streams_list
                    )
                    if is_iap2_tunnel_setup:
                        resp_bytes = self._handle_iap2_tunnel_setup(s, proto, cseq, pl)
                    elif is_telephony_setup:
                        resp_bytes = self._handle_telephony_setup(s, proto, cseq, pl)
                    elif is_mic_input_setup:
                        resp_bytes = self._handle_mic_input_setup(s, proto, cseq, pl)
                    elif is_audio_setup:
                        resp_bytes = self._handle_audio_setup(s, proto, cseq, pl)
                    elif is_alt_screen_setup:
                        resp_bytes = self._handle_alt_screen_setup(s, proto, cseq, pl)
                    else:
                        self._audit_setup_plist(s, path, msg, pl)
                        with self.config_lock:
                            omit_id = self.config["omit_echo_conn_id"]
                            strict_reject = bool(self.config.get("strict_reject_nonstandard", False))

                        if strict_reject and "streams" in pl and "screenStreams" in pl:
                            s.strict_rejected_setup.append(path)
                            rec_entry["rejected"] = "400_dual_keys"
                            self.log("WARN", "STRICT_REJECT", f"Rejected SETUP {path}: non-standard dual keys (streams + screenStreams)")
                            resp_bytes = self._build_rtsp_response(proto, "400 Bad Request", cseq)
                        else:
                            s.stream_setup_seen = True
                            s.stream_setup_count += 1
                            has_dual_keys = "streams" in pl and "screenStreams" in pl
                            has_dual_uuid = any(
                                isinstance(it, dict) and "uuid" in it and "displayUUID" in it
                                for sk in ("streams", "screenStreams")
                                for it in (pl.get(sk) if isinstance(pl.get(sk), list) else [])
                            )
                            s.accepted_setup_clean = not (has_dual_keys or has_dual_uuid)

                            conn_id = 1
                            stream_type = 110
                            for sk in ("streams", "screenStreams"):
                                if isinstance(pl.get(sk), list) and pl[sk]:
                                    first = pl[sk][0]
                                    if isinstance(first, dict):
                                        conn_id = int(first.get("streamConnectionID", conn_id))
                                        stream_type = int(first.get("type", stream_type))
                                        break
                            if conn_id in s.seen_stream_conn_ids:
                                s.reused_stream_conn_id = True
                                finding = (
                                    f"SETUP {path}: reused streamConnectionID={conn_id} across same-session re-entry "
                                    "(DataStream-Salt nonce reuse risk)"
                                )
                                if finding not in s.protocol_findings:
                                    s.protocol_findings.append(finding)
                            s.seen_stream_conn_ids.append(conn_id)
                            s.stream_conn_id = conn_id

                            stream_desc: Dict[str, Any] = {"type": stream_type, "dataPort": self.ports_bound["data"]}
                            if not omit_id:
                                stream_desc["streamConnectionID"] = conn_id
                            rsp_dict = {"streams": [stream_desc]}
                            resp_bytes = self._build_rtsp_response(
                                proto,
                                "200 OK",
                                cseq,
                                "application/x-apple-binary-plist",
                                plistlib.dumps(rsp_dict, fmt=plistlib.FMT_BINARY),
                            )
                            self.log("INFO", "RTSP_SETUP_STREAM", f"Stream SETUP {path} OK -> dataPort={self.ports_bound['data']} connId={conn_id} omitId={omit_id}")
                elif method == "RECORD":
                    s.record_seen = True
                    resp_bytes = self._build_rtsp_response(proto, "200 OK", cseq)
                    s.rtsp_history.append(rec_entry)
                    with s.control_write_lock:
                        reader.write_all(resp_bytes)
                    self.log("INFO", "RTSP_RECORD", "RECORD 200 OK")
                    self._trigger_auto_events(s)
                    continue
                elif method == "POST" and path == "/command":
                    pl = plistlib.loads(msg["body"]) if msg["body"] else {}
                    cmd_type = pl.get("type")
                    rec_entry["command_type"] = cmd_type
                    s.client_commands.append({
                        "ts_mono": time.monotonic(),
                        "type": cmd_type,
                        "params": pl.get("params"),
                    })
                    if cmd_type == "disableBluetooth":
                        s.disable_bluetooth_seen = True
                        self.log("INFO", "RTSP_DISABLE_BLUETOOTH", "Client POST /command disableBluetooth received")
                    elif cmd_type == "suggestUI":
                        with self.config_lock:
                            auto_ev = bool(self.config.get("auto_events", True))
                        if auto_ev:
                            threading.Thread(
                                target=self.send_event_to_active_session,
                                args=("showUI", {"url": "maps:/car/instrumentcluster/map?showETA=yes&showCompass=user"}),
                                daemon=True,
                            ).start()
                    elif cmd_type == "hidSetInputMode":
                        p_obj = pl.get("params")
                        if isinstance(p_obj, dict) and "hidInputMode" in p_obj:
                            try:
                                s.hid_input_mode_seen = int(p_obj["hidInputMode"])
                            except (TypeError, ValueError):
                                pass
                    elif cmd_type == "iAPSendMessage":
                        p_obj = pl.get("params")
                        if isinstance(p_obj, dict) and isinstance(p_obj.get("data"), (bytes, bytearray)):
                            self._record_iap2_hud_message(s, bytes(p_obj["data"]))
                    if cmd_type == "modesChanged" and s.take_1_sent_mono is not None:
                        p_obj = pl.get("params")
                        if isinstance(p_obj, dict):
                            for r in p_obj.get("resources") or []:
                                if isinstance(r, dict) and r.get("resourceID") == 1 and r.get("entity") == 1:
                                    s.post_take_modes_fight = True
                                    finding = "POST /command modesChanged: client fought back with resourceID=1 entity=1 after server take(1)"
                                    if finding not in s.protocol_findings:
                                        s.protocol_findings.append(finding)
                    self.log("INFO", "RTSP_COMMAND", f"Client POST /command type={cmd_type}")
                    resp_bytes = self._build_rtsp_response(
                        proto, "200 OK", cseq, "application/x-apple-binary-plist", plistlib.dumps({}, fmt=plistlib.FMT_BINARY)
                    )
                elif method == "POST" and path == "/feedback":
                    fb_streams: List[Dict[str, Any]] = []
                    fb_stats: Dict[str, Any] = {}
                    main_conn = getattr(s, "video_stream_conn_id", None)
                    if main_conn:
                        main_fps = float(round(getattr(s, "video_fps", 0.0) or 0.0, 2))
                        fb_streams.append(
                            {
                                "type": 110,
                                "streamConnectionID": int(main_conn),
                                "rfps": main_fps,
                                "ltnc": 12.0,
                            }
                        )
                        fb_stats[str(int(main_conn))] = {
                            "stty": 110,
                            "type": 110,
                            "rfps": main_fps,
                            "ltnc": 12.0,
                        }
                    alt_conn = getattr(s, "alt_stream_conn_id", None)
                    if alt_conn and self._active_alt_data_sock is not None:
                        alt_fps = float(round(getattr(s, "alt_video_fps", 0.0) or 0.0, 2))
                        fb_streams.append(
                            {
                                "type": 111,
                                "streamConnectionID": int(alt_conn),
                                "uuid": DISPLAY_UUID_ALT_BMW_IC,
                                "rfps": alt_fps,
                                "ltnc": 15.0,
                            }
                        )
                        fb_stats[str(int(alt_conn))] = {
                            "stty": 111,
                            "type": 111,
                            "uuid": DISPLAY_UUID_ALT_BMW_IC,
                            "rfps": alt_fps,
                            "ltnc": 15.0,
                        }
                    fb_payload: Dict[str, Any] = {}
                    if fb_streams:
                        fb_payload["streams"] = fb_streams
                        fb_payload["statsDictionary"] = fb_stats
                    resp_bytes = self._build_rtsp_response(
                        proto,
                        "200 OK",
                        cseq,
                        "application/x-apple-binary-plist",
                        plistlib.dumps(fb_payload, fmt=plistlib.FMT_BINARY),
                    )
                elif method == "TEARDOWN":
                    td_pl = None
                    if msg["body"]:
                        try:
                            td_pl = plistlib.loads(msg["body"])
                        except Exception:
                            td_pl = None
                    is_stream_teardown = isinstance(td_pl, dict) and isinstance(td_pl.get("streams"), list)
                    resp_bytes = self._build_rtsp_response(proto, "200 OK", cseq)
                    if is_stream_teardown:
                        td_streams = td_pl.get("streams") or []
                        rec_entry["stream_teardown"] = td_streams
                        s.stream_teardown_count += 1
                        s.rtsp_history.append(rec_entry)
                        td_types = {
                            it.get("type") for it in td_streams if isinstance(it, dict)
                        }
                        is_mic_teardown = bool(td_types & {100, 107})
                        is_audio_teardown = 102 in td_types
                        if is_mic_teardown:
                            mic_ev = getattr(s, "mic_stop_event", None)
                            if mic_ev is not None:
                                mic_ev.set()
                            tel_ev = getattr(s, "telephony_stop_event", None)
                            if tel_ev is not None:
                                tel_ev.set()
                            if 100 in td_types:
                                self.telephony_hub.teardown()
                        # Only close the data socket that the TEARDOWN actually targets: type=111 is
                        # the altScreen cluster stream, type=102 is MainHighAudio, type=100/107 are
                        # telephony/mic UDP, and type=110 (or unlabelled) is main screen video.
                        with s.control_write_lock:
                            try:
                                reader.write_all(resp_bytes)
                            except OSError:
                                pass
                        self.log("INFO", "RTSP_STREAM_TEARDOWN", f"Session #{s.session_num} stream TEARDOWN #{s.stream_teardown_count} ({td_streams}) -> keep session open")
                        if is_audio_teardown:
                            with self._audio_lock:
                                if self._active_audio_sock is not None:
                                    try:
                                        self._active_audio_sock.close()
                                    except OSError:
                                        pass
                                    self._active_audio_sock = None
                        is_main_video_teardown = (
                            110 in td_types
                            or not td_types
                            or bool(td_types - {100, 102, 107, 111, 130})
                        )
                        if is_main_video_teardown:
                            with self._data_lock:
                                if self._active_data_sock is not None:
                                    try:
                                        self._active_data_sock.close()
                                    except OSError:
                                        pass
                                    self._active_data_sock = None
                        if 111 in td_types:
                            with self._alt_data_lock:
                                if self._active_alt_data_sock is not None:
                                    try:
                                        self._active_alt_data_sock.close()
                                    except OSError:
                                        pass
                                    self._active_alt_data_sock = None
                        continue
                    s.teardown_received = True
                    s.rtsp_history.append(rec_entry)
                    with s.control_write_lock:
                        try:
                            reader.write_all(resp_bytes)
                        except OSError:
                            pass
                    self.log("INFO", "RTSP_TEARDOWN", f"Session #{s.session_num} TEARDOWN received")
                    break
                else:
                    close_http = proto.startswith("HTTP/")
                    resp_bytes = self._build_rtsp_response(
                        proto,
                        "501 Not Implemented",
                        cseq,
                        extra_headers=["Connection: close"] if close_http else None,
                    )

                s.rtsp_history.append(rec_entry)
                with s.control_write_lock:
                    reader.write_all(resp_bytes)

                if method not in ("OPTIONS", "GET", "POST", "SETUP", "RECORD", "TEARDOWN") and proto.startswith("HTTP/"):
                    break

                if encrypt_secret is not None:
                    ctrl_read = hkdf_sha512(encrypt_secret, b"Control-Salt", b"Control-Write-Encryption-Key", 32)
                    ctrl_write = hkdf_sha512(encrypt_secret, b"Control-Salt", b"Control-Read-Encryption-Key", 32)
                    reader.enable_hap(HapEncryptedTransport(conn, ctrl_read, ctrl_write, "Control"))
                    s.control_encrypted = True
        finally:
            try:
                conn.close()
            except OSError:
                pass
            if s is not None:
                s.connected = False
                s.ended_utc = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
                with self.session_lock:
                    is_current = self.session is s
                if is_current:
                    self._save_session_report(s)
                self.log("INFO", "RTSP_DISCONNECT", f"Session #{s.session_num} ended (still listening for next run)")

    def _event_server_loop(self, srv: socket.socket) -> None:
        srv.settimeout(1.0)
        while not self.stop_event.is_set():
            try:
                conn, addr = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            conn.settimeout(5.0)
            with self.session_lock:
                s = self.session
            with s.event_lock:
                if s.event_sock is not None:
                    try:
                        s.event_sock.close()
                    except OSError:
                        pass
                s.event_sock = conn
                if s.hap_shared_secret is not None:
                    k_r = hkdf_sha512(s.hap_shared_secret, b"Events-Salt", b"Events-Write-Encryption-Key", 32)
                    k_w = hkdf_sha512(s.hap_shared_secret, b"Events-Salt", b"Events-Read-Encryption-Key", 32)
                    with self.config_lock:
                        if self.config["events_key_dir"] == "swapped":
                            k_r, k_w = k_w, k_r
                    s.event_hap = HapEncryptedTransport(conn, k_r, k_w, "Events")
                else:
                    s.event_hap = None
            self.log("INFO", "EVENT_CONNECT", f"Event channel connected from {addr[0]}:{addr[1]} (hap={s.event_hap is not None})")

    def _data_server_loop(self, srv: socket.socket) -> None:
        srv.settimeout(1.0)
        while not self.stop_event.is_set():
            try:
                conn, addr = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(
                target=self._handle_data_client,
                args=(conn, f"{addr[0]}:{addr[1]}"),
                daemon=True,
            ).start()

    def _alt_data_server_loop(self, srv: socket.socket) -> None:
        srv.settimeout(1.0)
        while not self.stop_event.is_set():
            try:
                conn, addr = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(
                target=self._handle_alt_data_client,
                args=(conn, f"{addr[0]}:{addr[1]}"),
                daemon=True,
            ).start()

    def _handle_data_client(self, conn: socket.socket, peer: str) -> None:
        with self.session_lock:
            s = self.session
            shared_secret = s.hap_shared_secret if s.pair_verify_ok else None
            conn_id = s.stream_conn_id or 1
            is_hevc = "hevc" in (s.client_setup_features or [])
        self._handle_video_client(
            conn=conn,
            peer=peer,
            s=s,
            shared_secret=shared_secret,
            conn_id=conn_id,
            is_hevc=is_hevc,
            hub=self.video_hub,
            h264_path=self.latest_h264_path,
            sock_lock=self._data_lock,
            sock_attr="_active_data_sock",
            log_prefix="VIDEO",
        )

    def _handle_alt_data_client(self, conn: socket.socket, peer: str) -> None:
        with self.session_lock:
            s = self.session
            shared_secret = s.hap_shared_secret if s.pair_verify_ok else None
            conn_id = getattr(s, "alt_stream_conn_id", 201) or 201
            is_hevc = False
        self._handle_video_client(
            conn=conn,
            peer=peer,
            s=s,
            shared_secret=shared_secret,
            conn_id=conn_id,
            is_hevc=is_hevc,
            hub=self.alt_video_hub,
            h264_path=self.latest_alt_h264_path,
            sock_lock=self._alt_data_lock,
            sock_attr="_active_alt_data_sock",
            log_prefix="ALT_VIDEO",
        )

    def _handle_video_client(
        self,
        conn: socket.socket,
        peer: str,
        s: ActiveSessionContext,
        shared_secret: Optional[bytes],
        conn_id: int,
        is_hevc: bool,
        hub: LiveVideoHub,
        h264_path: Path,
        sock_lock: threading.Lock,
        sock_attr: str,
        log_prefix: str,
    ) -> None:
        conn.settimeout(3.0)
        aead: Optional[ChaCha20Poly1305] = None
        if shared_secret is not None:
            salt = f"DataStream-Salt{conn_id}".encode("ascii")
            key = hkdf_sha512(shared_secret, salt, b"DataStream-Output-Encryption-Key", 32)
            aead = ChaCha20Poly1305(key)
        self.log("INFO", f"{log_prefix}_TCP_CONNECT", f"DataStream connected from {peer} (connId={conn_id}, aead={aead is not None})")
        with sock_lock:
            prev_sock = getattr(self, sock_attr, None)
            if prev_sock is not None:
                try:
                    prev_sock.close()
                except OSError:
                    pass
            setattr(self, sock_attr, conn)
            hub.reset_stream_stats()
        with hub.cond:
            hub.encrypted = aead is not None
            hub.stream_conn_id = conn_id
            hub.stream_peer = peer
        h264_fh = open(h264_path, "wb")
        codec_ctx: Optional[av.CodecContext] = None
        sps_pps_annexb = b""
        sent_sps_pps_to_decoder = False
        nal_size_len = 4
        frame_counter = 0

        try:
            while not self.stop_event.is_set():
                with sock_lock:
                    if getattr(self, sock_attr, None) is not conn:
                        break
                try:
                    hdr = recv_exact(conn, 128)
                except socket.timeout:
                    continue
                except (EOFError, OSError):
                    break

                body_size, opcode, sp0, sp1, sp2 = struct.unpack("<IB3B", hdr[:8])
                if body_size > 8 * 1024 * 1024:
                    with hub.cond:
                        hub.stream_errors.append(f"Payload too big: {body_size}")
                    break
                body = recv_exact(conn, body_size) if body_size > 0 else b""
                with sock_lock:
                    if getattr(self, sock_attr, None) is not conn:
                        break
                with hub.cond:
                    hub.wire_bytes += 128 + body_size

                if opcode == 1:  # VideoConfig
                    w_f32, h_f32 = struct.unpack("<ff", hdr[16:24])
                    cfg_dims = [int(round(w_f32)), int(round(h_f32))]
                    body_is_hevc = (len(body) >= 8 and body[4:8] == b"hvc1") or (
                        is_hevc and (len(body) < 1 or body[0] != 1 or len(body) >= 23 and body.find(b"hvcC", 80) >= 0)
                    )
                    if body_is_hevc or (len(body) >= 94 and body[4:8] == b"hvc1"):
                        try:
                            hvcc_info = parse_hvc1_or_hvcc_record(body)
                        except Exception as exc:
                            with hub.cond:
                                hub.stream_errors.append(f"hvcC parse error: {exc}")
                            continue
                        is_hevc = True
                        nal_size_len = hvcc_info["nalSizeLen"]
                        annexb = bytearray()
                        for n in hvcc_info["paramNals"]:
                            annexb.extend(b"\x00\x00\x00\x01" + n)
                        sps_pps_annexb = bytes(annexb)

                        if codec_ctx is None or codec_ctx.name != "hevc":
                            h264_fh.write(sps_pps_annexb)
                            codec_ctx = av.CodecContext.create("hevc", "r")
                            try:
                                codec_ctx.decode(av.Packet(sps_pps_annexb))
                                sent_sps_pps_to_decoder = True
                            except Exception:
                                sent_sps_pps_to_decoder = False

                        with hub.cond:
                            hub.codec = "hevc"
                            hub.video_config_count += 1
                            hub.video_config_dims = cfg_dims
                            hub.video_config_flags = sp1
                            hub.profile = hvcc_info["profileIndication"]
                            hub.level = hvcc_info["levelIndication"]
                            if hvcc_info["dims"]:
                                hub.sps_dims = hvcc_info["dims"]
                            if hub.video_config_count > 1:
                                hub.stream_warnings.append(
                                    f"Duplicate mid-stream VideoConfig (hvcC #{hub.video_config_count})"
                                )
                            if aead is not None and sp1 != 0x04:
                                hub.stream_warnings.append(
                                    f"Encrypted VideoConfig missing flags=0x04 (got 0x{sp1:02x})"
                                )
                            if hub.sps_dims and hub.sps_dims != cfg_dims:
                                hub.stream_warnings.append(
                                    f"hvcC dims {hub.sps_dims} != VideoConfig dims {cfg_dims}"
                                )
                        self.log(
                            "INFO",
                            f"{log_prefix}_CONFIG",
                            f"peer={peer} connId={conn_id} hvc1/hvcC #{hub.video_config_count}: "
                            f"{cfg_dims[0]}x{cfg_dims[1]} flags=0x{sp1:02x} "
                            f"profile={hvcc_info['profileIndication']} level={hvcc_info['levelIndication']}",
                        )
                    else:
                        try:
                            avcc_info = parse_avcc_record(body)
                        except Exception as exc:
                            with hub.cond:
                                hub.stream_errors.append(f"avcC parse error: {exc}")
                            continue

                        is_hevc = False
                        nal_size_len = avcc_info["nalSizeLen"]
                        annexb = bytearray()
                        for n in avcc_info["spsList"]:
                            annexb.extend(b"\x00\x00\x00\x01" + n)
                        for n in avcc_info["ppsList"]:
                            annexb.extend(b"\x00\x00\x00\x01" + n)
                        sps_pps_annexb = bytes(annexb)

                        if codec_ctx is None or codec_ctx.name != "h264":
                            h264_fh.write(sps_pps_annexb)
                            codec_ctx = av.CodecContext.create("h264", "r")
                            try:
                                codec_ctx.decode(av.Packet(sps_pps_annexb))
                                sent_sps_pps_to_decoder = True
                            except Exception:
                                sent_sps_pps_to_decoder = False

                        with hub.cond:
                            hub.codec = "h264"
                            hub.video_config_count += 1
                            hub.video_config_dims = cfg_dims
                            hub.video_config_flags = sp1
                            hub.profile = avcc_info["profileIndication"]
                            hub.level = avcc_info["levelIndication"]
                            if avcc_info["spsParsed"]:
                                sps0 = avcc_info["spsParsed"][0]
                                hub.sps_dims = [sps0["width"], sps0["height"]]
                            # Since v0.8.13 the app intentionally refreshes the altScreen VideoConfig on
                            # every cluster forceKeyFrame, so repeats on the alt hub are not warnings.
                            if hub.video_config_count > 1 and hub is not self.alt_video_hub:
                                hub.stream_warnings.append(
                                    f"Duplicate mid-stream VideoConfig (avcC #{hub.video_config_count})"
                                )
                            if aead is not None and sp1 != 0x04:
                                hub.stream_warnings.append(
                                    f"Encrypted VideoConfig missing flags=0x04 (got 0x{sp1:02x})"
                                )
                            if hub.sps_dims and hub.sps_dims != cfg_dims:
                                hub.stream_warnings.append(
                                    f"SPS dims {hub.sps_dims} != VideoConfig dims {cfg_dims}"
                                )
                        self.log(
                            "INFO",
                            f"{log_prefix}_CONFIG",
                            f"peer={peer} connId={conn_id} avcC #{hub.video_config_count}: "
                            f"{cfg_dims[0]}x{cfg_dims[1]} flags=0x{sp1:02x} "
                            f"profile={avcc_info['profileIndication']} level={avcc_info['levelIndication']}",
                        )

                elif opcode == 0:  # VideoFrame
                    frame_ts = struct.unpack("<Q", hdr[8:16])[0]
                    if aead is not None:
                        if len(body) <= 16:
                            with hub.cond:
                                hub.stream_errors.append(f"Short encrypted frame {len(body)}B")
                            break
                        nonce = encode_hap_nonce(frame_counter)
                        try:
                            plain = aead.decrypt(nonce, body, hdr)
                        except Exception as exc:
                            with hub.cond:
                                hub.stream_errors.append(f"AEAD decrypt fail ctr={frame_counter}: {type(exc).__name__}")
                            self.log("ERROR", f"{log_prefix}_DECRYPT", f"AEAD tag failure at frame ctr={frame_counter}")
                            break
                        frame_counter += 1
                    else:
                        plain = body

                    pos = 0
                    au_annexb = bytearray()
                    frame_nal_types: set[str] = set()
                    if nal_size_len != 4:
                        break
                    while pos + 4 <= len(plain):
                        nl = struct.unpack(">I", plain[pos : pos + 4])[0]
                        pos += 4
                        if nl <= 0 or pos + nl > len(plain):
                            with hub.cond:
                                hub.stream_errors.append(f"Corrupt AVCC NALU len={nl}")
                            break
                        nal = plain[pos : pos + nl]
                        pos += nl
                        nt = str((nal[0] >> 1) & 0x3F) if is_hevc else str(nal[0] & 0x1F)
                        frame_nal_types.add(nt)
                        with hub.cond:
                            hub.nal_type_counts[nt] = hub.nal_type_counts.get(nt, 0) + 1
                        au_annexb.extend(b"\x00\x00\x00\x01" + nal)

                    with hub.cond:
                        if hub.last_frame_ts is not None and frame_ts < hub.last_frame_ts:
                            hub.non_monotonic_ts_count += 1
                        hub.last_frame_ts = frame_ts
                        if hub.video_frames_rx == 0:
                            if is_hevc:
                                hub.first_frame_has_idr = any(
                                    t in frame_nal_types for t in ("19", "20", "21")
                                )
                            else:
                                hub.first_frame_has_idr = "5" in frame_nal_types
                        hub.video_frames_rx += 1
                        hub.nonce_counter = frame_counter
                        hub.plain_bytes += len(plain)

                    if au_annexb:
                        h264_fh.write(au_annexb)
                        if codec_ctx is None:
                            codec_name = "hevc" if is_hevc else "h264"
                            codec_ctx = av.CodecContext.create(codec_name, "r")
                            with hub.cond:
                                hub.codec = codec_name
                        pkt_bytes = bytes(au_annexb)
                        if not sent_sps_pps_to_decoder and sps_pps_annexb:
                            pkt_bytes = sps_pps_annexb + pkt_bytes
                            sent_sps_pps_to_decoder = True
                        try:
                            for dec_frame in codec_ctx.decode(av.Packet(pkt_bytes)):
                                with hub.cond:
                                    if hub.sps_dims is None:
                                        hub.sps_dims = [dec_frame.width, dec_frame.height]
                                hub.publish_decoded_frame(dec_frame, 128 + body_size)
                        except Exception as exc:
                            with hub.cond:
                                hub.decode_errors.append(f"{type(exc).__name__}: {exc}")

                elif opcode == 2:
                    with hub.cond:
                        hub.keepalive_count += 1
                elif opcode == 5:
                    try:
                        stats = plistlib.loads(body)
                    except Exception:
                        stats = None
                    with hub.cond:
                        hub.keepalive_with_body_count += 1
                        if isinstance(stats, dict):
                            hub.latest_sender_stats = stats
        finally:
            h264_fh.flush()
            h264_fh.close()
            try:
                conn.close()
            except OSError:
                pass
            with sock_lock:
                if getattr(self, sock_attr, None) is conn:
                    setattr(self, sock_attr, None)
            if log_prefix == "VIDEO":
                self._save_session_report(s)
            self.log("INFO", f"{log_prefix}_TCP_CLOSE", f"Stream closed (rx_frames={hub.video_frames_rx}, decoded={hub.decoded_frames})")

    def _handle_alt_screen_setup(self, s: ActiveSessionContext, proto: str, cseq: Any, pl: Dict[str, Any]) -> bytes:
        conn_id = 201
        disp_uuid = ""
        for item in pl.get("streams") or []:
            if isinstance(item, dict) and item.get("type") == 111:
                try:
                    conn_id = int(item.get("streamConnectionID", conn_id))
                except (TypeError, ValueError):
                    pass
                disp_uuid = str(item.get("uuid", "") or "")
                break
        alt_port = int(self.ports_bound.get("alt_data") or getattr(self.args, "alt_data_port", 6031))
        s.alt_stream_conn_id = conn_id
        with self.alt_video_hub.cond:
            self.alt_video_hub.stream_conn_id = conn_id
        rsp_dict = {
            "streams": [
                {
                    "type": 111,
                    "dataPort": alt_port,
                    "streamConnectionID": conn_id,
                }
            ]
        }
        self.log(
            "INFO",
            "RTSP_ALT_SCREEN_SETUP",
            f"Stream SETUP type=111 (altScreen uuid={disp_uuid}) -> dataPort={alt_port} connId={conn_id}",
        )
        return self._build_rtsp_response(
            proto,
            "200 OK",
            cseq,
            "application/x-apple-binary-plist",
            plistlib.dumps(rsp_dict, fmt=plistlib.FMT_BINARY),
        )

    def _handle_audio_setup(self, s: ActiveSessionContext, proto: str, cseq: Any, pl: Dict[str, Any]) -> bytes:
        shk: Optional[bytes] = None
        conn_id = 2
        audio_fmt = 0x00800000
        for item in pl.get("streams") or []:
            if isinstance(item, dict) and item.get("type") == 102:
                raw_shk = item.get("shk")
                if isinstance(raw_shk, (bytes, bytearray)):
                    shk = bytes(raw_shk)
                try:
                    conn_id = int(item.get("streamConnectionID", conn_id))
                except (TypeError, ValueError):
                    pass
                try:
                    audio_fmt = int(item.get("audioFormat", audio_fmt))
                except (TypeError, ValueError):
                    pass
                break

        audio_port = int(self.ports_bound.get("audio") or getattr(self.args, "audio_port", 6040))
        s.audio_setup_seen = True
        s.audio_stream_conn_id = conn_id
        s.audio_shk = shk
        s.audio_data_port = audio_port
        self.audio_hub.reset_session(shk=shk, stream_conn_id=conn_id)
        if not shk or len(shk) != 32:
            finding = f"SETUP MainHighAudio(type=102): expected 32B shk, got {0 if not shk else len(shk)}B"
            if finding not in s.protocol_findings:
                s.protocol_findings.append(finding)

        rsp_dict = {
            "streams": [
                {
                    "type": 102,
                    "dataPort": audio_port,
                    "streamConnectionID": conn_id,
                }
            ]
        }
        self.log(
            "INFO",
            "RTSP_AUDIO_SETUP",
            f"Stream SETUP type=102 (MainHighAudio fmt=0x{audio_fmt:x}) -> dataPort={audio_port} connId={conn_id} shkLen={0 if not shk else len(shk)}",
        )
        return self._build_rtsp_response(
            proto,
            "200 OK",
            cseq,
            "application/x-apple-binary-plist",
            plistlib.dumps(rsp_dict, fmt=plistlib.FMT_BINARY),
        )

    def _handle_telephony_setup(
        self, s: ActiveSessionContext, proto: str, cseq: Any, pl: Dict[str, Any]
    ) -> bytes:
        conn_id = 501
        audio_fmt = 0x10000000
        spf = 320
        sr = 16000
        ct = 8
        client_data_port = 0
        client_control_port = 0
        for item in pl.get("streams") or []:
            if isinstance(item, dict) and item.get("type") == 100 and item.get("audioType") == "telephony":
                for key, target in (
                    ("streamConnectionID", "conn_id"),
                    ("audioFormat", "audio_fmt"),
                    ("spf", "spf"),
                    ("sr", "sr"),
                    ("ct", "ct"),
                    ("dataPort", "client_data_port"),
                    ("controlPort", "client_control_port"),
                ):
                    try:
                        if key in item and item[key] is not None:
                            val = int(item[key])
                            if target == "conn_id":
                                conn_id = val
                            elif target == "audio_fmt":
                                audio_fmt = val
                            elif target == "spf":
                                spf = val
                            elif target == "sr":
                                sr = val
                            elif target == "ct":
                                ct = val
                            elif target == "client_data_port":
                                client_data_port = val
                            elif target == "client_control_port":
                                client_control_port = val
                    except (TypeError, ValueError):
                        pass
                break

        prev_ev = getattr(s, "telephony_stop_event", None)
        if prev_ev is not None:
            prev_ev.set()

        tel_port = int(self.ports_bound.get("telephony") or getattr(self.args, "telephony_port", 6050))
        tel_ctrl_port = int(
            self.ports_bound.get("telephony_control") or getattr(self.args, "telephony_control_port", 6051)
        )
        client_ip = (s.peer_addr.split(":")[0] if ":" in s.peer_addr else s.peer_addr).strip() or "127.0.0.1"
        armed = self.telephony_hub.arm(
            shared_secret=s.hap_shared_secret,
            stream_conn_id=conn_id,
            audio_format=audio_fmt,
            sample_rate=sr,
            spf=spf,
            ct=ct,
            client_ip=client_ip,
            client_data_port=client_data_port,
            client_control_port=client_control_port,
        )
        s.telephony_setup_seen = True
        s.telephony_stream_conn_id = conn_id
        s.telephony_data_port = tel_port
        s.telephony_control_port = tel_ctrl_port

        stop_ev = threading.Event()
        s.telephony_stop_event = stop_ev

        if armed:
            def _telephony_ul_worker() -> None:
                is_pcm = (ct == 1) or bool((audio_fmt & 0x10) or (audio_fmt & 0x40))
                samples_per_pkt = spf if spf > 0 else (sr // 50)
                frame_bytes = (b"\x00" * (samples_per_pkt * 2)) if is_pcm else b"\xb8\xff\xfe"
                seq = 1
                nonce_val = 1
                rtp_ts = 0
                while not stop_ev.is_set() and not self.stop_event.is_set():
                    sock = self._telephony_udp_sock
                    target = self.telephony_hub.get_uplink_target()
                    if sock is not None and target is not None:
                        wire = self.telephony_hub.build_uplink_packet(seq, rtp_ts, nonce_val, frame_bytes)
                        if wire is not None:
                            try:
                                sock.sendto(wire, target)
                                self.telephony_hub.record_uplink_tx(len(wire))
                            except OSError as exc:
                                self.telephony_hub.record_uplink_error(f"UL sendto {target}: {exc}")
                            seq = (seq + 1) & 0xFFFF
                            nonce_val += 1
                            rtp_ts = (rtp_ts + samples_per_pkt) & 0xFFFFFFFF
                    stop_ev.wait(0.02)

            threading.Thread(
                target=_telephony_ul_worker,
                daemon=True,
                name=f"telephony-ul-{conn_id}",
            ).start()

        rsp_dict = {
            "streams": [
                {
                    "type": 100,
                    "audioType": "telephony",
                    "streamConnectionID": conn_id,
                    "dataPort": tel_port,
                    "controlPort": tel_ctrl_port,
                    "status": 0,
                }
            ]
        }
        self.log(
            "INFO",
            "RTSP_TELEPHONY_SETUP",
            f"Stream SETUP type=100 (telephony fmt=0x{audio_fmt:x} sr={sr} spf={spf} ct={ct}) "
            f"-> dataPort={tel_port} controlPort={tel_ctrl_port} connId={conn_id} "
            f"client={client_ip}:{client_data_port} armed={armed}",
        )
        return self._build_rtsp_response(
            proto,
            "200 OK",
            cseq,
            "application/x-apple-binary-plist",
            plistlib.dumps(rsp_dict, fmt=plistlib.FMT_BINARY),
        )

    def _telephony_udp_loop(self, sock: socket.socket) -> None:
        sock.settimeout(1.0)
        while not self.stop_event.is_set():
            try:
                data, addr = sock.recvfrom(4096)
            except socket.timeout:
                continue
            except ConnectionResetError:
                # Windows surfaces an earlier sendto() ICMP port-unreachable as WSAECONNRESET on
                # the next recvfrom(). The uplink worker shares this socket, so a closed phone
                # port used to kill this receive loop permanently. Keep listening.
                continue
            except OSError:
                break
            if data:
                try:
                    self.telephony_hub.process_downlink_packet(data, addr)
                except Exception as exc:
                    self.log("WARN", "TELEPHONY_DL_DECODE_ERR", f"{type(exc).__name__}: {exc}")

    def _telephony_ctrl_udp_loop(self, sock: socket.socket) -> None:
        sock.settimeout(1.0)
        while not self.stop_event.is_set():
            try:
                data, addr = sock.recvfrom(1024)
            except socket.timeout:
                continue
            except OSError:
                break
            if data:
                self.telephony_hub.process_rtcp_sync(data, addr)

    def _handle_mic_input_setup(
        self, s: ActiveSessionContext, proto: str, cseq: Any, pl: Dict[str, Any]
    ) -> bytes:
        stype = 100
        conn_id = 107
        audio_fmt = 0x10
        client_data_port = 0
        spf = 320
        for item in pl.get("streams") or []:
            if isinstance(item, dict) and item.get("input") is True and item.get("type") in (100, 107):
                try:
                    stype = int(item.get("type", stype))
                except (TypeError, ValueError):
                    pass
                try:
                    conn_id = int(item.get("streamConnectionID", conn_id))
                except (TypeError, ValueError):
                    pass
                try:
                    audio_fmt = int(item.get("audioFormat", audio_fmt))
                except (TypeError, ValueError):
                    pass
                try:
                    client_data_port = int(item.get("dataPort", 0))
                except (TypeError, ValueError):
                    pass
                try:
                    spf = int(item.get("spf", spf))
                except (TypeError, ValueError):
                    pass
                break

        prev_ev = getattr(s, "mic_stop_event", None)
        if prev_ev is not None:
            prev_ev.set()

        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.bind(("0.0.0.0", 0))
        sender_port = sock.getsockname()[1]

        stop_ev = threading.Event()
        s.mic_stop_event = stop_ev
        shared_secret = s.hap_shared_secret
        client_ip = (s.peer_addr.split(":")[0] if ":" in s.peer_addr else s.peer_addr).strip() or "127.0.0.1"

        self.log(
            "INFO",
            "MIC_INPUT_SETUP",
            f"Stream SETUP mic type={stype} fmt=0x{audio_fmt:x} spf={spf} clientPort={client_data_port} senderPort={sender_port} connId={conn_id}",
        )

        def _mic_tx_worker() -> None:
            import math

            sent = 0
            try:
                if not shared_secret or client_data_port <= 0:
                    return
                input_key = hkdf_sha512(
                    shared_secret,
                    f"DataStream-Salt{conn_id}".encode("ascii"),
                    b"DataStream-Input-Encryption-Key",
                    32,
                )
                aead = ChaCha20Poly1305(input_key)
                is_pcm = bool((audio_fmt & 0x10) or (audio_fmt & 0x40))
                sample_rate = 24000 if (audio_fmt & 0x40) else 16000
                samples_per_pkt = spf if spf > 0 else (sample_rate // 50)
                if is_pcm:
                    tone_samples = [
                        int(8000 * math.sin(2.0 * math.pi * 440.0 * n / sample_rate))
                        for n in range(samples_per_pkt)
                    ]
                    tone_bytes = struct.pack(f"<{samples_per_pkt}h", *tone_samples)
                    silence_bytes = b"\x00" * (samples_per_pkt * 2)
                else:
                    tone_bytes = b"\xb8\xff\xfe"
                    silence_bytes = b"\xb8\xff\xfe"

                for idx in range(50):
                    if stop_ev.is_set() or self.stop_event.is_set():
                        break
                    seq = idx + 1
                    rtp_ts = idx * samples_per_pkt
                    nonce_val = idx + 1
                    frame_bytes = tone_bytes if idx < 25 else silence_bytes
                    rtp_hdr = struct.pack(">BBHII", 0x80, 96, seq & 0xFFFF, rtp_ts & 0xFFFFFFFF, 0x4D494331)
                    aad = rtp_hdr[4:12]
                    nonce8 = struct.pack("<Q", nonce_val)
                    nonce12 = b"\x00\x00\x00\x00" + nonce8
                    cipher_and_tag = aead.encrypt(nonce12, frame_bytes, aad)
                    wire = rtp_hdr + cipher_and_tag + nonce8
                    try:
                        sock.sendto(wire, (client_ip, client_data_port))
                        sent += 1
                    except OSError:
                        break
                    stop_ev.wait(0.02)
            finally:
                try:
                    sock.close()
                except OSError:
                    pass
                self.log(
                    "INFO",
                    "MIC_INPUT_TX_DONE",
                    f"Mic UDP tx done type={stype} connId={conn_id} target={client_ip}:{client_data_port} pkts={sent}",
                )

        t = threading.Thread(target=_mic_tx_worker, daemon=True, name=f"mic-tx-{conn_id}")
        t.start()

        rsp_dict = {
            "streams": [
                {
                    "type": stype,
                    "streamConnectionID": conn_id,
                    "dataPort": sender_port,
                    "spf": spf,
                }
            ]
        }
        return self._build_rtsp_response(
            proto,
            "200 OK",
            cseq,
            "application/x-apple-binary-plist",
            plistlib.dumps(rsp_dict, fmt=plistlib.FMT_BINARY),
        )

    def _audio_server_loop(self, srv: socket.socket) -> None:
        srv.settimeout(1.0)
        while not self.stop_event.is_set():
            try:
                conn, addr = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            threading.Thread(
                target=self._handle_audio_client,
                args=(conn, f"{addr[0]}:{addr[1]}"),
                daemon=True,
            ).start()

    def _handle_audio_client(self, conn: socket.socket, peer: str) -> None:
        conn.settimeout(3.0)
        with self.session_lock:
            s = self.session
        self.log("INFO", "AUDIO_TCP_CONNECT", f"MainHighAudio (type=102) connected from {peer} (connId={self.audio_hub.stream_conn_id})")
        with self._audio_lock:
            if self._active_audio_sock is not None:
                try:
                    self._active_audio_sock.close()
                except OSError:
                    pass
            self._active_audio_sock = conn

        aac_fh = open(self.latest_aac_path, "wb")
        aac_written = 0
        aac_cap_bytes = 16 * 1024 * 1024
        try:
            while not self.stop_event.is_set():
                try:
                    len_hdr = recv_exact(conn, 2)
                except socket.timeout:
                    continue
                except (EOFError, OSError):
                    break
                pkt_len = struct.unpack(">H", len_hdr)[0]
                if pkt_len < 38 or pkt_len > 65535:
                    with self.audio_hub.cond:
                        self.audio_hub.decrypt_errors += 1
                        if len(self.audio_hub.errors) < 20:
                            self.audio_hub.errors.append(f"Invalid audio pkt_len={pkt_len}")
                    break
                try:
                    body = recv_exact(conn, pkt_len - 2)
                except socket.timeout:
                    continue
                except (EOFError, OSError):
                    break
                adts = self.audio_hub.process_packet(body)
                if adts and aac_written + len(adts) <= aac_cap_bytes:
                    aac_fh.write(adts)
                    aac_written += len(adts)
        finally:
            aac_fh.flush()
            aac_fh.close()
            try:
                conn.close()
            except OSError:
                pass
            snap = self.audio_hub.snapshot()
            self._save_session_report(s)
            self.log("INFO", "AUDIO_TCP_CLOSE", f"MainHighAudio stream closed (rx={snap['packets_rx']}, ok={snap['decrypt_ok']}, err={snap['decrypt_errors']})")

    @staticmethod
    def _build_iap2_frame(control: int, seq: int, ack: int, session: int, payload: bytes = b"") -> bytes:
        total_len = 9 if not payload else (10 + len(payload))
        hdr = bytearray([
            0xFF, 0x5A,
            (total_len >> 8) & 0xFF, total_len & 0xFF,
            control & 0xFF, seq & 0xFF, ack & 0xFF, session & 0xFF,
            0,
        ])
        hdr[8] = (-sum(hdr[:8])) & 0xFF
        if not payload:
            return bytes(hdr)
        pay_cksum = (-sum(payload)) & 0xFF
        return bytes(hdr) + payload + bytes([pay_cksum])

    @staticmethod
    def _build_iap2_ctrl_msg(msg_id: int, body: bytes = b"") -> bytes:
        total = 6 + len(body)
        return struct.pack(">BBHH", 0x40, 0x40, total, msg_id) + body

    def _handle_iap2_tunnel_setup(self, s: ActiveSessionContext, proto: str, cseq: int, pl: Dict[str, Any]) -> bytes:
        seed = 130
        for item in pl.get("streams") or []:
            if isinstance(item, dict) and item.get("type") == 130:
                try:
                    seed = int(item.get("seed", 130))
                except (TypeError, ValueError):
                    seed = 130
                break
        bind_ip = "127.0.0.1" if str(self.args.host).startswith("127.") else "0.0.0.0"
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((bind_ip, 0))
        srv.listen(1)
        srv.settimeout(5.0)
        tunnel_port = int(srv.getsockname()[1])
        s.iap2_tunnel_setup_seen = True
        s.iap2_tunnel_port = tunnel_port
        threading.Thread(
            target=self._run_mock_iap2_tunnel_server,
            args=(s, srv, seed),
            daemon=True,
        ).start()
        rsp_dict = {"streams": [{"type": 130, "streamID": 1, "dataPort": tunnel_port}]}
        self.log("INFO", "RTSP_IAP2_TUNNEL_SETUP", f"Stream SETUP (type=130) -> dataPort={tunnel_port} seed={seed}")
        return self._build_rtsp_response(
            proto,
            "200 OK",
            cseq,
            "application/x-apple-binary-plist",
            plistlib.dumps(rsp_dict, fmt=plistlib.FMT_BINARY),
        )

    def _run_mock_iap2_tunnel_server(self, s: ActiveSessionContext, srv: socket.socket, seed: int) -> None:
        conn: Optional[socket.socket] = None
        try:
            conn, addr = srv.accept()
            conn.settimeout(4.0)
            s.iap2_tunnel_connected = True
            self.log("INFO", "TUNNEL_130_ACCEPT", f"Client connected to iAP2 type=130 port={s.iap2_tunnel_port} from={addr}")

            hap: Optional[HapEncryptedTransport] = None
            if s.hap_shared_secret and len(s.hap_shared_secret) >= 32:
                salt = f"DataStream-Salt{seed}".encode("utf-8")
                read_key = hkdf_sha512(s.hap_shared_secret, salt, b"DataStream-Output-Encryption-Key")
                write_key = hkdf_sha512(s.hap_shared_secret, salt, b"DataStream-Input-Encryption-Key")
                hap = HapEncryptedTransport(conn, read_key=read_key, write_key=write_key, name="tunnel-130")
                s.iap2_tunnel_mode = "hap_aead"
            else:
                s.iap2_tunnel_mode = "plaintext"

            rx_buf = bytearray()

            def tx(raw: bytes) -> None:
                if hap is not None:
                    hap.write_all(raw)
                else:
                    conn.sendall(raw)

            def rx_more() -> bool:
                data = hap.read_some() if hap is not None else conn.recv(4096)
                if not data:
                    return False
                rx_buf.extend(data)
                return True

            def rx_exact(n: int) -> bytes:
                while len(rx_buf) < n:
                    if not rx_more():
                        raise EOFError(f"tunnel-130 EOF waiting for {n}B (got {len(rx_buf)}B)")
                out_b = bytes(rx_buf[:n])
                del rx_buf[:n]
                return out_b

            def rx_frame() -> Tuple[int, int, int, int, bytes]:
                while True:
                    hdr9 = rx_exact(9)
                    if hdr9[:2] == b"\xFF\x5A":
                        total_len = (hdr9[2] << 8) | hdr9[3]
                        rest = rx_exact(max(0, total_len - 9))
                        pay = rest[:-1] if len(rest) >= 1 else b""
                        return hdr9[4], hdr9[5], hdr9[6], hdr9[7], pay
                    raise ValueError(f"Unexpected iAP2 tunnel header={hdr9[:4].hex()}")

            # 1. Marker
            tx(b"\xFF\x55\x02\x00\xEE\x10")
            if rx_exact(6) != b"\xFF\x55\x02\x00\xEE\x10":
                raise ValueError("Missing echoed FF550200EE10")

            # 2. SYN (version=1, maxOutstanding=5, maxPacket=65535, zero timers, sessions 1:0:2/2:1:2/3:2:1)
            syn_pay = bytes([1, 5, 0xFF, 0xFF, 0, 0, 0, 0, 0, 0, 1, 0, 2, 2, 1, 2, 3, 2, 1])
            tx(self._build_iap2_frame(0x80, 0x10, 0, 0, syn_pay))
            ctrl, cli_seq, cli_ack, _, _ = rx_frame()
            if (ctrl & 0xC0) != 0xC0:
                raise ValueError(f"Expected SYN+ACK, got ctrl=0x{ctrl:02x}")
            # ACK SYN+ACK to prompt 0x1D00 StartIdentification
            tx(self._build_iap2_frame(0x40, 0x10, cli_seq, 0, b""))
            ctrl, cli_seq, _, sess_id, id_req_pay = rx_frame()
            if len(id_req_pay) < 6 or id_req_pay[4:6] != b"\x1D\x00":
                raise ValueError("Expected 0x1D00 StartIdentification")

            # 3. 0x1D01 IdentificationInformation -> expect 0x1D02 + 0xAA00
            tlv_name = struct.pack(">HH", 8, 0x0000) + b"BMW\x00"
            tx(self._build_iap2_frame(0x40, 0x11, cli_seq, sess_id, self._build_iap2_ctrl_msg(0x1D01, tlv_name)))
            _, cli_seq, _, _, acc_pay = rx_frame()
            _, cli_seq, _, _, cert_req_pay = rx_frame()
            if acc_pay[4:6] != b"\x1D\x02" or cert_req_pay[4:6] != b"\xAA\x00":
                raise ValueError("Expected 0x1D02 and 0xAA00")

            # 4. 0xAA01 Certificate -> expect 0xAA02 Challenge
            tx(self._build_iap2_frame(0x40, 0x12, cli_seq, sess_id, self._build_iap2_ctrl_msg(0xAA01, b"\x01" * 16)))
            _, cli_seq, _, _, chal_pay = rx_frame()
            if chal_pay[4:6] != b"\xAA\x02":
                raise ValueError("Expected 0xAA02 Challenge")

            # 5. 0xAA03 ChallengeResponse -> expect 0xAA05 + 4E0C/4E0A/4E09/4E0B
            tx(self._build_iap2_frame(0x40, 0x13, cli_seq, sess_id, self._build_iap2_ctrl_msg(0xAA03, b"\x02" * 16)))
            seen_msgs = []
            for _ in range(5):
                _, cli_seq, _, _, mp = rx_frame()
                if len(mp) >= 6:
                    seen_msgs.append((mp[4] << 8) | mp[5])
            if 0xAA05 not in seen_msgs or 0x4E0C not in seen_msgs:
                raise ValueError(f"Expected 0xAA05 + 0x4E0C, got {seen_msgs}")

            # 6. 0xAE00 PowerStatusStartUpdates -> expect 0xAE01
            tx(self._build_iap2_frame(0x40, 0x14, cli_seq, sess_id, self._build_iap2_ctrl_msg(0xAE00)))
            _, cli_seq, _, _, pwr_pay = rx_frame()
            if len(pwr_pay) < 6 or ((pwr_pay[4] << 8) | pwr_pay[5]) != 0xAE01:
                raise ValueError("Expected 0xAE01 VehicleInfoUpdate")

            s.iap2_tunnel_handshake_ok = True
            self.log("INFO", "TUNNEL_130_OK", f"WLAN iAP2 type=130 handshake OK (mode={s.iap2_tunnel_mode})")
        except Exception as exc:
            self.log("WARN", "TUNNEL_130_ERR", f"iAP2 type=130 tunnel error: {type(exc).__name__}: {exc}")
        finally:
            if conn is not None:
                try:
                    conn.close()
                except OSError:
                    pass
            try:
                srv.close()
            except OSError:
                pass

    def _timing_udp_loop(self, sock: socket.socket) -> None:
        sock.settimeout(1.0)
        while not self.stop_event.is_set():
            try:
                pkt, addr = sock.recvfrom(512)
            except socket.timeout:
                continue
            except ConnectionResetError:
                continue
            except OSError:
                break
            self.timing_packets_rx += 1
            with self.session_lock:
                self.session.timing_rx += 1
            if len(pkt) >= 32 and (pkt[0] & 0xC0) == 0x80 and pkt[1] == 0xD2:
                now = time.time()
                secs = int(now) + 2208988800
                frac = int((now % 1.0) * (1 << 32))
                ts = ((secs << 32) | (frac & 0xFFFFFFFF)).to_bytes(8, "big")
                resp = bytearray(32)
                resp[0] = 0x80
                resp[1] = 0xD3
                resp[2] = 0x00
                resp[3] = 0x07
                resp[8:16] = pkt[24:32]
                resp[16:24] = ts
                resp[24:32] = ts
                sock.sendto(bytes(resp), addr)
                self.timing_packets_tx += 1
                with self.session_lock:
                    self.session.timing_tx += 1

    def _keepalive_udp_loop(self, sock: socket.socket) -> None:
        sock.settimeout(1.0)
        while not self.stop_event.is_set():
            try:
                pkt, addr = sock.recvfrom(512)
            except socket.timeout:
                continue
            except ConnectionResetError:
                continue
            except OSError:
                break
            self.keepalive_udp_rx += 1
            with self.session_lock:
                self.session.keepalive_udp_rx += 1
            if len(pkt) >= 4:
                sock.sendto(pkt[:4], addr)

    def _save_session_report(self, s: ActiveSessionContext) -> None:
        report = self.build_state_snapshot(s)
        self.latest_report_path.write_text(
            json.dumps(report, indent=2, default=lambda o: o.hex() if isinstance(o, (bytes, bytearray)) else str(o)),
            encoding="utf-8",
        )

    def build_state_snapshot(self, s_override: Optional[ActiveSessionContext] = None) -> Dict[str, Any]:
        if s_override is None:
            with self.session_lock:
                s = self.session
        else:
            s = s_override
        with self.config_lock:
            cfg = dict(self.config)
        with self.log_lock:
            recent_logs = list(self.logs)[-80:]

        video_snap = self.video_hub.snapshot_telemetry()
        scorecard = self.compute_conformance_scorecard(s, video_snap)

        return {
            "platform": "CarPlay Windows Head-Unit Test Platform",
            "lan_ips": detect_lan_ipv4s(),
            "ports": dict(self.ports_bound),
            "config": cfg,
            "paired_controllers": list(self.paired_controllers.keys()),
            "timing_udp": {"rx": self.timing_packets_rx, "tx": self.timing_packets_tx},
            "keepalive_udp_rx": self.keepalive_udp_rx,
            "session_udp": {
                "timing_rx": s.timing_rx,
                "timing_tx": s.timing_tx,
                "keepalive_rx": s.keepalive_udp_rx,
            },
            "session": {
                "session_num": s.session_num,
                "connected": s.connected,
                "peer_addr": s.peer_addr,
                "started_utc": s.started_utc,
                "ended_utc": s.ended_utc,
                "expected_display_dims": list(s.expected_display_dims),
                "client_setup_features": list(s.client_setup_features),
                "pair_setup_ok": s.pair_setup_ok,
                "pair_verify_ok": s.pair_verify_ok,
                "control_encrypted": s.control_encrypted,
                "auth_setup_seen": s.auth_setup_seen,
                "session_setup_seen": s.session_setup_seen,
                "info_served": s.info_served,
                "record_seen": s.record_seen,
                "stream_setup_seen": s.stream_setup_seen,
                "stream_setup_count": s.stream_setup_count,
                "stream_teardown_count": s.stream_teardown_count,
                "seen_stream_conn_ids": list(s.seen_stream_conn_ids),
                "reused_stream_conn_id": s.reused_stream_conn_id,
                "teardown_received": s.teardown_received,
                "event_connected": s.event_sock is not None,
                "event_encrypted": s.event_hap is not None,
                "post_take_modes_fight": s.post_take_modes_fight,
                "disable_bluetooth_seen": s.disable_bluetooth_seen,
                "iap2_tunnel_setup_seen": s.iap2_tunnel_setup_seen,
                "iap2_tunnel_port": s.iap2_tunnel_port,
                "iap2_tunnel_connected": s.iap2_tunnel_connected,
                "iap2_tunnel_handshake_ok": s.iap2_tunnel_handshake_ok,
                "iap2_tunnel_mode": s.iap2_tunnel_mode,
                "hud": dict(s.hud_state),
                "audio_setup_seen": s.audio_setup_seen,
                "audio_data_port": s.audio_data_port,
                "telephony_setup_seen": s.telephony_setup_seen,
                "telephony_data_port": s.telephony_data_port,
                "telephony_control_port": s.telephony_control_port,
                "hid_touch_tx": s.hid_touch_tx,
                "hid_hardkey_tx": s.hid_hardkey_tx,
                "hid_input_mode_seen": s.hid_input_mode_seen,
                "crypto_checks": dict(s.crypto_checks),
                "protocol_findings": list(s.protocol_findings),
                "rtsp_history": list(s.rtsp_history[-20:]),
                "events_sent": list(s.events_sent[-20:]),
                "event_acks": list(s.event_acks[-20:]),
            },
            "video": video_snap,
            "alt_video": self.alt_video_hub.snapshot_telemetry(),
            "audio": self.audio_hub.snapshot(),
            "telephony": self.telephony_hub.snapshot(),
            "scorecard": scorecard,
            "scenario": dict(s.scenario_state),
            "logs": recent_logs,
        }

    def trigger_self_test(self, opts: Dict[str, Any]) -> Dict[str, Any]:
        classes_dir = Path(self.args.java_classes_dir)
        jbr_java = Path(self.args.jbr_java)
        if not classes_dir.exists() or not jbr_java.exists():
            return {"ok": False, "error": f"Missing precompiled classes ({classes_dir}) or JBR java ({jbr_java})"}
        if self._self_test_proc is not None and self._self_test_proc.poll() is None:
            return {"ok": False, "error": "Self-test already running"}

        with self.config_lock:
            is_baseline = opts.get("baseline", self.config["mode"] == "baseline")
        defer_setup = opts.get("defer_setup", bool(is_baseline))
        duration_ms = int(opts.get("duration_ms", 4500))
        pairing_props = self.state_dir / "self_test_sender_pairing.properties"

        cmd = [
            str(jbr_java),
            "-cp",
            str(classes_dir),
            "tools.BenchSenderRunner",
            "--host",
            "127.0.0.1",
            "--port",
            str(self.ports_bound["rtsp"]),
            "--local-ip",
            "127.0.0.1",
            "--baseline",
            "true" if is_baseline else "false",
            "--defer-setup",
            "true" if defer_setup else "false",
            "--duration-ms",
            str(duration_ms),
            "--pairing-file",
            str(pairing_props),
        ]
        self.log("INFO", "SELF_TEST", f"Launching BenchSenderRunner (baseline={is_baseline}, defer={defer_setup}, ms={duration_ms})")
        self._self_test_proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
        )

        def watch():
            assert self._self_test_proc is not None
            out, _ = self._self_test_proc.communicate()
            rc = self._self_test_proc.returncode
            tail = [ln for ln in (out or "").splitlines() if "[BENCH_RESULT]" in ln or "ERROR" in ln or "FAIL" in ln]
            self.log("INFO", "SELF_TEST_DONE", f"BenchSenderRunner exit={rc} {' | '.join(tail[-2:])}")

        threading.Thread(target=watch, daemon=True).start()
        return {"ok": True}

    def start(self) -> None:
        host = self.args.host

        def bind_tcp(port: int) -> socket.socket:
            s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.bind((host, port))
            s.listen(8)
            return s

        def bind_udp(port: int) -> socket.socket:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.bind((host, port))
            return s

        rtsp_srv = bind_tcp(self.args.rtsp_port)
        event_srv = bind_tcp(self.args.event_port)
        data_srv = bind_tcp(self.args.data_port)
        alt_data_srv = bind_tcp(int(getattr(self.args, "alt_data_port", 6031)))
        audio_srv = bind_tcp(int(getattr(self.args, "audio_port", 6040)))
        telephony_udp = bind_udp(int(getattr(self.args, "telephony_port", 6050)))
        telephony_ctrl_udp = bind_udp(int(getattr(self.args, "telephony_control_port", 6051)))
        self._telephony_udp_sock = telephony_udp
        timing_udp = bind_udp(self.args.timing_port)
        ka_udp = bind_udp(self.args.keepalive_port)

        self.ports_bound = {
            "rtsp": rtsp_srv.getsockname()[1],
            "event": event_srv.getsockname()[1],
            "data": data_srv.getsockname()[1],
            "alt_data": alt_data_srv.getsockname()[1],
            "audio": audio_srv.getsockname()[1],
            "telephony": telephony_udp.getsockname()[1],
            "telephony_control": telephony_ctrl_udp.getsockname()[1],
            "timing": timing_udp.getsockname()[1],
            "keepalive": ka_udp.getsockname()[1],
            "web": self.args.web_port,
        }

        for fn, arg in (
            (self._rtsp_server_loop, rtsp_srv),
            (self._event_server_loop, event_srv),
            (self._data_server_loop, data_srv),
            (self._alt_data_server_loop, alt_data_srv),
            (self._audio_server_loop, audio_srv),
            (self._telephony_udp_loop, telephony_udp),
            (self._telephony_ctrl_udp_loop, telephony_ctrl_udp),
            (self._timing_udp_loop, timing_udp),
            (self._keepalive_udp_loop, ka_udp),
        ):
            threading.Thread(target=fn, args=(arg,), daemon=True).start()

        web_srv = self._create_web_server(host, self.args.web_port)
        self.ports_bound["web"] = web_srv.server_address[1]
        self.log(
            "INFO",
            "PLATFORM_READY",
            f"Web=http://127.0.0.1:{self.ports_bound['web']} | LAN={detect_lan_ipv4s()} | "
            f"RTSP={self.ports_bound['rtsp']} Event={self.ports_bound['event']} Data={self.ports_bound['data']} AltData={self.ports_bound['alt_data']} Audio={self.ports_bound['audio']} "
            f"TelephonyUDP={self.ports_bound['telephony']}/{self.ports_bound['telephony_control']} "
            f"TimingUDP={self.ports_bound['timing']} KeepAliveUDP={self.ports_bound['keepalive']}",
        )
        try:
            web_srv.serve_forever()
        except KeyboardInterrupt:
            pass
        finally:
            self.stop_event.set()
            web_srv.server_close()
            self._telephony_udp_sock = None
            for sock in (rtsp_srv, event_srv, data_srv, alt_data_srv, audio_srv, telephony_udp, telephony_ctrl_udp, timing_udp, ka_udp):
                try:
                    sock.close()
                except OSError:
                    pass

    def _create_web_server(self, host: str, web_port: int) -> ThreadingHTTPServer:
        platform = self

        class DashboardHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, fmt: str, *args: Any) -> None:
                return

            def _send_json(self, code: int, obj: Any) -> None:
                raw = json.dumps(
                    obj, indent=2, default=lambda o: o.hex() if isinstance(o, (bytes, bytearray)) else str(o)
                ).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def _read_json_body(self) -> Dict[str, Any]:
                ln = int(self.headers.get("Content-Length", "0") or "0")
                if ln <= 0:
                    return {}
                raw = self.rfile.read(ln)
                return json.loads(raw.decode("utf-8"))

            def do_GET(self) -> None:  # noqa: N802
                path = self.path.split("?", 1)[0]
                if path == "/":
                    html = DASHBOARD_HTML.encode("utf-8")
                    self.send_response(HTTPStatus.OK)
                    self.send_header("Content-Type", "text/html; charset=utf-8")
                    self.send_header("Content-Length", str(len(html)))
                    self.end_headers()
                    self.wfile.write(html)
                elif path == "/api/state":
                    self._send_json(200, platform.build_state_snapshot())
                elif path in ("/snapshot.jpg", "/alt_snapshot.jpg"):
                    hub = platform.alt_video_hub if path.startswith("/alt_") else platform.video_hub
                    with hub.cond:
                        jpg = hub.current_jpeg
                    self.send_response(200)
                    self.send_header("Content-Type", "image/jpeg")
                    self.send_header("Cache-Control", "no-store")
                    self.send_header("Content-Length", str(len(jpg)))
                    self.end_headers()
                    self.wfile.write(jpg)
                elif path in ("/video.mjpg", "/alt_video.mjpg"):
                    hub = platform.alt_video_hub if path.startswith("/alt_") else platform.video_hub
                    try:
                        self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                    except OSError:
                        pass
                    self.send_response(200)
                    self.send_header("Cache-Control", "no-store, private")
                    self.send_header("Pragma", "no-cache")
                    self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
                    self.end_headers()
                    last_seq = -1
                    while not platform.stop_event.is_set():
                        with hub.cond:
                            if hub.frame_seq == last_seq:
                                hub.cond.wait(timeout=1.0)
                            last_seq = hub.frame_seq
                            jpg = hub.current_jpeg
                        try:
                            part = (
                                b"--frame\r\n"
                                b"Content-Type: image/jpeg\r\n"
                                + f"Content-Length: {len(jpg)}\r\n\r\n".encode("ascii")
                                + jpg
                                + b"\r\n"
                            )
                            self.wfile.write(part)
                            self.wfile.flush()
                        except OSError:
                            break
                elif path == "/audio.aac":
                    self.send_response(200)
                    self.send_header("Content-Type", "audio/aac")
                    self.send_header("Cache-Control", "no-store, private")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    q = platform.audio_hub.subscribe()
                    try:
                        while not platform.stop_event.is_set():
                            try:
                                chunk = q.get(timeout=0.5)
                            except queue.Empty:
                                continue
                            self.wfile.write(chunk)
                            self.wfile.flush()
                    except OSError:
                        pass
                    finally:
                        platform.audio_hub.unsubscribe(q)
                elif path == "/audio.pcm":
                    self.send_response(200)
                    self.send_header("Content-Type", "application/octet-stream")
                    self.send_header("Cache-Control", "no-store, private")
                    self.send_header("X-Content-Type-Options", "nosniff")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    q = platform.audio_hub.subscribe_pcm()
                    try:
                        while not platform.stop_event.is_set():
                            try:
                                chunk = q.get(timeout=0.5)
                            except queue.Empty:
                                continue
                            self.wfile.write(chunk)
                            self.wfile.flush()
                    except OSError:
                        pass
                    finally:
                        platform.audio_hub.unsubscribe_pcm(q)
                elif path == "/capture/latest.h264":
                    p = platform.latest_h264_path
                    if not p.exists():
                        self.send_error(404, "No capture yet")
                        return
                    data = p.read_bytes()
                    self.send_response(200)
                    self.send_header("Content-Type", "application/octet-stream")
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
                elif path == "/capture/latest.aac":
                    p = platform.latest_aac_path
                    if not p.exists():
                        self.send_error(404, "No audio capture yet")
                        return
                    data = p.read_bytes()
                    self.send_response(200)
                    self.send_header("Content-Type", "audio/aac")
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
                elif path == "/capture/latest.json":
                    p = platform.latest_report_path
                    data = p.read_bytes() if p.exists() else json.dumps(platform.build_state_snapshot(), indent=2).encode("utf-8")
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json; charset=utf-8")
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
                else:
                    self.send_error(404)

            def do_POST(self) -> None:  # noqa: N802
                path = self.path.split("?", 1)[0]
                try:
                    body = self._read_json_body()
                except Exception as exc:
                    self._send_json(400, {"ok": False, "error": str(exc)})
                    return

                if path == "/api/config":
                    with platform.config_lock:
                        for key in ("mode", "omit_echo_conn_id", "strict_reject_nonstandard", "auto_events", "events_key_dir"):
                            if key in body:
                                platform.config[key] = body[key]
                        snapshot = dict(platform.config)
                    platform.log("INFO", "CONFIG_UPDATED", json.dumps(snapshot))
                    self._send_json(200, {"ok": True, "config": snapshot})
                elif path == "/api/event":
                    ev_type = str(body.get("type", "")).strip()
                    params = body.get("params")
                    if not ev_type:
                        self._send_json(400, {"ok": False, "error": "Missing type"})
                        return
                    self._send_json(200, platform.send_event_to_active_session(ev_type, params))
                elif path == "/api/hid/touch":
                    self._send_json(200, platform.send_hid_touch(
                        down=bool(body.get("down", False)),
                        x=body.get("x"),
                        y=body.get("y"),
                        norm_x=body.get("norm_x"),
                        norm_y=body.get("norm_y"),
                        tap=bool(body.get("tap", False)),
                    ))
                elif path == "/api/hid/hardkey":
                    self._send_json(200, platform.send_hid_hardkey(str(body.get("action", ""))))
                elif path == "/api/run_bmw_scenario":
                    self._send_json(200, platform.run_bmw_scenario())
                elif path == "/api/hud/subscribe":
                    self._send_json(200, platform.start_hud_route_guidance(
                        component_id=int(body.get("component_id", 1)),
                        allow_5204=bool(body.get("allow_5204", True)),
                    ))
                elif path == "/api/hud/stop":
                    self._send_json(200, platform.stop_hud_route_guidance(
                        component_id=int(body.get("component_id", 1)),
                    ))
                elif path == "/api/clear_pairing":
                    platform.clear_pairing()
                    self._send_json(200, {"ok": True})
                elif path == "/api/self_test":
                    self._send_json(200, platform.trigger_self_test(body))
                else:
                    self.send_error(404)

        return ThreadingHTTPServer((host, web_port), DashboardHandler)


DASHBOARD_HTML = r"""<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>CarPlay Win32 车机模拟测试平台</title>
<style>
  :root {
    --bg: #0c1118; --card: #151d29; --border: #263347; --text: #e5ecf6;
    --muted: #8ea1bd; --accent: #38bdf8; --ok: #22c55e; --warn: #f59e0b; --err: #ef4444;
  }
  * { box-sizing: border-box; }
  body { margin: 0; font-family: "Segoe UI", system-ui, sans-serif; background: var(--bg); color: var(--text); }
  header { padding: 14px 22px; border-bottom: 1px solid var(--border); display: flex; justify-content: space-between; align-items: center; background: #101722; flex-wrap: wrap; gap: 10px; }
  h1 { margin: 0; font-size: 18px; font-weight: 600; }
  .pill { display: inline-block; padding: 3px 9px; border-radius: 999px; font-size: 12px; font-weight: 600; background: #1e293b; border: 1px solid var(--border); }
  .ok { color: var(--ok); border-color: #14532d; background: #052e16; }
  .warn { color: var(--warn); border-color: #78350f; background: #451a03; }
  .err { color: var(--err); border-color: #7f1d1d; background: #450a0a; }
  .grid { display: grid; grid-template-columns: 1.55fr 1fr; gap: 16px; padding: 16px 22px; max-width: 1560px; margin: 0 auto; }
  @media (max-width: 1100px) { .grid { grid-template-columns: 1fr; } }
  .card { background: var(--card); border: 1px solid var(--border); border-radius: 10px; padding: 14px; }
  .card h2 { margin: 0 0 10px 0; font-size: 14px; color: var(--muted); text-transform: uppercase; letter-spacing: .04em; }
  .video-wrap { position: relative; background: #05080d; border: 1px solid var(--border); border-radius: 8px; overflow: hidden; display: flex; justify-content: center; align-items: center; min-height: 220px; user-select: none; -webkit-user-select: none; }
  .video-wrap img { width: 100%; height: auto; display: block; object-fit: contain; max-height: 460px; cursor: crosshair; touch-action: none; user-select: none; -webkit-user-drag: none; }
  .touch-dot { position: absolute; width: 18px; height: 18px; border-radius: 50%; border: 2px solid #38bdf8; background: rgba(56,189,248,0.28); transform: translate(-50%, -50%); pointer-events: none; opacity: 0; transition: opacity 0.12s ease; }
  .touch-dot.active { opacity: 1; }
  .metrics { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; margin-top: 10px; }
  .metric { background: #0f1620; border: 1px solid var(--border); border-radius: 6px; padding: 8px 10px; }
  .metric .k { font-size: 11px; color: var(--muted); }
  .metric .v { font-size: 15px; font-weight: 600; margin-top: 2px; }
  .btn-row { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 8px; }
  button { background: #1e293b; color: var(--text); border: 1px solid #334155; padding: 7px 12px; border-radius: 6px; cursor: pointer; font-size: 13px; }
  button:hover { border-color: var(--accent); background: #233248; }
  button.primary { background: #0284c7; border-color: #38bdf8; color: #fff; font-weight: 600; }
  button.danger { background: #7f1d1d; border-color: #ef4444; }
  .checks { display: grid; grid-template-columns: repeat(2, 1fr); gap: 6px; font-size: 12px; }
  .check { padding: 6px 8px; border-radius: 6px; background: #0f1620; border: 1px solid var(--border); display: flex; justify-content: space-between; }
  pre { margin: 0; background: #090d14; border: 1px solid var(--border); border-radius: 6px; padding: 10px; font-size: 12px; line-height: 1.45; max-height: 260px; overflow: auto; white-space: pre-wrap; word-break: break-word; }
  .cfg-row { display: flex; gap: 14px; flex-wrap: wrap; align-items: center; font-size: 13px; margin-top: 8px; }
  select, input[type=checkbox] { accent-color: var(--accent); }
  select { background: #0f1620; color: var(--text); border: 1px solid var(--border); border-radius: 5px; padding: 4px 8px; }
  a { color: var(--accent); text-decoration: none; }
</style>
</head>
<body>
<header>
  <div>
    <h1>CarPlay Windows 本地模拟车机测试平台</h1>
    <div id="netInfo" style="font-size:12px;color:var(--muted);margin-top:4px;">正在读取端口与局域网信息...</div>
  </div>
  <div id="badges">
    <span class="pill" id="bSession">IDLE</span>
    <span class="pill" id="bVideo">NO VIDEO</span>
    <span class="pill" id="bAudio">AUDIO IDLE</span>
    <span class="pill" id="bFrameQuality">-</span>
  </div>
</header>

<div class="grid">
  <div style="display:flex;flex-direction:column;gap:14px;">
    <div class="card">
      <h2>实时 H.264 解码画面（FFmpeg / libavcodec · 支持直接鼠标点击/拖拽 CarPlay Dock 与手机屏幕）</h2>
      <div class="video-wrap" id="videoWrap">
        <img id="mjpg" src="/video.mjpg" alt="CarPlay Live Video" draggable="false">
        <div id="touchDot" class="touch-dot"></div>
      </div>
      <div id="hidHud" style="font-size:12px;color:var(--muted);margin-top:6px;">触控反控就绪：直接在上方画面点击/拖动（含左侧 主页/返回/切换/横屏:开 栏） | 已发触控: 0 按键: 0</div>
      <div class="metrics" id="vidMetrics"></div>
      <div class="btn-row" style="margin-top:10px;">
        <span style="font-size:12px;color:var(--muted);align-self:center;">iDrive 旋钮/实体键 (HID):</span>
        <button onclick="sendHardKey('back')">返回 (Back)</button>
        <button onclick="sendHardKey('select')">确认 (Select)</button>
        <button onclick="sendHardKey('scroll_up')">旋钮上滚</button>
        <button onclick="sendHardKey('scroll_down')">旋钮下滚</button>
        <button onclick="sendHardKey('swipe_left')">左拨</button>
        <button onclick="sendHardKey('swipe_right')">右拨</button>
      </div>
      <div class="btn-row" style="margin-top:10px;align-items:center;">
        <button id="audioPlayBtn" class="primary" onclick="toggleAudioPlay()">🔊 开启电脑低延迟播音 (PCM 48kHz)</button>
        <span id="audioTelemetry" style="font-size:12px;color:var(--muted);">音频流空闲 (MainHighAudio type=102)</span>
        <audio id="liveAudio" preload="none" style="height:28px;display:none;"></audio>
        <div id="telephonyTelemetry" style="width:100%;font-size:12px;color:var(--muted);margin-top:2px;">通话音频空闲 (Telephony type=100 UDP)</div>
      </div>
      <div class="btn-row" style="margin-top:10px;">
        <button class="primary" onclick="runSelfTest()">一键本地自检推流 (BenchSenderRunner)</button>
        <a class="pill" href="/capture/latest.h264" download="latest_session.h264">下载 .h264 码流</a>
        <a class="pill" href="/capture/latest.aac" download="latest_session.aac">下载 .aac 音频</a>
        <a class="pill" href="/capture/latest.json" target="_blank">查看审计 JSON</a>
      </div>
    </div>

    <div class="card">
      <h2>仪表盘副屏预览（altScreen · type=111 · 端口 6031）</h2>
      <div class="video-wrap" style="min-height:160px;">
        <img id="altMjpg" src="/alt_video.mjpg" alt="Instrument Cluster Map" draggable="false" style="max-height:280px;">
      </div>
      <div id="altVidMeta" style="font-size:12px;color:var(--muted);margin-top:6px;">等待副屏推流 (开启设置中 altScreen 开关并在车机切至仪表盘地图)...</div>
    </div>

    <div class="card">
      <h2>模拟宝马 MGU-48 事件注入（TCP 5001 EventChannel）</h2>
      <div class="btn-row">
        <button class="primary" onclick="runBmwScenario()">一键回放宝马 MGU-48 全场景 (9步含退屏重入、仪表恢复)</button>
        <button onclick="sendEv('forceKeyFrame')">forceKeyFrame</button>
        <button onclick="sendEv('requestSiri',{siriAction:2})">测试方向盘语音键 (requestSiri)</button>
        <button onclick="sendEv('requestUI',{url:'mobilephone:'})">requestUI</button>
        <button onclick="sendEv('changeModes',{resources:[{resourceID:1,transferType:3,transferPriority:500,takeConstraint:2,borrowConstraint:2},{resourceID:2,transferType:1,transferPriority:500}]})">borrow(3) 借屏</button>
        <button onclick="sendEv('changeModes',{resources:[{resourceID:1,transferType:4}]})">unborrow(4) 还屏</button>
        <button onclick="sendEv('changeModes',{resources:[{resourceID:1,transferType:1,transferPriority:500}]})">take(1) 车机收屏</button>
        <button onclick="sendEv('changeUIContext',{uuid:'13997179-6b5c-4b0c-b182-4de0b4b3ff43'})">changeUIContext</button>
        <button onclick="hudSubscribe()">订阅 HUD (0x1D01+0x5200)</button>
        <button onclick="hudStop()">停止 HUD (0x5203)</button>
        <button class="danger" onclick="sendEv('TEARDOWN')">下发 RTSP TEARDOWN</button>
      </div>
      <div id="evStatus" style="font-size:12px;color:var(--muted);margin-top:8px;"></div>
      <div id="hudStatus" style="font-size:12px;color:var(--muted);margin-top:6px;">HUD (iAP2 RouteGuidance): 未订阅</div>
      <pre id="scenarioPre" style="margin-top:8px;max-height:150px;"></pre>
    </div>

    <div class="card">
      <h2>平台日志</h2>
      <pre id="logsPre"></pre>
    </div>
  </div>

  <div style="display:flex;flex-direction:column;gap:14px;">
    <div class="card">
      <h2>车机仿真配置</h2>
      <div class="btn-row" style="margin-bottom:8px;">
        <button onclick="applyPreset('baseline')">预设: BMW 单屏基线 (2732×794)</button>
        <button class="primary" onclick="applyPreset('viewareas')">预设: BMW 真实 MGU-48 ViewAreas (2736×800)</button>
      </div>
      <div class="cfg-row">
        <label>显示模式:
          <select id="cfgMode" onchange="saveCfg()">
            <option value="baseline">Baseline 2732x794 (单屏)</option>
            <option value="viewareas">ViewAreas 2736x800 (现代CarPlay)</option>
          </select>
        </label>
        <label><input type="checkbox" id="cfgOmit" onchange="saveCfg()"> 不回显 streamConnectionID (宝马特征)</label>
        <label><input type="checkbox" id="cfgStrict" onchange="saveCfg()"> 严格拒绝非标 SETUP /1 (400)</label>
        <label><input type="checkbox" id="cfgAutoEv" onchange="saveCfg()"> RECORD 后自动发送事件序列</label>
        <button onclick="clearPairing()">清空已配对凭据</button>
      </div>
    </div>

    <div class="card">
      <h2>BMW MGU-48 合规性体检评分卡 (10项) <span id="scoreSummary" class="pill" style="margin-left:8px;">-</span></h2>
      <div class="checks" id="scorecardGrid"></div>
    </div>

    <div class="card">
      <h2>协议状态与加密校验</h2>
      <div class="checks" id="checksGrid"></div>
    </div>

    <div class="card">
      <h2>协议审计发现 & 解码错误</h2>
      <pre id="findingsPre"></pre>
    </div>

    <div class="card">
      <h2>KeepAliveWithBody (ScreenSenderStats) & RTSP 轨迹</h2>
      <pre id="statsPre"></pre>
    </div>
  </div>
</div>

<script>
async function postJson(url, data) {
  const r = await fetch(url, {method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify(data || {})});
  return await r.json();
}
async function sendEv(type, params) {
  const el = document.getElementById('evStatus');
  el.textContent = 'Sending ' + type + '...';
  const res = await postJson('/api/event', {type, params});
  el.textContent = res.ok ? ('ACK: ' + JSON.stringify(res.ack)) : ('Error: ' + res.error);
  refresh();
}
async function runBmwScenario() {
  const el = document.getElementById('evStatus');
  el.textContent = '正在执行 BMW MGU-48 9步全场景回放...';
  const res = await postJson('/api/run_bmw_scenario', {});
  el.textContent = res.ok ? '已启动 9 步全场景回放...' : ('无法执行: ' + res.error);
  refresh();
}
async function hudSubscribe() {
  const el = document.getElementById('evStatus');
  el.textContent = '正在发送 iAP2 0x1D01 + 0x5200 HUD 订阅...';
  const res = await postJson('/api/hud/subscribe', {component_id: 1, allow_5204: true});
  el.textContent = res.ok ? 'HUD 订阅已下发 (0x1D01+0x5200)' : ('HUD 订阅失败: ' + res.error);
  refresh();
}
async function hudStop() {
  const el = document.getElementById('evStatus');
  const res = await postJson('/api/hud/stop', {component_id: 1});
  el.textContent = res.ok ? 'HUD 已停止 (0x5203)' : ('HUD 停止失败: ' + res.error);
  refresh();
}
let currentCarDims = [2732, 794];
let hidTouchTotal = 0;
let hidKeyTotal = 0;
let lastHidHudText = '';
let touchInFlight = false;
let pendingTouchMove = null;
let pendingTouchEnd = null;
let activePointerId = null;
let lastMoveSentAt = 0;
let lastTouchPt = null;

function updateHidHud(extra) {
  if (extra !== undefined) lastHidHudText = extra;
  const base = `触控反控：直接在上方画面点击/拖动（目标画布 ${currentCarDims[0]}×${currentCarDims[1]}） | 已发触控: ${hidTouchTotal} 按键: ${hidKeyTotal}`;
  document.getElementById('hidHud').textContent = lastHidHudText ? `${base} | ${lastHidHudText}` : base;
}

function clientToCarCoords(ev) {
  const img = document.getElementById('mjpg');
  const wrap = document.getElementById('videoWrap');
  const rect = img.getBoundingClientRect();
  const wrapRect = wrap.getBoundingClientRect();
  const carW = currentCarDims[0] || 2732;
  const carH = currentCarDims[1] || 794;
  const natW = img.naturalWidth || carW;
  const natH = img.naturalHeight || carH;
  if (!rect.width || !rect.height || !natW || !natH) return null;
  const scale = Math.min(rect.width / natW, rect.height / natH);
  const drawW = natW * scale;
  const drawH = natH * scale;
  const offX = (rect.width - drawW) * 0.5;
  const offY = (rect.height - drawH) * 0.5;
  const relX = (ev.clientX - rect.left - offX) / drawW;
  const relY = (ev.clientY - rect.top - offY) / drawH;
  if (relX < 0 || relX > 1 || relY < 0 || relY > 1) return null;
  return {
    x: Math.max(0, Math.min(carW, Math.round(relX * carW))),
    y: Math.max(0, Math.min(carH, Math.round(relY * carH))),
    dotX: ev.clientX - wrapRect.left,
    dotY: ev.clientY - wrapRect.top,
  };
}

function showTouchDot(pt, active) {
  const dot = document.getElementById('touchDot');
  if (!dot) return;
  if (pt) {
    dot.style.left = pt.dotX + 'px';
    dot.style.top = pt.dotY + 'px';
  }
  dot.classList.toggle('active', !!active);
}

async function flushTouchQueue() {
  if (touchInFlight) return;
  touchInFlight = true;
  try {
    while (pendingTouchMove || pendingTouchEnd) {
      const next = pendingTouchMove || pendingTouchEnd;
      if (pendingTouchMove) pendingTouchMove = null;
      else pendingTouchEnd = null;
      const res = await postJson('/api/hid/touch', next);
      if (res && res.ok) {
        updateHidHud(`${next.down ? 'TOUCH' : 'UP'} (${res.x}, ${res.y})`);
      } else {
        updateHidHud(`ERR: ${(res && res.error) || 'send failed'}`);
      }
    }
  } catch (e) {
    updateHidHud(`ERR: ${e}`);
  } finally {
    touchInFlight = false;
  }
}

function enqueueTouch(down, pt, isEnd) {
  const pkt = {down: !!down, x: pt.x, y: pt.y};
  if (isEnd) {
    pendingTouchEnd = pkt;
  } else if (!touchInFlight && !pendingTouchEnd) {
    pendingTouchMove = pkt;
  } else if (pendingTouchEnd) {
    return;
  } else {
    pendingTouchMove = pkt;
  }
  flushTouchQueue();
}

async function sendHardKey(action) {
  const res = await postJson('/api/hid/hardkey', {action});
  if (res && res.ok) {
    updateHidHud(`HARDKEY=${action} OK`);
  } else {
    updateHidHud(`HARDKEY=${action} ERR: ${(res && res.error) || 'failed'}`);
  }
  refresh();
}

(function bindVideoTouch() {
  const img = document.getElementById('mjpg');
  img.addEventListener('pointerdown', (ev) => {
    if (ev.button !== 0 && ev.pointerType === 'mouse') return;
    const pt = clientToCarCoords(ev);
    if (!pt) return;
    ev.preventDefault();
    activePointerId = ev.pointerId;
    lastTouchPt = pt;
    try { img.setPointerCapture(ev.pointerId); } catch (e) {}
    lastMoveSentAt = performance.now();
    showTouchDot(pt, true);
    enqueueTouch(true, pt, false);
  });
  img.addEventListener('pointermove', (ev) => {
    if (activePointerId !== ev.pointerId) return;
    const now = performance.now();
    if (now - lastMoveSentAt < 30) return;
    const pt = clientToCarCoords(ev);
    if (!pt) return;
    lastMoveSentAt = now;
    lastTouchPt = pt;
    showTouchDot(pt, true);
    enqueueTouch(true, pt, false);
  });
  function handleEnd(ev) {
    if (activePointerId !== ev.pointerId) return;
    activePointerId = null;
    try { img.releasePointerCapture(ev.pointerId); } catch (e) {}
    const pt = clientToCarCoords(ev) || lastTouchPt || {x: currentCarDims[0] >> 1, y: currentCarDims[1] >> 1, dotX: 0, dotY: 0};
    lastTouchPt = null;
    showTouchDot(pt, false);
    enqueueTouch(false, pt, true);
  }
  img.addEventListener('pointerup', handleEnd);
  img.addEventListener('pointercancel', handleEnd);
})();
async function applyPreset(kind) {
  if (kind === 'viewareas') {
    await postJson('/api/config', {mode:'viewareas', omit_echo_conn_id:true, strict_reject_nonstandard:false, auto_events:true});
  } else {
    await postJson('/api/config', {mode:'baseline', omit_echo_conn_id:false, strict_reject_nonstandard:false, auto_events:true});
  }
  refresh();
}
async function saveCfg() {
  await postJson('/api/config', {
    mode: document.getElementById('cfgMode').value,
    omit_echo_conn_id: document.getElementById('cfgOmit').checked,
    strict_reject_nonstandard: document.getElementById('cfgStrict').checked,
    auto_events: document.getElementById('cfgAutoEv').checked,
  });
  refresh();
}
let audioPlaying = false;
let audioCtx = null;
let audioAbort = null;
let nextPlayTime = 0;

function stopLowLatencyAudio() {
  audioPlaying = false;
  if (audioAbort) {
    try { audioAbort.abort(); } catch (e) {}
    audioAbort = null;
  }
  if (audioCtx) {
    try { audioCtx.close(); } catch (e) {}
    audioCtx = null;
  }
  nextPlayTime = 0;
  const el = document.getElementById('liveAudio');
  if (el) {
    el.pause();
    el.removeAttribute('src');
    el.load();
    el.style.display = 'none';
  }
  const btn = document.getElementById('audioPlayBtn');
  if (btn) btn.textContent = '🔊 开启电脑低延迟播音 (PCM 48kHz)';
}

async function startLowLatencyPcmLoop(ctx, controller) {
  let leftover = new Uint8Array(0);
  try {
    const resp = await fetch('/audio.pcm?t=' + Date.now(), { signal: controller.signal, cache: 'no-store' });
    if (!resp.ok || !resp.body || !resp.body.getReader) {
      throw new Error('ReadableStream unavailable');
    }
    const reader = resp.body.getReader();
    while (audioPlaying && !controller.signal.aborted) {
      const { value, done } = await reader.read();
      if (done || !audioPlaying || controller.signal.aborted) break;
      if (!value || value.length === 0) continue;

      let combined;
      if (leftover.length > 0) {
        combined = new Uint8Array(leftover.length + value.length);
        combined.set(leftover, 0);
        combined.set(value, leftover.length);
      } else {
        combined = value;
      }
      const usableBytes = combined.length - (combined.length % 4);
      leftover = usableBytes < combined.length ? combined.slice(usableBytes) : new Uint8Array(0);
      if (usableBytes < 4) continue;

      const numSamples = usableBytes / 4;
      const buf = ctx.createBuffer(2, numSamples, 48000);
      const ch0 = buf.getChannelData(0);
      const ch1 = buf.getChannelData(1);
      const view = new DataView(combined.buffer, combined.byteOffset, usableBytes);
      for (let i = 0; i < numSamples; i++) {
        ch0[i] = view.getInt16(i * 4, true) / 32768.0;
        ch1[i] = view.getInt16(i * 4 + 2, true) / 32768.0;
      }

      const now = ctx.currentTime;
      if (nextPlayTime < now + 0.005 || nextPlayTime > now + 0.25) {
        nextPlayTime = now + 0.06;
      }
      const src = ctx.createBufferSource();
      src.buffer = buf;
      src.connect(ctx.destination);
      src.start(nextPlayTime);
      nextPlayTime += buf.duration;
    }
    try { reader.cancel(); } catch (e) {}
  } catch (err) {
    if (audioPlaying && !controller.signal.aborted) {
      setTimeout(() => {
        if (audioPlaying && audioCtx) {
          const nextCtrl = new AbortController();
          audioAbort = nextCtrl;
          startLowLatencyPcmLoop(audioCtx, nextCtrl);
        }
      }, 300);
    }
  }
}

function toggleAudioPlay() {
  const el = document.getElementById('liveAudio');
  const btn = document.getElementById('audioPlayBtn');
  if (!btn) return;
  if (!audioPlaying) {
    const Ctx = window.AudioContext || window.webkitAudioContext;
    if (Ctx && window.fetch && window.AbortController) {
      audioPlaying = true;
      btn.textContent = '🔇 静音关闭播音 (低延迟)';
      audioCtx = new Ctx({ sampleRate: 48000, latencyHint: 'interactive' });
      audioCtx.resume().catch(() => {});
      nextPlayTime = audioCtx.currentTime + 0.06;
      audioAbort = new AbortController();
      startLowLatencyPcmLoop(audioCtx, audioAbort);
    } else if (el) {
      audioPlaying = true;
      el.src = '/audio.aac?t=' + Date.now();
      el.style.display = 'inline-block';
      el.controls = true;
      el.play().catch(() => {});
      btn.textContent = '🔇 静音关闭播音';
    }
  } else {
    stopLowLatencyAudio();
  }
}

async function clearPairing() { await postJson('/api/clear_pairing', {}); refresh(); }
async function runSelfTest() {
  const res = await postJson('/api/self_test', {});
  document.getElementById('evStatus').textContent = res.ok ? 'Self-test launched...' : ('Self-test err: ' + res.error);
}
function badge(el, text, cls) {
  el.textContent = text; el.className = 'pill ' + (cls || '');
}
async function refresh() {
  try {
    const s = await (await fetch('/api/state')).json();
    const p = s.ports || {};
    document.getElementById('netInfo').textContent =
      `LAN IP: ${(s.lan_ips||[]).join(', ') || '127.0.0.1'} | RTSP:${p.rtsp} Event:${p.event} Video:${p.data} Audio:${p.audio||'-'} TelUDP:${p.telephony||'-'}/${p.telephony_control||'-'} TimingUDP:${p.timing} KeepAliveUDP:${p.keepalive} | Paired:${(s.paired_controllers||[]).length}`;

    if (document.activeElement.id !== 'cfgMode') document.getElementById('cfgMode').value = s.config.mode;
    document.getElementById('cfgOmit').checked = !!s.config.omit_echo_conn_id;
    document.getElementById('cfgStrict').checked = !!s.config.strict_reject_nonstandard;
    document.getElementById('cfgAutoEv').checked = !!s.config.auto_events;

    const sess = s.session, v = s.video, a = s.audio || {}, sudp = s.session_udp || {};
    if (Array.isArray(sess.expected_display_dims) && sess.expected_display_dims.length === 2) {
      currentCarDims = sess.expected_display_dims;
    }
    hidTouchTotal = sess.hid_touch_tx || 0;
    hidKeyTotal = sess.hid_hardkey_tx || 0;
    updateHidHud();
    badge(document.getElementById('bSession'), sess.connected ? `SESSION #${sess.session_num} (${sess.peer_addr})` : `IDLE (LAST #${sess.session_num})`, sess.connected ? 'ok' : '');
    badge(document.getElementById('bVideo'), v.decoded_frames > 0 ? `DECODED ${v.decoded_frames}F @ ${v.live_fps}FPS` : 'WAITING VIDEO', v.decoded_frames > 0 ? 'ok' : '');
    badge(
      document.getElementById('bAudio'),
      a.decrypt_ok > 0 ? `AUDIO AAC ${a.live_kbps || 0}kbps (Lv ${a.audio_level_pct || 0}%)` : (sess.audio_setup_seen ? 'AUDIO ARMED' : 'AUDIO IDLE'),
      a.decrypt_errors > 0 ? 'err' : (a.decrypt_ok > 0 ? 'ok' : (sess.audio_setup_seen ? 'warn' : ''))
    );
    const audioTelEl = document.getElementById('audioTelemetry');
    if (audioTelEl) {
      audioTelEl.textContent = a.decrypt_ok > 0
        ? `MainHighAudio(102) 已解密 ${a.decrypt_ok} 帧 | 错 ${a.decrypt_errors || 0} | ${a.live_kbps || 0} kbps | 电平 ${a.audio_level_pct || 0}% (PT=${a.last_pt} seq=${a.last_seq})`
        : (sess.audio_setup_seen ? 'MainHighAudio SETUP 200 OK，等待手机 AAC-LC 音频帧...' : '音频流空闲 (MainHighAudio type=102)');
    }
    const telEl = document.getElementById('telephonyTelemetry');
    if (telEl) {
      const tel = s.telephony || {};
      telEl.textContent = tel.setup_count > 0
        ? `Telephony(100) ${tel.active ? '通话中' : '已挂断'} | conn=${tel.stream_conn_id} | 下行解密=${tel.dl_decrypt_ok}/${tel.dl_packets_rx} 错=${tel.dl_decrypt_errors} RTCP=${tel.rtcp_sync_rx} | 上行TX=${tel.ul_packets_tx}`
        : '通话音频空闲 (Telephony type=100 UDP)';
    }
    const bq = document.getElementById('bFrameQuality');
    if (v.decoded_frames === 0) badge(bq, 'NO PIXELS', '');
    else if (v.all_black) badge(bq, 'ALL BLACK!', 'err');
    else if (v.all_flat) badge(bq, v.animating ? 'FLAT FRAMES' : 'STATIC FLAT GRAY (std=0)', 'warn');
    else badge(bq, v.animating ? 'ANIMATING VIDEO' : 'NON-BLACK STATIC', 'ok');

    const metrics = [
      ['分辨率', v.width ? `${v.width}x${v.height}` : '-'],
      ['码流状态', v.encrypted ? `AEAD conn=${v.stream_conn_id}` : 'Plaintext/Idle'],
      ['接收 / 解码帧', `${v.video_frames_rx} / ${v.decoded_frames}`],
      ['码率 / FPS', `${v.live_kbps} kbps / ${v.live_fps}`],
      ['Y (亮度)', v.y ? `${v.y.min}..${v.y.max} (std=${v.y.std})` : '-'],
      ['U / V (色度)', (v.u && v.v) ? `U:${v.u.mean} V:${v.v.mean}` : '-'],
      ['NTP / UDP KA', `NTP ${sudp.timing_rx||0}/${sudp.timing_tx||0} | KA ${sudp.keepalive_rx||0}`],
      ['Op5 心跳 / 解码错', `${v.keepalive_with_body_count} / ${(v.decode_errors||[]).length}`],
    ];
    document.getElementById('vidMetrics').innerHTML = metrics.map(([k,val]) => `<div class="metric"><div class="k">${k}</div><div class="v">${val}</div></div>`).join('');

    const altMetaEl = document.getElementById('altVidMeta');
    if (altMetaEl) {
      const av = s.alt_video || {};
      altMetaEl.textContent = av.decoded_frames > 0
        ? `type=111 已解码 ${av.decoded_frames} 帧 (${av.width}x${av.height} · ${av.live_fps} fps · ${av.live_kbps} kbps · conn=${av.stream_conn_id})`
        : '等待副屏推流 (开启设置中 altScreen 开关并在车机切至仪表盘地图)...';
    }
    const hudEl = document.getElementById('hudStatus');
    if (hudEl) {
      const hd = sess.hud || {};
      const u5201 = hd.latest_5201 || {};
      const m0 = (hd.maneuvers || {})['0'] || {};
      hudEl.textContent = hd.rx_5201 > 0
        ? `HUD (iAP2): 已订阅=${hd.subscribed} | 1D02:${hd.rx_1d02} 5201:${hd.rx_5201} 5202:${hd.rx_5202} 5204:${hd.rx_5204} | state=${u5201.route_state} road=${u5201.current_road_name||'-'} -> ${m0.after_road_name||'-'} (${u5201.dist_to_maneuver_string||'-'} / rem=${u5201.distance_string||'-'})`
        : `HUD (iAP2 RouteGuidance): subscribed=${!!hd.subscribed} | 1D02:${hd.rx_1d02||0} 5201:${hd.rx_5201||0} 5202:${hd.rx_5202||0} 5204:${hd.rx_5204||0}`;
    }
    const sc = s.scorecard || {summary:{}, items:[]};
    const sm = sc.summary || {};
    const sumCls = (sm.fail > 0) ? 'err' : ((sm.warn > 0) ? 'warn' : (sm.pass > 0 ? 'ok' : ''));
    badge(document.getElementById('scoreSummary'), `PASS:${sm.pass||0} WARN:${sm.warn||0} FAIL:${sm.fail||0} WAIT:${sm.pending||0}`, sumCls);
    document.getElementById('scorecardGrid').innerHTML = (sc.items || []).map(it => {
      const cls = it.status === 'PASS' ? 'ok' : (it.status === 'WARN' ? 'warn' : (it.status === 'FAIL' ? 'err' : ''));
      return `<div class="check" title="${it.detail}" style="align-items:center;gap:6px;"><span style="overflow:hidden;text-overflow:ellipsis;">${it.label}<br><small style="color:var(--muted)">${it.detail}</small></span><span class="pill ${cls}">${it.status}</span></div>`;
    }).join('');

    const scen = s.scenario || {};
    const stepLines = (scen.steps || []).map(st => `${st.ok == null ? '[SKIP]' : st.ok ? '[PASS]' : '[FAIL]'} ${st.name}: ${st.detail}`);
    document.getElementById('scenarioPre').textContent = scen.status && scen.status !== 'idle'
      ? `状态: ${scen.status.toUpperCase()} (${scen.started_utc || ''} -> ${scen.ended_utc || '...'})\n` + stepLines.join('\n')
      : '尚未运行 9 步全场景回放';

    const checks = [
      ['Pair-Setup M1-M6', sess.pair_setup_ok ? 'PASS' : 'IDLE/SKIP'],
      ['Pair-Verify M1-M4', sess.pair_verify_ok ? 'PASS' : 'NO'],
      ['HAP Control AEAD', sess.control_encrypted ? 'ACTIVE' : 'NO'],
      ['HAP Events AEAD', sess.event_encrypted ? 'ACTIVE' : 'NO'],
      ['SETUP /', sess.session_setup_seen ? '200 OK' : 'NO'],
      ['GET /info', sess.info_served ? '200 OK' : 'NO'],
      ['RECORD /', sess.record_seen ? '200 OK' : 'NO'],
      ['SETUP /1', sess.stream_setup_seen ? '200 OK' : 'NO'],
      ['Event 5001', sess.event_connected ? 'CONNECTED' : 'NO'],
      ['TEARDOWN', sess.teardown_received ? 'RECEIVED' : 'NO'],
    ];
    document.getElementById('checksGrid').innerHTML = checks.map(([k,val]) => `<div class="check"><span>${k}</span><strong>${val}</strong></div>`).join('');

    document.getElementById('findingsPre').textContent = JSON.stringify({
      crypto_checks: sess.crypto_checks,
      protocol_findings: sess.protocol_findings,
      stream_errors: v.stream_errors,
      decode_errors: v.decode_errors,
      stream_warnings: v.stream_warnings,
    }, null, 2);

    document.getElementById('statsPre').textContent = JSON.stringify({
      latest_sender_stats: v.latest_sender_stats,
      nal_type_counts: v.nal_type_counts,
      rtsp_history: sess.rtsp_history,
      events_sent: sess.events_sent,
    }, null, 2);

    document.getElementById('logsPre').textContent = (s.logs || []).map(l => `[${l.ts}] [${l.stage}] ${l.msg}`).join('\n');
  } catch (e) {}
}
refresh();
setInterval(refresh, 1000);
</script>
</body>
</html>
"""


def main() -> int:
    parser = argparse.ArgumentParser(description="Persistent Windows CarPlay Test Platform")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--rtsp-port", type=int, default=7000)
    parser.add_argument("--event-port", type=int, default=5001)
    parser.add_argument("--data-port", type=int, default=6030)
    parser.add_argument("--alt-data-port", type=int, default=6031)
    parser.add_argument("--audio-port", type=int, default=6040)
    parser.add_argument("--telephony-port", type=int, default=6050)
    parser.add_argument("--telephony-control-port", type=int, default=6051)
    parser.add_argument("--timing-port", type=int, default=6020)
    parser.add_argument("--keepalive-port", type=int, default=5020)
    parser.add_argument("--web-port", type=int, default=8765)
    parser.add_argument("--mode", choices=["baseline", "viewareas"], default="baseline")
    parser.add_argument("--ix-cluster-safe-area", action="store_true",
                        help="Use the BMW iX instrument safe area 612x526+514+192 in viewareas mode")
    parser.add_argument("--omit-echo-conn-id", action="store_true")
    parser.add_argument("--strict-reject-nonstandard", action="store_true")
    parser.add_argument("--no-auto-events", dest="auto_events", action="store_false")
    parser.set_defaults(auto_events=True)
    parser.add_argument(
        "--state-dir",
        default=str(Path(__file__).resolve().parent / "win_test_platform_state"),
    )
    parser.add_argument("--java-classes-dir", default="")
    parser.add_argument(
        "--jbr-java",
        default=r"C:\Program Files\Android\Android Studio\jbr\bin\java.exe",
    )
    args = parser.parse_args()

    try:
        CarPlayTestPlatform(args).start()
        return 0
    except Exception:
        traceback.print_exc()
        return 1


if __name__ == "__main__":
    sys.exit(main())
