#!/usr/bin/env python3
"""
Independent H.264 Annex-B Bitstream Verifier & Pixel Inspector.

Primary verification uses FFmpeg/libavcodec via PyAV (`uv run --with av --no-project`)
to decode every frame, detect decoder faults, compute Y/U/V luma/chroma statistics
(checking for all-black or flat solid-color frames and inter-frame animation deltas),
and save frame 0 as a PPM image.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path
from typing import Any, Dict, List


def split_annexb_nals(data: bytes) -> List[bytes]:
    starts: List[int] = []
    sc_lens: List[int] = []
    i = 0
    n = len(data)
    while i + 2 < n:
        if data[i] == 0 and data[i + 1] == 0:
            if data[i + 2] == 1:
                starts.append(i + 3)
                sc_lens.append(3)
                i += 3
                continue
            if i + 3 < n and data[i + 2] == 0 and data[i + 3] == 1:
                starts.append(i + 4)
                sc_lens.append(4)
                i += 4
                continue
        i += 1
    out: List[bytes] = []
    for idx, begin in enumerate(starts):
        end = (starts[idx + 1] - sc_lens[idx + 1]) if (idx + 1 < len(starts)) else n
        while end > begin and data[end - 1] == 0:
            end -= 1
        if end > begin:
            out.append(data[begin:end])
    return out


def _plane_bytes_no_stride(plane: Any, width: int, height: int) -> bytes:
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


def _plane_stats(data: bytes, np_mod: Any) -> Dict[str, float]:
    if np_mod is not None:
        arr = np_mod.frombuffer(data, dtype=np_mod.uint8)
        return {
            "min": int(arr.min()),
            "max": int(arr.max()),
            "mean": round(float(arr.mean()), 3),
            "std": round(float(arr.std()), 3),
        }
    n = len(data)
    mn = min(data)
    mx = max(data)
    mean = sum(data) / max(1, n)
    # Sampled std if numpy unavailable
    step = max(1, n // 50000)
    samples = data[::step]
    s_mean = sum(samples) / len(samples)
    var = sum((b - s_mean) ** 2 for b in samples) / len(samples)
    return {
        "min": mn,
        "max": mx,
        "mean": round(mean, 3),
        "std": round(var ** 0.5, 3),
    }


def _mean_abs_diff(a: bytes, b: bytes, np_mod: Any) -> float:
    if len(a) != len(b) or not a:
        return -1.0
    if np_mod is not None:
        aa = np_mod.frombuffer(a, dtype=np_mod.uint8).astype(np_mod.int16)
        bb = np_mod.frombuffer(b, dtype=np_mod.uint8).astype(np_mod.int16)
        return round(float(np_mod.abs(aa - bb).mean()), 4)
    step = max(1, len(a) // 50000)
    diffs = [abs(a[i] - b[i]) for i in range(0, len(a), step)]
    return round(sum(diffs) / len(diffs), 4)


def verify_file(h264_path: Path, dump_ppm: Path | None) -> Dict[str, Any]:
    raw = h264_path.read_bytes() if h264_path.exists() else b""
    nals = split_annexb_nals(raw)
    nal_counts: Dict[str, int] = {}
    for nal in nals:
        nt = str(nal[0] & 0x1F)
        nal_counts[nt] = nal_counts.get(nt, 0) + 1

    result: Dict[str, Any] = {
        "file": str(h264_path),
        "bytes": len(raw),
        "annexb_nal_count": len(nals),
        "annexb_nal_type_counts": nal_counts,
        "ffmpeg_decoded": False,
        "decoded_frames": 0,
        "decode_errors": [],
        "frame_samples": [],
        "unique_y_md5s": 0,
        "all_black": None,
        "all_flat": None,
        "animates_between_frames": None,
    }
    if not raw:
        result["decode_errors"].append("empty_h264_file")
        return result

    try:
        import av  # type: ignore
    except ImportError as exc:
        result["decode_errors"].append(f"pyav_unavailable:{exc}")
        return result

    try:
        import numpy as np_mod  # type: ignore
    except ImportError:
        np_mod = None

    av.logging.set_level(av.logging.WARNING)
    y_md5s = set()
    frame0_y: bytes | None = None
    max_diff_from_frame0 = 0.0

    container = av.open(str(h264_path), format="h264")
    try:
        vstream = container.streams.video[0]
        result["ffmpeg_decoded"] = True
        result["codec_name"] = vstream.codec_context.name

        def process_frame(frame: Any) -> None:
            nonlocal frame0_y, max_diff_from_frame0
            idx = result["decoded_frames"]
            result["decoded_frames"] += 1
            yuv = frame.reformat(format="yuv420p") if frame.format.name != "yuv420p" else frame
            w, h = yuv.width, yuv.height
            y_bytes = _plane_bytes_no_stride(yuv.planes[0], w, h)
            u_bytes = _plane_bytes_no_stride(yuv.planes[1], w // 2, h // 2)
            v_bytes = _plane_bytes_no_stride(yuv.planes[2], w // 2, h // 2)

            y_hash = hashlib.md5(y_bytes).hexdigest()[:12]
            y_md5s.add(y_hash)
            diff0 = 0.0
            if frame0_y is None:
                frame0_y = y_bytes
            else:
                diff0 = _mean_abs_diff(frame0_y, y_bytes, np_mod)
                if diff0 > max_diff_from_frame0:
                    max_diff_from_frame0 = diff0

            if idx == 0 and dump_ppm is not None:
                rgb = frame.reformat(format="rgb24")
                rgb_bytes = _plane_bytes_no_stride(rgb.planes[0], w, h)
                dump_ppm.parent.mkdir(parents=True, exist_ok=True)
                with open(dump_ppm, "wb") as pf:
                    pf.write(f"P6\n{w} {h}\n255\n".encode("ascii"))
                    pf.write(rgb_bytes)
                result["dumped_ppm"] = str(dump_ppm)

            if idx < 10 or idx % 20 == 0:
                y_st = _plane_stats(y_bytes, np_mod)
                u_st = _plane_stats(u_bytes, np_mod)
                v_st = _plane_stats(v_bytes, np_mod)
                result["frame_samples"].append(
                    {
                        "index": idx,
                        "width": w,
                        "height": h,
                        "pix_fmt": yuv.format.name,
                        "y": y_st,
                        "u": u_st,
                        "v": v_st,
                        "y_md5": y_hash,
                        "mean_abs_diff_vs_frame0": diff0,
                    }
                )

        for packet in container.demux(vstream):
            try:
                for frame in packet.decode():
                    process_frame(frame)
            except av.EOFError:
                pass
            except Exception as exc:
                result["decode_errors"].append(f"packet_decode:{type(exc).__name__}:{exc}")

        try:
            for frame in vstream.decode(None):
                process_frame(frame)
        except av.EOFError:
            pass
        except Exception as exc:
            result["decode_errors"].append(f"flush_decode:{type(exc).__name__}:{exc}")
    finally:
        container.close()

    result["unique_y_md5s"] = len(y_md5s)
    result["max_luma_diff_vs_frame0"] = max_diff_from_frame0
    if result["frame_samples"]:
        y_max_all = max(s["y"]["max"] for s in result["frame_samples"])
        y_std_all = max(s["y"]["std"] for s in result["frame_samples"])
        result["all_black"] = y_max_all <= 16
        result["all_flat"] = y_std_all == 0.0
        result["animates_between_frames"] = len(y_md5s) > 1 or max_diff_from_frame0 > 0.0
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description="Verify H.264 Annex-B decoding with PyAV/FFmpeg")
    parser.add_argument("h264_path")
    parser.add_argument("--out-json", default="")
    parser.add_argument("--dump-ppm", default="")
    args = parser.parse_args()

    dump_ppm = Path(args.dump_ppm) if args.dump_ppm else None
    summary = verify_file(Path(args.h264_path), dump_ppm)
    text = json.dumps(summary, indent=2)
    if args.out_json:
        out_p = Path(args.out_json)
        out_p.parent.mkdir(parents=True, exist_ok=True)
        out_p.write_text(text, encoding="utf-8")
    print(text)
    return 0 if summary.get("decoded_frames", 0) > 0 and not summary.get("decode_errors") else 1


if __name__ == "__main__":
    sys.exit(main())
