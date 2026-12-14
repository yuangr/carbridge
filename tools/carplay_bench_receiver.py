#!/usr/bin/env python3
"""
Independent Apple AirPlay 2 / CarPlay Receiver & Wire Spec Validator.

Implemented strictly from scratch using Python's `cryptography` and `plistlib`
libraries (zero shared code with the Java probe under test) to empirically
verify:
  - HAP SRP-6a Pair-Setup (M1-M6) & Curve25519/Ed25519 Pair-Verify (M1-M4)
  - HAP AEAD RTSP Control (Control-Salt) & Event Channel (Events-Salt)
  - RTSP Session/Stream SETUP, GET /info, RECORD, POST /command, POST /feedback, TEARDOWN
  - UDP NTP Timing (0xD2 -> 0xD3) & KeepAlive watchdog
  - TCP Screen DataStream (DataStream-Salt<connID> + ChaCha20-Poly1305 AEAD, 128B AAD)
  - VideoConfig (opcode=1, avcC + H.264 SPS geometry match)
  - KeepAlive (opcode=2) & KeepAliveWithBody (opcode=5, ScreenSenderStats bplist)
  - Annex-B (.h264) extraction for independent FFmpeg/libavcodec decoding
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import plistlib
import socket
import struct
import sys
import threading
import time
import traceback
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey,
    Ed25519PublicKey,
)
from cryptography.hazmat.primitives.asymmetric.x25519 import (
    X25519PrivateKey,
    X25519PublicKey,
)
from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

# RFC 3526 Group 15 / RFC 5054 3072-bit MODP Group prime
N_3072_HEX = (
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74"
    "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437"
    "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"
    "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05"
    "98DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB"
    "9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B"
    "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718"
    "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33"
    "A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7"
    "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864"
    "D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E2"
    "08E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF"
)
N_3072 = int(N_3072_HEX, 16)
N_3072_BYTES = N_3072.to_bytes(384, "big")
G_3072 = 5
G_3072_PADDED = G_3072.to_bytes(384, "big")
G_3072_MINIMAL = b"\x05"

# HAP TLV8 tags
TAG_METHOD = 0x00
TAG_IDENTIFIER = 0x01
TAG_SALT = 0x02
TAG_PUBLIC_KEY = 0x03
TAG_PROOF = 0x04
TAG_ENCRYPTED_DATA = 0x05
TAG_STATE = 0x06
TAG_ERROR = 0x07
TAG_RETRY_DELAY = 0x08
TAG_SIGNATURE = 0x0A
TAG_FLAGS = 0x13

TLV_ERR_AUTHENTICATION = 0x02

DISPLAY_UUID_PRIMARY = "13997179-6b5c-4b0c-b182-4de0b4b3ff43"
KNOWN_DONGLE_HARDCODED_MAC = "F8:F6:B7:45:6E:92"


def tlv8_parse(data: bytes) -> Dict[int, bytes]:
    out: Dict[int, bytes] = {}
    i = 0
    while i + 2 <= len(data):
        tag = data[i]
        length = data[i + 1]
        i += 2
        if i + length > len(data):
            raise ValueError(f"Truncated TLV8 item tag={tag} len={length} rem={len(data) - i}")
        chunk = data[i : i + length]
        i += length
        out[tag] = out.get(tag, b"") + chunk
    if i != len(data):
        raise ValueError(f"Trailing byte in TLV8: {len(data) - i}")
    return out


def tlv8_encode(items: List[Tuple[int, bytes]]) -> bytes:
    buf = bytearray()
    for tag, value in items:
        if not value:
            buf.append(tag & 0xFF)
            buf.append(0)
            continue
        pos = 0
        while pos < len(value):
            part = value[pos : pos + 255]
            buf.append(tag & 0xFF)
            buf.append(len(part))
            buf.extend(part)
            pos += len(part)
    return bytes(buf)


def hkdf_sha512(ikm: bytes, salt: bytes, info: bytes, length: int = 32) -> bytes:
    return HKDF(
        algorithm=hashes.SHA512(),
        length=length,
        salt=salt,
        info=info,
    ).derive(ikm)


def encode_hap_nonce(counter: int) -> bytes:
    return b"\x00\x00\x00\x00" + counter.to_bytes(8, "little")


def recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError(f"EOF while reading {len(buf)}/{n} bytes")
        buf.extend(chunk)
    return bytes(buf)


class HapEncryptedTransport:
    """Independent HAP ChaCha20-Poly1305 AEAD transport wrapper."""

    def __init__(self, sock: socket.socket, read_key: bytes, write_key: bytes, name: str):
        self.sock = sock
        self.read_aead = ChaCha20Poly1305(read_key)
        self.write_aead = ChaCha20Poly1305(write_key)
        self.name = name
        self.read_counter = 0
        self.write_counter = 0
        self._buf = bytearray()
        self._write_lock = threading.Lock()
        self._read_lock = threading.Lock()
        self.frames_decrypted = 0
        self.frames_encrypted = 0

    def read_some(self) -> bytes:
        with self._read_lock:
            if self._buf:
                data = bytes(self._buf)
                self._buf.clear()
                return data
            hdr = recv_exact(self.sock, 2)
            # Check accidental plaintext RTSP/HTTP
            if hdr in (b"RT", b"HT", b"PO", b"GE", b"OP", b"SE", b"RE", b"TE"):
                raise ValueError(f"{self.name}: peer sent plaintext prefix {hdr!r} on encrypted channel")
            plain_len = int.from_bytes(hdr, "little")
            if plain_len < 1 or plain_len > 1024:
                raise ValueError(f"{self.name}: invalid HAP block len={plain_len} at ctr={self.read_counter}")
            ct_and_tag = recv_exact(self.sock, plain_len + 16)
            nonce = encode_hap_nonce(self.read_counter)
            self.read_counter += 1
            plain = self.read_aead.decrypt(nonce, ct_and_tag, hdr)
            if len(plain) != plain_len:
                raise ValueError(f"{self.name}: decrypted len mismatch {len(plain)} != {plain_len}")
            self.frames_decrypted += 1
            return plain

    def write_all(self, data: bytes) -> None:
        with self._write_lock:
            pos = 0
            while pos < len(data):
                chunk = data[pos : pos + 1024]
                aad = len(chunk).to_bytes(2, "little")
                nonce = encode_hap_nonce(self.write_counter)
                self.write_counter += 1
                ct_and_tag = self.write_aead.encrypt(nonce, chunk, aad)
                self.sock.sendall(aad + ct_and_tag)
                self.frames_encrypted += 1
                pos += len(chunk)


class BufferedTransportReader:
    """Line + exact-length HTTP/RTSP reader supporting seamless plaintext -> HAP switch."""

    def __init__(self, sock: socket.socket):
        self.sock = sock
        self.hap: Optional[HapEncryptedTransport] = None
        self.buf = bytearray()

    def enable_hap(self, hap: HapEncryptedTransport) -> None:
        self.hap = hap

    def write_all(self, data: bytes) -> None:
        if self.hap is not None:
            self.hap.write_all(data)
        else:
            self.sock.sendall(data)

    def _fill(self) -> bool:
        if self.hap is not None:
            try:
                chunk = self.hap.read_some()
            except EOFError:
                return False
            self.buf.extend(chunk)
            return True
        chunk = self.sock.recv(4096)
        if not chunk:
            return False
        self.buf.extend(chunk)
        return True

    def read_http_message(self) -> Optional[Dict[str, Any]]:
        """Reads an RTSP/HTTP request OR response."""
        while True:
            idx = self.buf.find(b"\r\n\r\n")
            sep_len = 4
            if idx < 0:
                idx = self.buf.find(b"\n\n")
                sep_len = 2
            if idx >= 0:
                raw_hdr = bytes(self.buf[:idx])
                del self.buf[: idx + sep_len]
                break
            if len(self.buf) > 16384:
                raise ValueError("HTTP/RTSP header > 16KB")
            if not self._fill():
                if not self.buf:
                    return None
                raise EOFError(f"Truncated HTTP/RTSP header ({len(self.buf)} bytes)")

        hdr_text = raw_hdr.decode("latin-1")
        lines = hdr_text.replace("\r\n", "\n").split("\n")
        start_line = lines[0].strip()
        headers: Dict[str, str] = {}
        for line in lines[1:]:
            if ":" in line:
                k, v = line.split(":", 1)
                headers[k.strip().lower()] = v.strip()

        content_len = int(headers.get("content-length", "0") or "0")
        if content_len > 2 * 1024 * 1024:
            raise ValueError(f"Content-Length too large: {content_len}")
        while len(self.buf) < content_len:
            if not self._fill():
                raise EOFError(f"Truncated body {len(self.buf)}/{content_len}")
        body = bytes(self.buf[:content_len])
        del self.buf[:content_len]
        return {
            "start_line": start_line,
            "headers": headers,
            "body": body,
        }


class BitReader:
    def __init__(self, data: bytes):
        self.data = data
        self.bit_pos = 0

    def read_bit(self) -> int:
        byte_idx = self.bit_pos >> 3
        if byte_idx >= len(self.data):
            raise ValueError("SPS RBSP bit overread")
        bit = (self.data[byte_idx] >> (7 - (self.bit_pos & 7))) & 1
        self.bit_pos += 1
        return bit

    def read_bits(self, n: int) -> int:
        val = 0
        for _ in range(n):
            val = (val << 1) | self.read_bit()
        return val

    def read_ue(self) -> int:
        zeros = 0
        while self.read_bit() == 0:
            zeros += 1
            if zeros > 31:
                raise ValueError("Invalid Exp-Golomb code")
        if zeros == 0:
            return 0
        return (1 << zeros) - 1 + self.read_bits(zeros)

    def read_se(self) -> int:
        code = self.read_ue()
        return (code + 1) >> 1 if (code & 1) else -(code >> 1)


def rbsp_from_nal(nal: bytes) -> bytes:
    out = bytearray()
    zero_cnt = 0
    i = 0
    while i < len(nal):
        b = nal[i]
        if zero_cnt == 2 and b == 0x03:
            zero_cnt = 0
            i += 1
            continue
        out.append(b)
        zero_cnt = zero_cnt + 1 if b == 0 else 0
        i += 1
    return bytes(out)


def parse_h264_sps(sps_nal: bytes) -> Dict[str, Any]:
    rbsp = rbsp_from_nal(sps_nal)
    if len(rbsp) < 4:
        raise ValueError("SPS too short")
    nal_type = rbsp[0] & 0x1F
    if nal_type != 7:
        raise ValueError(f"Expected NAL type 7 (SPS), got {nal_type}")
    br = BitReader(rbsp[1:])
    profile_idc = br.read_bits(8)
    constraint_flags = br.read_bits(8)
    level_idc = br.read_bits(8)
    sps_id = br.read_ue()

    chroma_format_idc = 1
    if profile_idc in (100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135):
        chroma_format_idc = br.read_ue()
        if chroma_format_idc == 3:
            br.read_bit()  # separate_colour_plane_flag
        br.read_ue()  # bit_depth_luma_minus8
        br.read_ue()  # bit_depth_chroma_minus8
        br.read_bit()  # qpprime_y_zero_transform_bypass_flag
        scaling_present = br.read_bit()
        if scaling_present:
            cnt = 8 if chroma_format_idc != 3 else 12
            for idx in range(cnt):
                if br.read_bit():
                    size = 16 if idx < 6 else 64
                    last_scale = 8
                    next_scale = 8
                    for _ in range(size):
                        if next_scale != 0:
                            delta = br.read_se()
                            next_scale = (last_scale + delta + 256) % 256
                        last_scale = next_scale if next_scale != 0 else last_scale

    log2_max_frame_num = br.read_ue() + 4
    poc_type = br.read_ue()
    if poc_type == 0:
        br.read_ue()  # log2_max_pic_order_cnt_lsb_minus4
    elif poc_type == 1:
        br.read_bit()
        br.read_se()
        br.read_se()
        num_ref = br.read_ue()
        for _ in range(num_ref):
            br.read_se()
    max_num_ref_frames = br.read_ue()
    br.read_bit()  # gaps_in_frame_num_value_allowed_flag
    pic_width_mbs = br.read_ue() + 1
    pic_height_map_units = br.read_ue() + 1
    frame_mbs_only = br.read_bit()
    if not frame_mbs_only:
        br.read_bit()
    br.read_bit()  # direct_8x8_inference_flag
    crop = br.read_bit()
    crop_l = crop_r = crop_t = crop_b = 0
    if crop:
        crop_l = br.read_ue()
        crop_r = br.read_ue()
        crop_t = br.read_ue()
        crop_b = br.read_ue()

    sub_w = 2 if chroma_format_idc in (1, 2) else 1
    sub_h = 2 if chroma_format_idc == 1 else 1
    crop_unit_x = sub_w
    crop_unit_y = sub_h * (2 - frame_mbs_only)
    width = pic_width_mbs * 16 - (crop_l + crop_r) * crop_unit_x
    height = (2 - frame_mbs_only) * pic_height_map_units * 16 - (crop_t + crop_b) * crop_unit_y

    return {
        "profile_idc": profile_idc,
        "constraint_flags": constraint_flags,
        "level_idc": level_idc,
        "sps_id": sps_id,
        "chroma_format_idc": chroma_format_idc,
        "log2_max_frame_num": log2_max_frame_num,
        "poc_type": poc_type,
        "max_num_ref_frames": max_num_ref_frames,
        "pic_width_mbs": pic_width_mbs,
        "pic_height_mbs": pic_height_map_units,
        "frame_mbs_only": frame_mbs_only,
        "cropping": [crop_l, crop_r, crop_t, crop_b],
        "width": width,
        "height": height,
    }


def parse_avcc_record(avcc: bytes) -> Dict[str, Any]:
    if len(avcc) < 7 or avcc[0] != 1:
        raise ValueError(f"Invalid avcC version/len: len={len(avcc)} v={avcc[0] if avcc else None}")
    nal_size_len = (avcc[4] & 0x03) + 1
    pos = 5
    sps_count = avcc[pos] & 0x1F
    pos += 1
    sps_list: List[bytes] = []
    for _ in range(sps_count):
        if pos + 2 > len(avcc):
            raise ValueError("Truncated SPS length in avcC")
        ln = struct.unpack(">H", avcc[pos : pos + 2])[0]
        pos += 2
        if pos + ln > len(avcc):
            raise ValueError("Truncated SPS bytes in avcC")
        sps_list.append(avcc[pos : pos + ln])
        pos += ln
    if pos >= len(avcc):
        raise ValueError("Missing PPS count in avcC")
    pps_count = avcc[pos]
    pos += 1
    pps_list: List[bytes] = []
    for _ in range(pps_count):
        if pos + 2 > len(avcc):
            raise ValueError("Truncated PPS length in avcC")
        ln = struct.unpack(">H", avcc[pos : pos + 2])[0]
        pos += 2
        if pos + ln > len(avcc):
            raise ValueError("Truncated PPS bytes in avcC")
        pps_list.append(avcc[pos : pos + ln])
        pos += ln
    sps_parsed = [parse_h264_sps(s) for s in sps_list]
    return {
        "configurationVersion": avcc[0],
        "profileIndication": avcc[1],
        "profileCompatibility": avcc[2],
        "levelIndication": avcc[3],
        "nalSizeLen": nal_size_len,
        "spsCount": len(sps_list),
        "ppsCount": len(pps_list),
        "spsList": sps_list,
        "ppsList": pps_list,
        "spsParsed": sps_parsed,
        "trailingBytes": len(avcc) - pos,
    }


class ScreenStreamValidator:
    """Reads and strictly validates Apple AirPlay 2 128-byte framed TCP screen stream."""

    def __init__(
        self,
        shared_secret: Optional[bytes],
        stream_conn_id: int,
        out_h264_path: Optional[Path],
    ):
        self.shared_secret = shared_secret
        self.stream_conn_id = stream_conn_id if stream_conn_id != 0 else 1
        self.out_h264_path = out_h264_path
        self.data_key: Optional[bytes] = None
        if shared_secret is not None:
            salt = f"DataStream-Salt{self.stream_conn_id}".encode("ascii")
            self.data_key = hkdf_sha512(shared_secret, salt, b"DataStream-Output-Encryption-Key", 32)
            self.aead = ChaCha20Poly1305(self.data_key)
        else:
            self.aead = None

        self.frame_nonce_counter = 0
        self.video_config_count = 0
        self.video_frame_count = 0
        self.keepalive_count = 0
        self.keepalive_with_body_count = 0
        self.last_config: Optional[Dict[str, Any]] = None
        self.last_sps_pps_annexb: bytes = b""
        self.nal_type_counts: Dict[int, int] = {}
        self.keepalive_stats_samples: List[Dict[str, Any]] = []
        self.errors: List[str] = []
        self.warnings: List[str] = []
        self.packet_trace: List[Dict[str, Any]] = []
        self.last_ntp_ts: Optional[int] = None
        self.decrypted_plain_bytes = 0
        self.wire_body_bytes = 0
        self._h264_file = None
        if out_h264_path is not None:
            out_h264_path.parent.mkdir(parents=True, exist_ok=True)
            self._h264_file = open(out_h264_path, "wb")

    def close(self) -> None:
        if self._h264_file is not None:
            self._h264_file.flush()
            self._h264_file.close()
            self._h264_file = None

    def handle_connection(self, sock: socket.socket) -> None:
        sock.settimeout(2.0)
        try:
            while True:
                try:
                    hdr = recv_exact(sock, 128)
                except socket.timeout:
                    continue
                except EOFError:
                    break

                body_size, opcode, sp0, sp1, sp2 = struct.unpack("<IB3B", hdr[:8])
                if body_size > 8 * 1024 * 1024:
                    self.errors.append(f"Packet body_size too big: {body_size}")
                    break
                body = recv_exact(sock, body_size) if body_size > 0 else b""
                self.wire_body_bytes += body_size

                if opcode == 1:  # VideoConfig
                    self._handle_video_config(hdr, body, (sp0, sp1, sp2))
                elif opcode == 0:  # VideoFrame
                    self._handle_video_frame(hdr, body, (sp0, sp1, sp2))
                elif opcode == 2:  # KeepAlive
                    self.keepalive_count += 1
                    if body_size != 0:
                        self.warnings.append(f"KeepAlive(2) had non-zero body {body_size}")
                elif opcode == 5:  # KeepAliveWithBody
                    self._handle_keepalive_with_body(hdr, body, (sp0, sp1, sp2))
                else:
                    self.warnings.append(f"Unexpected ScreenOpCode={opcode} body={body_size}")
        except Exception as exc:
            self.errors.append(f"ScreenStream exception: {type(exc).__name__}: {exc}")

    def _handle_video_config(self, hdr: bytes, body: bytes, sp: Tuple[int, int, int]) -> None:
        self.video_config_count += 1
        ts_u64 = struct.unpack("<Q", hdr[8:16])[0]
        w_f32, h_f32 = struct.unpack("<ff", hdr[16:24])
        tail_nonzero = any(b != 0 for b in hdr[24:128])
        if sp[1] & 0x04 == 0 and self.aead is not None:
            self.warnings.append(f"VideoConfig small_param[1]=0x{sp[1]:02x} missing Encrypted flag 0x04")
        if tail_nonzero:
            self.warnings.append("VideoConfig hdr[24:128] is not all-zero")
        if ts_u64 != 0:
            self.warnings.append(f"VideoConfig params[0]={ts_u64} expected 0")

        try:
            avcc_info = parse_avcc_record(body)
        except Exception as exc:
            self.errors.append(f"VideoConfig avcC parse failed: {exc}")
            return

        if avcc_info["spsParsed"]:
            sps0 = avcc_info["spsParsed"][0]
            if int(w_f32) != sps0["width"] or int(h_f32) != sps0["height"]:
                self.warnings.append(
                    f"VideoConfig dimensions ({w_f32}x{h_f32}) != SPS ({sps0['width']}x{sps0['height']})"
                )

        # Write Annex-B SPS/PPS header so captured .h264 is immediately decodable by FFmpeg
        annexb_hdr = bytearray()
        for s in avcc_info["spsList"]:
            annexb_hdr.extend(b"\x00\x00\x00\x01" + s)
        for p in avcc_info["ppsList"]:
            annexb_hdr.extend(b"\x00\x00\x00\x01" + p)
        self.last_sps_pps_annexb = bytes(annexb_hdr)
        if self._h264_file is not None and self.video_config_count == 1:
            self._h264_file.write(self.last_sps_pps_annexb)

        self.last_config = {
            "width_f32": w_f32,
            "height_f32": h_f32,
            "small_param": list(sp),
            "avcc_len": len(body),
            "nal_size_len": avcc_info["nalSizeLen"],
            "profile": avcc_info["profileIndication"],
            "level": avcc_info["levelIndication"],
            "sps_dims": (
                [avcc_info["spsParsed"][0]["width"], avcc_info["spsParsed"][0]["height"]]
                if avcc_info["spsParsed"]
                else None
            ),
            "trailingBytes": avcc_info["trailingBytes"],
        }
        if len(self.packet_trace) < 12:
            self.packet_trace.append({"op": "VideoConfig", "idx": self.video_config_count, **self.last_config})

    def _handle_video_frame(self, hdr: bytes, body: bytes, sp: Tuple[int, int, int]) -> None:
        if self.video_config_count == 0:
            self.errors.append("VideoFrame received BEFORE any VideoConfig!")

        ntp_ts = struct.unpack("<Q", hdr[8:16])[0]
        if self.last_ntp_ts is not None and ntp_ts < self.last_ntp_ts:
            self.warnings.append(f"VideoFrame NTP timestamp regressed: {ntp_ts} < {self.last_ntp_ts}")
        self.last_ntp_ts = ntp_ts

        if self.aead is not None:
            if sp != (0, 0, 0):
                self.warnings.append(f"Encrypted VideoFrame small_param={sp} expected (0, 0, 0)")
            if len(body) <= 16:
                self.errors.append(f"Encrypted VideoFrame body too short ({len(body)}B)")
                return
            nonce = encode_hap_nonce(self.frame_nonce_counter)
            try:
                plain = self.aead.decrypt(nonce, body, hdr)
            except Exception as exc:
                self.errors.append(
                    f"ChaCha20-Poly1305 VideoFrame decrypt FAILED at ctr={self.frame_nonce_counter} "
                    f"len={len(body)}: {type(exc).__name__}"
                )
                return
            self.frame_nonce_counter += 1
        else:
            plain = body

        self.video_frame_count += 1
        self.decrypted_plain_bytes += len(plain)

        # Parse AVCC length-prefixed NALUs and convert to Annex-B
        nal_len_size = self.last_config["nal_size_len"] if self.last_config else 4
        if nal_len_size != 4:
            self.errors.append(f"Unsupported nalSizeLen={nal_len_size}")
            return
        pos = 0
        nals_in_frame: List[int] = []
        annexb_au = bytearray()
        while pos + 4 <= len(plain):
            nal_len = struct.unpack(">I", plain[pos : pos + 4])[0]
            pos += 4
            if nal_len <= 0 or pos + nal_len > len(plain):
                self.errors.append(
                    f"Frame #{self.video_frame_count}: corrupt AVCC NALU len={nal_len} at pos={pos}/{len(plain)}"
                )
                break
            nal = plain[pos : pos + nal_len]
            pos += nal_len
            nt = nal[0] & 0x1F
            nals_in_frame.append(nt)
            self.nal_type_counts[nt] = self.nal_type_counts.get(nt, 0) + 1
            annexb_au.extend(b"\x00\x00\x00\x01")
            annexb_au.extend(nal)
        if pos != len(plain):
            self.errors.append(f"Frame #{self.video_frame_count}: unparsed trailing bytes {len(plain) - pos}")

        if self._h264_file is not None and annexb_au:
            self._h264_file.write(annexb_au)

        if len(self.packet_trace) < 12:
            self.packet_trace.append(
                {
                    "op": "VideoFrame",
                    "seq": self.video_frame_count - 1,
                    "wire_body": len(body),
                    "plain_len": len(plain),
                    "nal_types": nals_in_frame,
                }
            )

    def _handle_keepalive_with_body(self, hdr: bytes, body: bytes, sp: Tuple[int, int, int]) -> None:
        self.keepalive_with_body_count += 1
        if sp != (0, 0, 0):
            self.warnings.append(f"KeepAliveWithBody small_param={sp} expected (0,0,0)")
        _, p14_len_f32 = struct.unpack("<ff", hdr[120:128])
        if int(round(p14_len_f32)) != len(body):
            self.warnings.append(f"KeepAliveWithBody params[14].f32={p14_len_f32} != body_size={len(body)}")
        try:
            stats = plistlib.loads(body)
        except Exception as exc:
            self.errors.append(f"KeepAliveWithBody bplist decode failed: {exc}")
            return
        if len(self.keepalive_stats_samples) < 5:
            self.keepalive_stats_samples.append(stats)

    def summary(self) -> Dict[str, Any]:
        return {
            "stream_connection_id": self.stream_conn_id,
            "encrypted": self.aead is not None,
            "video_config_count": self.video_config_count,
            "video_frame_count": self.video_frame_count,
            "nonce_counter_end": self.frame_nonce_counter,
            "keepalive_count": self.keepalive_count,
            "keepalive_with_body_count": self.keepalive_with_body_count,
            "decrypted_plain_bytes": self.decrypted_plain_bytes,
            "wire_body_bytes": self.wire_body_bytes,
            "nal_type_counts": {str(k): v for k, v in sorted(self.nal_type_counts.items())},
            "last_config": self.last_config,
            "keepalive_stats_samples": self.keepalive_stats_samples,
            "packet_trace_head": self.packet_trace,
            "errors": self.errors,
            "warnings": self.warnings,
        }


class CarPlayBenchReceiver:
    """Single-session independent AirPlay 2 / CarPlay receiver for bench validation."""

    def __init__(self, args: argparse.Namespace):
        self.args = args
        self.paired_controllers: Dict[str, bytes] = {}
        self.accessory_id = b"AA:BB:CC:DD:EE:FF"

        if args.pairing_file and Path(args.pairing_file).exists():
            saved = json.loads(Path(args.pairing_file).read_text(encoding="utf-8"))
            self.acc_ed_priv = Ed25519PrivateKey.from_private_bytes(bytes.fromhex(saved["accessory_seed"]))
            for cid, ltpk_hex in saved.get("controllers", {}).items():
                self.paired_controllers[cid] = bytes.fromhex(ltpk_hex)
        else:
            self.acc_ed_priv = Ed25519PrivateKey.generate()
        self.acc_ed_pub = self.acc_ed_priv.public_key().public_bytes(
            serialization.Encoding.Raw, serialization.PublicFormat.Raw
        )

        # SRP / Verify state
        self.srp_salt: Optional[bytes] = None
        self.srp_verifier: Optional[int] = None
        self.srp_b: Optional[int] = None
        self.srp_B_bytes: Optional[bytes] = None
        self.srp_K: Optional[bytes] = None
        self.pv_server_x_pub: Optional[bytes] = None
        self.pv_verify_key: Optional[bytes] = None
        self.pv_pending_shared: Optional[bytes] = None
        self.hap_shared_secret: Optional[bytes] = None
        self.pair_verify_ok = False
        self.pair_setup_ok = False

        # Session / Channel sockets & validators
        self.stop_event = threading.Event()
        self.event_listener: Optional[socket.socket] = None
        self.event_port: int = 0
        self.event_sock: Optional[socket.socket] = None
        self.event_hap: Optional[HapEncryptedTransport] = None
        self.event_connected = threading.Event()

        self.timing_sock: Optional[socket.socket] = None
        self.timing_port: int = 0
        self.timing_packets_rx = 0
        self.timing_packets_tx = 0

        self.keepalive_udp_sock: Optional[socket.socket] = None
        self.keepalive_udp_port: int = 0
        self.keepalive_udp_rx = 0

        self.data_listener: Optional[socket.socket] = None
        self.data_port: int = 0
        self.stream_validator: Optional[ScreenStreamValidator] = None
        self.data_thread: Optional[threading.Thread] = None

        # Audit log
        self.audit: Dict[str, Any] = {
            "mode": args.mode,
            "omit_echo_conn_id": args.omit_echo_conn_id,
            "events_key_dir": args.events_key_dir,
            "rtsp_requests": [],
            "events_sent": [],
            "event_acks": [],
            "protocol_findings": [],
            "crypto_checks": {},
            "teardown_received": False,
        }

    def _save_pairing(self) -> None:
        if not self.args.pairing_file:
            return
        p = Path(self.args.pairing_file)
        p.parent.mkdir(parents=True, exist_ok=True)
        seed_raw = self.acc_ed_priv.private_bytes(
            serialization.Encoding.Raw,
            serialization.PrivateFormat.Raw,
            serialization.NoEncryption(),
        )
        data = {
            "accessory_seed": seed_raw.hex(),
            "controllers": {k: v.hex() for k, v in self.paired_controllers.items()},
        }
        p.write_text(json.dumps(data, indent=2), encoding="utf-8")

    def _info_bplist(self) -> bytes:
        base_disp: Dict[str, Any] = {
            "uuid": DISPLAY_UUID_PRIMARY,
            "type": 110,
            "features": 14,
            "primaryInputDevice": 1,
            "maxFPS": 60,
            "physicalWidth": 292,
            "physicalHeight": 109,
        }
        if self.args.mode == "viewareas":
            base_disp["widthPixels"] = 2736
            base_disp["heightPixels"] = 800
            base_disp["viewAreas"] = [
                {
                    "widthPixels": 2736,
                    "heightPixels": 800,
                    "originXPixels": 0,
                    "originYPixels": 0,
                    "statusBarEdge": 3,
                    "safeArea": {
                        "widthPixels": 2736,
                        "heightPixels": 800,
                        "originXPixels": 0,
                        "originYPixels": 0,
                    },
                }
            ]
            base_disp["initialViewArea"] = 0
        else:
            base_disp["widthPixels"] = 2732
            base_disp["heightPixels"] = 794

        info = {
            "deviceID": "AA:BB:CC:DD:EE:FF",
            "macAddress": "AA:BB:CC:DD:EE:FF",
            "model": "MGU48,1",
            "manufacturer": "BMW",
            "name": "BMW_Bench_MGU48",
            "sourceVersion": "450.14",
            "features": 0x5A7FFFF7,
            "statusFlags": 0x44,
            "pk": self.acc_ed_pub,
            "pi": "e8d7f570-1234-4a5b-9abc-001122334455",
            "displays": [base_disp],
        }
        return plistlib.dumps(info, fmt=plistlib.FMT_BINARY)

    def _start_udp_channels(self) -> None:
        self.timing_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.timing_sock.bind((self.args.host, 0))
        self.timing_sock.settimeout(0.5)
        self.timing_port = self.timing_sock.getsockname()[1]

        self.keepalive_udp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.keepalive_udp_sock.bind((self.args.host, 0))
        self.keepalive_udp_sock.settimeout(0.5)
        self.keepalive_udp_port = self.keepalive_udp_sock.getsockname()[1]

        threading.Thread(target=self._timing_loop, daemon=True).start()
        threading.Thread(target=self._keepalive_udp_loop, daemon=True).start()

    def _timing_loop(self) -> None:
        while not self.stop_event.is_set() and self.timing_sock:
            try:
                pkt, addr = self.timing_sock.recvfrom(512)
            except socket.timeout:
                continue
            except OSError:
                break
            self.timing_packets_rx += 1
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
                self.timing_sock.sendto(bytes(resp), addr)
                self.timing_packets_tx += 1

    def _keepalive_udp_loop(self) -> None:
        while not self.stop_event.is_set() and self.keepalive_udp_sock:
            try:
                pkt, addr = self.keepalive_udp_sock.recvfrom(512)
            except socket.timeout:
                continue
            except OSError:
                break
            self.keepalive_udp_rx += 1
            if len(pkt) >= 4:
                self.keepalive_udp_sock.sendto(pkt[:4], addr)

    def _start_event_listener(self) -> None:
        self.event_listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.event_listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.event_listener.bind((self.args.host, 0))
        self.event_listener.listen(2)
        self.event_port = self.event_listener.getsockname()[1]
        threading.Thread(target=self._accept_event_loop, daemon=True).start()

    def _accept_event_loop(self) -> None:
        assert self.event_listener is not None
        self.event_listener.settimeout(0.5)
        while not self.stop_event.is_set():
            try:
                conn, _ = self.event_listener.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            conn.settimeout(3.0)
            self.event_sock = conn
            if self.hap_shared_secret is not None:
                k_read_events = hkdf_sha512(self.hap_shared_secret, b"Events-Salt", b"Events-Write-Encryption-Key", 32)
                k_write_events = hkdf_sha512(self.hap_shared_secret, b"Events-Salt", b"Events-Read-Encryption-Key", 32)
                if self.args.events_key_dir == "swapped":
                    k_read_events, k_write_events = k_write_events, k_read_events
                self.event_hap = HapEncryptedTransport(conn, k_read_events, k_write_events, "Events")
            self.event_connected.set()
            break

    def _send_event_command(self, cseq: int, payload_dict: Dict[str, Any]) -> None:
        if not self.event_connected.wait(timeout=3.0) or not self.event_sock:
            self.audit["protocol_findings"].append(f"event_send_skipped:{payload_dict.get('type')}:not_connected")
            return
        body = plistlib.dumps(payload_dict, fmt=plistlib.FMT_BINARY)
        hdr = (
            f"POST /command RTSP/1.0\r\n"
            f"CSeq: {cseq}\r\n"
            f"Content-Type: application/x-apple-binary-plist\r\n"
            f"Content-Length: {len(body)}\r\n\r\n"
        ).encode("ascii")
        raw = hdr + body
        if self.event_hap is not None:
            self.event_hap.write_all(raw)
        else:
            self.event_sock.sendall(raw)
        self.audit["events_sent"].append({"cseq": cseq, "type": payload_dict.get("type")})

        # Read 200 OK ACK from controller EventChannelListener
        reader = BufferedTransportReader(self.event_sock)
        reader.hap = self.event_hap
        ack = reader.read_http_message()
        ack_body_parsed = None
        if ack and ack["body"]:
            try:
                ack_body_parsed = plistlib.loads(ack["body"])
            except Exception as exc:
                ack_body_parsed = {"parse_error": str(exc)}
        self.audit["event_acks"].append(
            {
                "cseq": cseq,
                "type": payload_dict.get("type"),
                "ack_start_line": ack["start_line"] if ack else None,
                "ack_body_len": len(ack["body"]) if ack else 0,
                "ack_body": ack_body_parsed,
            }
        )

    def _start_data_listener(self, stream_conn_id: int) -> None:
        if self.data_listener is not None:
            return
        self.data_listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.data_listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.data_listener.bind((self.args.host, 0))
        self.data_listener.listen(4)
        self.data_port = self.data_listener.getsockname()[1]

        out_path = Path(self.args.out_h264) if self.args.out_h264 else None
        self.stream_validator = ScreenStreamValidator(
            self.hap_shared_secret if self.pair_verify_ok else None,
            stream_conn_id,
            out_path,
        )

        def accept_data():
            assert self.data_listener is not None and self.stream_validator is not None
            self.data_listener.settimeout(0.5)
            while not self.stop_event.is_set():
                try:
                    conn, _ = self.data_listener.accept()
                except socket.timeout:
                    continue
                except OSError:
                    break
                self.stream_validator.handle_connection(conn)
                try:
                    conn.close()
                except OSError:
                    pass

        self.data_thread = threading.Thread(target=accept_data, daemon=True)
        self.data_thread.start()

    def _trigger_bmw_event_sequence(self) -> None:
        seq = self.args.event_sequence
        if seq == "none":
            return

        def worker():
            time.sleep(0.15)
            try:
                if seq == "bmw_baseline":
                    # Mirror v0.1.119 scenario: forceKeyFrame triggers deferred SETUP /1,
                    # then requestUI triggers modesChanged + keyframe burst.
                    self._send_event_command(1, {"type": "forceKeyFrame"})
                    time.sleep(0.45)
                    self._send_event_command(
                        2,
                        {"type": "requestUI", "params": {"url": "mobilephone:"}},
                    )
                    time.sleep(0.35)
                    self._send_event_command(
                        3,
                        {
                            "type": "changeModes",
                            "params": {
                                "resources": [
                                    {"resourceID": 1, "transferType": 3, "transferPriority": 500, "takeConstraint": 2, "borrowConstraint": 2},
                                    {"resourceID": 2, "transferType": 1, "transferPriority": 500},
                                ]
                            },
                        },
                    )
                elif seq == "bmw_viewareas":
                    self._send_event_command(1, {"type": "forceKeyFrame"})
                    time.sleep(0.30)
                    self._send_event_command(
                        2,
                        {"type": "changeUIContext", "params": {"uuid": DISPLAY_UUID_PRIMARY}},
                    )
                    time.sleep(0.30)
                    self._send_event_command(3, {"type": "requestUI"})
            except Exception as exc:
                self.audit["protocol_findings"].append(f"event_sequence_error:{type(exc).__name__}:{exc}")

        threading.Thread(target=worker, daemon=True).start()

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
        hdr = ("\r\n".join(lines) + "\r\n\r\n").encode("ascii")
        return hdr + body

    def _handle_pair_setup(self, body: bytes) -> Tuple[str, bytes]:
        tlv = tlv8_parse(body)
        state = tlv.get(TAG_STATE, b"\x00")[0]

        if state == 1:
            method = tlv.get(TAG_METHOD, b"\x00")[0]
            flags = tlv.get(TAG_FLAGS, b"\x00")[0] if TAG_FLAGS in tlv else 0
            self.audit["crypto_checks"]["pair_setup_m1"] = {"method": method, "flags": flags}

            self.srp_salt = os.urandom(16)
            inner = hashlib.sha512(b"Pair-Setup:3939").digest()
            x = int.from_bytes(hashlib.sha512(self.srp_salt + inner).digest(), "big")
            self.srp_verifier = pow(G_3072, x, N_3072)
            k = int.from_bytes(hashlib.sha512(N_3072_BYTES + G_3072_PADDED).digest(), "big")
            while True:
                self.srp_b = int.from_bytes(os.urandom(32), "big")
                if self.srp_b <= 0:
                    continue
                B = (k * self.srp_verifier + pow(G_3072, self.srp_b, N_3072)) % N_3072
                if B % N_3072 == 0:
                    continue
                B_bytes = B.to_bytes(384, "big")
                if B_bytes[0] != 0:
                    self.srp_B_bytes = B_bytes
                    break

            resp_tlv = tlv8_encode(
                [
                    (TAG_STATE, b"\x02"),
                    (TAG_PUBLIC_KEY, self.srp_B_bytes),
                    (TAG_SALT, self.srp_salt),
                ]
            )
            return "200 OK", resp_tlv

        if state == 3:
            assert self.srp_salt and self.srp_verifier and self.srp_b and self.srp_B_bytes
            a_pub_bytes = tlv.get(TAG_PUBLIC_KEY, b"")
            client_m1 = tlv.get(TAG_PROOF, b"")
            if len(a_pub_bytes) != 384 or len(client_m1) != 64:
                self.audit["crypto_checks"]["pair_setup_m3"] = "invalid_lengths"
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))])

            A = int.from_bytes(a_pub_bytes, "big")
            if A % N_3072 == 0:
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))])

            u = int.from_bytes(hashlib.sha512(a_pub_bytes + self.srp_B_bytes).digest(), "big")
            S = pow((A * pow(self.srp_verifier, u, N_3072)) % N_3072, self.srp_b, N_3072)
            K = hashlib.sha512(S.to_bytes(384, "big")).digest()
            self.srp_K = K

            hn = hashlib.sha512(N_3072_BYTES).digest()
            hg = hashlib.sha512(G_3072_MINIMAL).digest()
            hxor = bytes(a ^ b for a, b in zip(hn, hg))
            hu = hashlib.sha512(b"Pair-Setup").digest()
            expected_m1 = hashlib.sha512(
                hxor + hu + self.srp_salt + a_pub_bytes + self.srp_B_bytes + K
            ).digest()

            if not hmac.compare_digest(client_m1, expected_m1):
                self.audit["crypto_checks"]["pair_setup_m3"] = "proof_mismatch"
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))])

            server_m2 = hashlib.sha512(a_pub_bytes + client_m1 + K).digest()
            self.audit["crypto_checks"]["pair_setup_m3"] = "verified_ok"
            return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_PROOF, server_m2)])

        if state == 5:
            assert self.srp_K
            enc = tlv.get(TAG_ENCRYPTED_DATA, b"")
            session_key = hkdf_sha512(self.srp_K, b"Pair-Setup-Encrypt-Salt", b"Pair-Setup-Encrypt-Info", 32)
            try:
                plain = ChaCha20Poly1305(session_key).decrypt(b"\x00\x00\x00\x00PS-Msg05", enc, None)
            except Exception as exc:
                self.audit["crypto_checks"]["pair_setup_m5"] = f"decrypt_failed:{exc}"
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x06"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))])

            inner = tlv8_parse(plain)
            ctrl_id_bytes = inner.get(TAG_IDENTIFIER, b"")
            ctrl_ltpk = inner.get(TAG_PUBLIC_KEY, b"")
            ctrl_sig = inner.get(TAG_SIGNATURE, b"")
            ctrl_x = hkdf_sha512(
                self.srp_K,
                b"Pair-Setup-Controller-Sign-Salt",
                b"Pair-Setup-Controller-Sign-Info",
                32,
            )
            try:
                Ed25519PublicKey.from_public_bytes(ctrl_ltpk).verify(
                    ctrl_sig, ctrl_x + ctrl_id_bytes + ctrl_ltpk
                )
            except Exception as exc:
                self.audit["crypto_checks"]["pair_setup_m5"] = f"ed25519_verify_failed:{exc}"
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x06"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))])

            ctrl_id = ctrl_id_bytes.decode("utf-8", errors="replace")
            self.paired_controllers[ctrl_id] = ctrl_ltpk
            self._save_pairing()
            self.pair_setup_ok = True
            self.audit["crypto_checks"]["pair_setup_m5"] = f"verified_and_saved:{ctrl_id}"

            acc_x = hkdf_sha512(
                self.srp_K,
                b"Pair-Setup-Accessory-Sign-Salt",
                b"Pair-Setup-Accessory-Sign-Info",
                32,
            )
            acc_sig = self.acc_ed_priv.sign(acc_x + self.accessory_id + self.acc_ed_pub)
            m6_inner = tlv8_encode(
                [
                    (TAG_IDENTIFIER, self.accessory_id),
                    (TAG_PUBLIC_KEY, self.acc_ed_pub),
                    (TAG_SIGNATURE, acc_sig),
                ]
            )
            m6_enc = ChaCha20Poly1305(session_key).encrypt(b"\x00\x00\x00\x00PS-Msg06", m6_inner, None)
            return "200 OK", tlv8_encode([(TAG_STATE, b"\x06"), (TAG_ENCRYPTED_DATA, m6_enc)])

        return "400 Bad Request", b""

    def _handle_pair_verify(self, body: bytes) -> Tuple[str, bytes, Optional[bytes]]:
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
            self.pv_server_x_pub = server_x_pub
            self.pv_client_x_pub = client_x_pub
            self.pv_verify_key = vkey
            self.pv_pending_shared = shared

            msg = server_x_pub + self.accessory_id + client_x_pub
            sig = self.acc_ed_priv.sign(msg)
            inner = tlv8_encode([(TAG_IDENTIFIER, self.accessory_id), (TAG_SIGNATURE, sig)])
            enc = ChaCha20Poly1305(vkey).encrypt(b"\x00\x00\x00\x00PV-Msg02", inner, None)
            self.audit["crypto_checks"]["pair_verify_m1"] = "sent_m2"
            return "200 OK", tlv8_encode([(TAG_STATE, b"\x02"), (TAG_PUBLIC_KEY, server_x_pub), (TAG_ENCRYPTED_DATA, enc)]), None

        if state == 3:
            assert self.pv_verify_key and self.pv_server_x_pub and self.pv_pending_shared
            enc = tlv.get(TAG_ENCRYPTED_DATA, b"")
            try:
                plain = ChaCha20Poly1305(self.pv_verify_key).decrypt(b"\x00\x00\x00\x00PV-Msg03", enc, None)
            except Exception as exc:
                self.audit["crypto_checks"]["pair_verify_m3"] = f"decrypt_failed:{exc}"
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))]), None

            inner = tlv8_parse(plain)
            ctrl_id_bytes = inner.get(TAG_IDENTIFIER, b"")
            ctrl_sig = inner.get(TAG_SIGNATURE, b"")
            ctrl_id = ctrl_id_bytes.decode("utf-8", errors="replace")
            ltpk = self.paired_controllers.get(ctrl_id)
            if ltpk is None:
                self.audit["crypto_checks"]["pair_verify_m3"] = f"unknown_controller:{ctrl_id}"
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))]), None

            msg = self.pv_client_x_pub + ctrl_id_bytes + self.pv_server_x_pub
            try:
                Ed25519PublicKey.from_public_bytes(ltpk).verify(ctrl_sig, msg)
            except Exception as exc:
                self.audit["crypto_checks"]["pair_verify_m3"] = f"ed25519_failed:{exc}"
                return "200 OK", tlv8_encode([(TAG_STATE, b"\x04"), (TAG_ERROR, bytes([TLV_ERR_AUTHENTICATION]))]), None

            self.pair_verify_ok = True
            self.hap_shared_secret = self.pv_pending_shared
            self.audit["crypto_checks"]["pair_verify_m3"] = f"verified_ok:{ctrl_id}"
            return "200 OK", tlv8_encode([(TAG_STATE, b"\x04")]), self.hap_shared_secret

        return "400 Bad Request", b"", None

    def _audit_setup_plist(self, path: str, req: Dict[str, Any], pl: Dict[str, Any]) -> None:
        dev_id = pl.get("deviceID") or req["headers"].get("x-apple-device-id")
        if dev_id == KNOWN_DONGLE_HARDCODED_MAC:
            self.audit["protocol_findings"].append(
                f"SETUP {path}: hardcoded commercial dongle MAC {KNOWN_DONGLE_HARDCODED_MAC}"
            )
        if "streams" in pl and "screenStreams" in pl:
            self.audit["protocol_findings"].append(
                f"SETUP {path}: non-standard dual keys sent simultaneously (streams + screenStreams)"
            )
        for s_key in ("streams", "screenStreams"):
            if isinstance(pl.get(s_key), list):
                for item in pl[s_key]:
                    if isinstance(item, dict) and "uuid" in item and "displayUUID" in item:
                        self.audit["protocol_findings"].append(
                            f"SETUP {path} ({s_key}): sent both uuid and displayUUID"
                        )

    def serve(self) -> int:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((self.args.host, self.args.rtsp_port))
        srv.listen(2)
        srv.settimeout(self.args.timeout_sec)
        bound_port = srv.getsockname()[1]
        print(f"READY_PORT={bound_port}", flush=True)

        try:
            conn, addr = srv.accept()
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            conn.settimeout(self.args.timeout_sec)
            reader = BufferedTransportReader(conn)

            while not self.stop_event.is_set():
                try:
                    msg = reader.read_http_message()
                except (EOFError, socket.timeout):
                    break
                if msg is None:
                    break

                parts = msg["start_line"].split(" ", 2)
                if len(parts) < 3:
                    break
                method, target, proto = parts[0], parts[1], parts[2]
                cseq = msg["headers"].get("cseq")
                ua = msg["headers"].get("user-agent", "")

                # Parse target path
                path = target
                if "://" in target:
                    after_scheme = target.split("://", 1)[1]
                    slash = after_scheme.find("/")
                    path = after_scheme[slash:] if slash >= 0 else "/"

                rec_entry: Dict[str, Any] = {
                    "method": method,
                    "path": path,
                    "cseq": cseq,
                    "ua": ua,
                    "hap_encrypted": reader.hap is not None,
                    "body_len": len(msg["body"]),
                }

                encrypt_after_secret: Optional[bytes] = None
                resp_bytes = b""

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
                    st_line, tlv_resp = self._handle_pair_setup(msg["body"])
                    resp_bytes = self._build_rtsp_response(
                        proto, st_line, cseq, "application/octet-stream", tlv_resp
                    )
                elif method == "POST" and path == "/pair-verify":
                    st_line, tlv_resp, secret = self._handle_pair_verify(msg["body"])
                    encrypt_after_secret = secret
                    resp_bytes = self._build_rtsp_response(
                        proto, st_line, cseq, "application/octet-stream", tlv_resp
                    )
                elif method == "POST" and path == "/auth-setup":
                    rec_entry["auth_setup_len"] = len(msg["body"])
                    resp_bytes = self._build_rtsp_response(
                        proto, "200 OK", cseq, "application/octet-stream", b"\x00" * 32
                    )
                elif method == "GET" and path == "/info":
                    info_body = self._info_bplist()
                    resp_bytes = self._build_rtsp_response(
                        proto, "200 OK", cseq, "application/x-apple-binary-plist", info_body
                    )
                elif method == "SETUP" and path == "/":
                    pl = plistlib.loads(msg["body"]) if msg["body"] else {}
                    rec_entry["plist_keys"] = sorted(pl.keys())
                    self._audit_setup_plist(path, msg, pl)
                    self._start_udp_channels()
                    self._start_event_listener()
                    rsp_dict: Dict[str, Any] = {
                        "eventPort": self.event_port,
                        "timingPort": self.timing_port,
                        "keepAlivePort": self.keepalive_udp_port,
                    }
                    if self.args.mode == "viewareas" and "features" in pl:
                        rsp_dict["enabledFeatures"] = list(pl["features"])
                    resp_bytes = self._build_rtsp_response(
                        proto,
                        "200 OK",
                        cseq,
                        "application/x-apple-binary-plist",
                        plistlib.dumps(rsp_dict, fmt=plistlib.FMT_BINARY),
                    )
                elif method == "SETUP":
                    pl = plistlib.loads(msg["body"]) if msg["body"] else {}
                    rec_entry["plist_keys"] = sorted(pl.keys())
                    self._audit_setup_plist(path, msg, pl)

                    conn_id = 1
                    stream_type = 110
                    for sk in ("streams", "screenStreams"):
                        if isinstance(pl.get(sk), list) and pl[sk]:
                            first = pl[sk][0]
                            if isinstance(first, dict):
                                conn_id = int(first.get("streamConnectionID", conn_id))
                                stream_type = int(first.get("type", stream_type))
                                break

                    self._start_data_listener(conn_id)
                    stream_desc: Dict[str, Any] = {"type": stream_type, "dataPort": self.data_port}
                    if not self.args.omit_echo_conn_id:
                        stream_desc["streamConnectionID"] = conn_id
                        rsp_dict = {"streams": [stream_desc]}
                    else:
                        # Mimic BMW MGU22/48 real quirk: screenStreams key without streamConnectionID
                        rsp_dict = {"screenStreams": [stream_desc]}
                    rec_entry["assigned_data_port"] = self.data_port
                    rec_entry["stream_conn_id"] = conn_id
                    resp_bytes = self._build_rtsp_response(
                        proto,
                        "200 OK",
                        cseq,
                        "application/x-apple-binary-plist",
                        plistlib.dumps(rsp_dict, fmt=plistlib.FMT_BINARY),
                    )
                elif method == "RECORD":
                    resp_bytes = self._build_rtsp_response(proto, "200 OK", cseq)
                    self.audit["rtsp_requests"].append(rec_entry)
                    reader.write_all(resp_bytes)
                    self._trigger_bmw_event_sequence()
                    continue
                elif method == "POST" and path == "/command":
                    pl = plistlib.loads(msg["body"]) if msg["body"] else {}
                    rec_entry["command_type"] = pl.get("type")
                    rec_entry["plist"] = pl
                    resp_bytes = self._build_rtsp_response(
                        proto,
                        "200 OK",
                        cseq,
                        "application/x-apple-binary-plist",
                        plistlib.dumps({}, fmt=plistlib.FMT_BINARY),
                    )
                elif method == "POST" and path == "/feedback":
                    resp_bytes = self._build_rtsp_response(
                        proto,
                        "200 OK",
                        cseq,
                        "application/x-apple-binary-plist",
                        plistlib.dumps({}, fmt=plistlib.FMT_BINARY),
                    )
                elif method == "TEARDOWN":
                    self.audit["teardown_received"] = True
                    self.audit["rtsp_requests"].append(rec_entry)
                    resp_bytes = self._build_rtsp_response(proto, "200 OK", cseq)
                    try:
                        reader.write_all(resp_bytes)
                    except OSError:
                        pass
                    break
                else:
                    resp_bytes = self._build_rtsp_response(proto, "501 Not Implemented", cseq)

                self.audit["rtsp_requests"].append(rec_entry)
                reader.write_all(resp_bytes)

                if encrypt_after_secret is not None:
                    # server=True: server reads Write-Encryption-Key, writes Read-Encryption-Key
                    ctrl_read = hkdf_sha512(
                        encrypt_after_secret, b"Control-Salt", b"Control-Write-Encryption-Key", 32
                    )
                    ctrl_write = hkdf_sha512(
                        encrypt_after_secret, b"Control-Salt", b"Control-Read-Encryption-Key", 32
                    )
                    reader.enable_hap(HapEncryptedTransport(conn, ctrl_read, ctrl_write, "Control"))

            try:
                conn.close()
            except OSError:
                pass
        finally:
            self.stop_event.set()
            for s in (
                self.event_sock,
                self.event_listener,
                self.timing_sock,
                self.keepalive_udp_sock,
                self.data_listener,
                srv,
            ):
                if s is not None:
                    try:
                        s.close()
                    except OSError:
                        pass
            if self.data_thread is not None:
                self.data_thread.join(timeout=2.0)
            if self.stream_validator is not None:
                self.stream_validator.close()

        self.audit["timing_packets_rx"] = self.timing_packets_rx
        self.audit["timing_packets_tx"] = self.timing_packets_tx
        self.audit["keepalive_udp_rx"] = self.keepalive_udp_rx
        self.audit["event_channel_encrypted"] = self.event_hap is not None
        if self.event_hap is not None:
            self.audit["event_hap_stats"] = {
                "encrypted_sent": self.event_hap.frames_encrypted,
                "decrypted_rx": self.event_hap.frames_decrypted,
            }
        self.audit["screen_stream"] = (
            self.stream_validator.summary() if self.stream_validator else None
        )

        if self.args.report_json:
            rp = Path(self.args.report_json)
            rp.parent.mkdir(parents=True, exist_ok=True)
            rp.write_text(
                json.dumps(
                    self.audit,
                    indent=2,
                    default=lambda o: o.hex() if isinstance(o, (bytes, bytearray)) else str(o),
                ),
                encoding="utf-8",
            )

        return 0


def main() -> int:
    parser = argparse.ArgumentParser(description="Independent CarPlay/AirPlay 2 Receiver Validator")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--rtsp-port", type=int, default=7000)
    parser.add_argument("--mode", choices=["baseline", "viewareas"], default="baseline")
    parser.add_argument("--omit-echo-conn-id", action="store_true")
    parser.add_argument("--pairing-file", default="")
    parser.add_argument("--events-key-dir", choices=["catplay", "swapped"], default="catplay")
    parser.add_argument(
        "--event-sequence",
        choices=["auto", "bmw_baseline", "bmw_viewareas", "none"],
        default="auto",
    )
    parser.add_argument("--out-h264", default="")
    parser.add_argument("--report-json", default="")
    parser.add_argument("--timeout-sec", type=float, default=20.0)
    args = parser.parse_args()
    if args.event_sequence == "auto":
        args.event_sequence = "bmw_viewareas" if args.mode == "viewareas" else "bmw_baseline"

    try:
        return CarPlayBenchReceiver(args).serve()
    except Exception:
        traceback.print_exc()
        return 1


if __name__ == "__main__":
    sys.exit(main())
