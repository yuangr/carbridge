import argparse
import plistlib
import struct
import sys
import tempfile
import unittest
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parents[1]
TOOLS_DIR = ROOT_DIR / "tools"
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from carplay_test_platform import ActiveSessionContext, CarPlayTestPlatform  # noqa: E402


def _make_platform(tmp_dir: str, mode: str = "viewareas") -> CarPlayTestPlatform:
    args = argparse.Namespace(
        host="127.0.0.1",
        rtsp_port=0,
        event_port=0,
        data_port=0,
        audio_port=0,
        timing_port=0,
        keepalive_port=0,
        web_port=0,
        mode=mode,
        omit_echo_conn_id=(mode == "viewareas"),
        strict_reject_nonstandard=False,
        auto_events=True,
        state_dir=tmp_dir,
        java_classes_dir="",
        jbr_java="",
    )
    return CarPlayTestPlatform(args)


def _base_video_snap(**overrides):
    snap = {
        "active": True,
        "encrypted": True,
        "stream_conn_id": 1,
        "video_config_count": 1,
        "video_config_dims": [2736, 800],
        "video_config_flags": 0x04,
        "first_frame_has_idr": True,
        "last_frame_ts": 1000,
        "non_monotonic_ts_count": 0,
        "video_frames_rx": 30,
        "decoded_frames": 30,
        "keepalive_count": 0,
        "keepalive_with_body_count": 2,
        "wire_bytes": 50000,
        "plain_bytes": 48000,
        "nonce_counter": 30,
        "width": 2736,
        "height": 800,
        "sps_dims": [2736, 800],
        "profile": 66,
        "level": 42,
        "nal_type_counts": {"7": 2, "8": 2, "5": 2, "1": 28},
        "latest_sender_stats": {"encoderCurrentFPS": 20},
        "y": {"min": 40, "max": 230, "mean": 110.0, "std": 25.0},
        "u": {"min": 100, "max": 140, "mean": 120.0, "std": 5.0},
        "v": {"min": 110, "max": 200, "mean": 150.0, "std": 12.0},
        "all_black": False,
        "all_flat": False,
        "animating": True,
        "live_fps": 20.0,
        "live_kbps": 900.0,
        "decode_errors": [],
        "stream_errors": [],
        "stream_warnings": [],
    }
    snap.update(overrides)
    return snap


class TestWinPlatformConformance(unittest.TestCase):
    def test_info_bplist_viewareas_matches_bmw_mgu48(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            plat = _make_platform(tmp, mode="viewareas")
            s = ActiveSessionContext(1)
            raw = plat._info_bplist(s)
            info = plistlib.loads(raw)

            self.assertEqual(info["model"], "MGU-48")
            self.assertEqual(info["manufacturer"], "BMW Group")
            self.assertEqual(info["name"], "CarPlay")
            self.assertEqual(info["sourceVersion"], "450.14")
            self.assertEqual(s.expected_display_dims, [2736, 800])

            displays = info["displays"]
            self.assertEqual(len(displays), 3)
            self.assertEqual((displays[0]["widthPixels"], displays[0]["heightPixels"]), (2736, 800))
            sa0 = displays[0]["viewAreas"][0]["safeArea"]
            self.assertEqual(
                (sa0["widthPixels"], sa0["heightPixels"], sa0["originXPixels"], sa0["originYPixels"]),
                (2732, 794, 4, 4),
            )
            self.assertEqual((displays[1]["widthPixels"], displays[1]["heightPixels"]), (1920, 900))
            self.assertEqual((displays[2]["widthPixels"], displays[2]["heightPixels"]), (1930, 716))

    def test_info_bplist_baseline_single_display(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            plat = _make_platform(tmp, mode="baseline")
            s = ActiveSessionContext(1)
            raw = plat._info_bplist(s)
            info = plistlib.loads(raw)

            self.assertEqual(s.expected_display_dims, [2732, 794])
            displays = info["displays"]
            self.assertEqual(len(displays), 1)
            self.assertEqual((displays[0]["widthPixels"], displays[0]["heightPixels"]), (2732, 794))
            self.assertNotIn("viewAreas", displays[0])

    def test_scorecard_all_pass_and_loopback_timing_exempt(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            plat = _make_platform(tmp, mode="viewareas")
            s = ActiveSessionContext(1)
            s.peer_addr = "127.0.0.1:54321"
            s.expected_display_dims = [2736, 800]
            s.pair_verify_ok = True
            s.control_encrypted = True
            s.event_hap = object()  # type: ignore[assignment]
            s.session_setup_seen = True
            s.stream_setup_seen = True
            s.accepted_setup_clean = True
            s.events_sent = [{"cseq": 2, "type": "requestUI"}]
            s.client_commands = [
                {
                    "ts_mono": 1.0,
                    "type": "modesChanged",
                    "params": {"resources": [{"resourceID": 1, "entity": 1, "permanentEntity": 1}]},
                }
            ]
            s.event_acks = [
                {
                    "cseq": 3,
                    "type": "changeModes",
                    "transfer_types": {1: 3},
                    "ack_body": {"status": 0, "params": {"resources": [{"resourceID": 1, "entity": 2, "permanentEntity": 1}]}},
                },
                {
                    "cseq": 4,
                    "type": "changeModes",
                    "transfer_types": {1: 4},
                    "ack_body": {"status": 0, "params": {"resources": [{"resourceID": 1, "entity": 1, "permanentEntity": 1}]}},
                },
                {
                    "cseq": 5,
                    "type": "changeModes",
                    "transfer_types": {1: 1},
                    "ack_body": {"status": 0, "params": {"resources": [{"resourceID": 1, "entity": 2, "permanentEntity": 2}]}},
                },
            ]

            sc = plat.compute_conformance_scorecard(s, _base_video_snap())
            self.assertEqual(sc["summary"], {"pass": 10, "warn": 0, "fail": 0, "pending": 0})

    def test_scorecard_warn_and_fail_detection(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            plat = _make_platform(tmp, mode="viewareas")
            s = ActiveSessionContext(2)
            s.peer_addr = "172.16.222.105:50000"
            s.expected_display_dims = [2736, 800]
            s.pair_verify_ok = True
            s.control_encrypted = True
            s.event_hap = object()  # type: ignore[assignment]
            s.session_setup_seen = True
            s.stream_setup_seen = True
            s.accepted_setup_clean = False
            s.post_take_modes_fight = True
            s.protocol_findings = [
                "SETUP /: hardcoded commercial dongle MAC F8:F6:B7:45:6E:92",
                "SETUP /1: non-standard dual keys (streams + screenStreams)",
            ]
            s.event_acks = [
                {
                    "cseq": 3,
                    "type": "changeModes",
                    "transfer_types": {1: 3},
                    "ack_body": {"status": 0, "params": {"resources": [{"resourceID": 1, "entity": 1, "permanentEntity": 1}]}},
                }
            ]

            v_snap = _base_video_snap(video_config_count=2, sps_dims=[2732, 794], video_config_dims=[2732, 794])
            sc = plat.compute_conformance_scorecard(s, v_snap)
            by_key = {it["key"]: it["status"] for it in sc["items"]}

            self.assertEqual(by_key["single_video_config"], "WARN")
            self.assertEqual(by_key["device_identity"], "WARN")
            self.assertEqual(by_key["setup_stream_schema"], "WARN")
            self.assertEqual(by_key["resolution_match"], "FAIL")
            self.assertEqual(by_key["change_modes_acks"], "FAIL")
            self.assertEqual(by_key["keepalive_timing"], "WARN")

    def test_build_state_snapshot_fresh_session(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            plat = _make_platform(tmp, mode="viewareas")
            snap = plat.build_state_snapshot()
            self.assertIn("scorecard", snap)
            self.assertIn("scenario", snap)
            self.assertEqual(snap["session"]["stream_setup_count"], 0)
            self.assertEqual(snap["session"]["stream_teardown_count"], 0)
            self.assertEqual(snap["session"]["seen_stream_conn_ids"], [])
            self.assertFalse(snap["session"]["reused_stream_conn_id"])
            self.assertFalse(snap["session"]["disable_bluetooth_seen"])
            self.assertFalse(snap["session"]["iap2_tunnel_handshake_ok"])
            self.assertFalse(snap["session"]["audio_setup_seen"])
            self.assertIn("audio", snap)
            self.assertEqual(snap["audio"]["decrypt_ok"], 0)
            self.assertEqual(snap["scorecard"]["summary"]["pending"], 10)

    def test_scorecard_fails_on_reused_stream_conn_id_and_passes_monotonic(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            plat = _make_platform(tmp, mode="baseline")
            s = ActiveSessionContext(3)
            s.peer_addr = "127.0.0.1:54321"
            s.expected_display_dims = [2732, 794]
            s.pair_verify_ok = True
            s.control_encrypted = True
            s.event_hap = object()  # type: ignore[assignment]
            s.session_setup_seen = True
            s.stream_setup_seen = True
            s.accepted_setup_clean = True
            s.events_sent = [{"cseq": 2, "type": "requestUI"}]
            s.client_commands = [
                {
                    "ts_mono": 1.0,
                    "type": "modesChanged",
                    "params": {"resources": [{"resourceID": 1, "entity": 1, "permanentEntity": 1}]},
                }
            ]
            s.event_acks = [
                {
                    "cseq": 3,
                    "type": "changeModes",
                    "transfer_types": {1: 1},
                    "ack_body": {"status": 0, "params": {"resources": [{"resourceID": 1, "entity": 2, "permanentEntity": 2}]}},
                }
            ]
            v_snap = _base_video_snap(video_config_dims=[2732, 794], sps_dims=[2732, 794])

            s.seen_stream_conn_ids = [1, 2, 3]
            s.reused_stream_conn_id = False
            sc_ok = plat.compute_conformance_scorecard(s, v_snap)
            self.assertEqual(sc_ok["summary"], {"pass": 10, "warn": 0, "fail": 0, "pending": 0})

            s.seen_stream_conn_ids = [1, 1]
            s.reused_stream_conn_id = True
            sc_bad = plat.compute_conformance_scorecard(s, v_snap)
            by_key = {it["key"]: it["status"] for it in sc_bad["items"]}
            self.assertEqual(by_key["setup_stream_schema"], "FAIL")

    def test_baseline_auto_events_keep_live_stream_without_borrow(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            plat = _make_platform(tmp, mode="baseline")
            s = ActiveSessionContext(4)
            s.connected = True
            s.event_sock = object()  # type: ignore[assignment]
            sent_types = []

            def fake_send(ev_type: str, params=None):
                sent_types.append(ev_type)
                return {"ok": True}

            plat.send_event_to_active_session = fake_send  # type: ignore[method-assign]
            worker = plat._trigger_auto_events(s)
            if worker is not None:
                worker.join(timeout=3.0)
            self.assertEqual(sent_types, ["forceKeyFrame", "requestUI"])
            self.assertNotIn("changeModes", sent_types)

    def test_info_bplist_includes_hid_descriptors_matching_mode(self) -> None:
        for mode, exp_dims in (("baseline", (2732, 794)), ("viewareas", (2736, 800))):
            with tempfile.TemporaryDirectory() as tmp:
                plat = _make_platform(tmp, mode=mode)
                s = ActiveSessionContext(5)
                info = plistlib.loads(plat._info_bplist(s))
                hids = info.get("hidDevices", [])
                self.assertEqual(len(hids), 2)
                touch_dev, key_dev = hids[0], hids[1]
                self.assertEqual(touch_dev["uuid"], "hid-touchscreen-main")
                self.assertEqual(touch_dev["name"], "TouchInputDescriptor")
                self.assertIsInstance(touch_dev["hidDescriptor"], bytes)
                self.assertGreater(len(touch_dev["hidDescriptor"]), 40)
                self.assertIn(struct.pack("<H", exp_dims[0]), touch_dev["hidDescriptor"])
                self.assertIn(struct.pack("<H", exp_dims[1]), touch_dev["hidDescriptor"])
                self.assertEqual(key_dev["uuid"], "hid-knob-controller")
                self.assertEqual(key_dev["name"], "HardKeyInputDescriptor")
                self.assertIsInstance(key_dev["hidDescriptor"], bytes)
                self.assertGreater(len(key_dev["hidDescriptor"]), 20)

    def test_send_hid_touch_and_hardkey_payloads(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            plat = _make_platform(tmp, mode="baseline")
            plat.session.expected_display_dims = [2732, 794]
            sent = []

            def fake_send(ev_type: str, params=None, quiet: bool = False):
                sent.append((ev_type, params, quiet))
                return {"ok": True}

            plat.send_event_to_active_session = fake_send  # type: ignore[method-assign]

            res_down = plat.send_hid_touch(down=True, x=1366, y=397)
            self.assertTrue(res_down["ok"])
            self.assertEqual((res_down["x"], res_down["y"]), (1366, 397))
            self.assertEqual(sent[-1][0], "hidSendReport")
            self.assertTrue(sent[-1][2])
            self.assertEqual(sent[-1][1]["uuid"], "hid-touchscreen-main")
            self.assertEqual(sent[-1][1]["hidReport"], struct.pack("<BHH", 1, 1366, 397))

            res_clamp = plat.send_hid_touch(down=False, x=9999, y=-10)
            self.assertEqual((res_clamp["x"], res_clamp["y"]), (2732, 0))
            self.assertEqual(sent[-1][1]["hidReport"], struct.pack("<BHH", 0, 2732, 0))

            res_back = plat.send_hid_hardkey("back")
            self.assertTrue(res_back["ok"])
            self.assertEqual(sent[-2][1]["uuid"], "hid-knob-controller")
            self.assertEqual(sent[-2][1]["hidReport"], struct.pack("<Bbbb", 0x04, 0, 0, 0))
            self.assertEqual(sent[-1][1]["hidReport"], struct.pack("<Bbbb", 0x00, 0, 0, 0))

            res_wheel = plat.send_hid_hardkey("scroll_up")
            self.assertTrue(res_wheel["ok"])
            self.assertEqual(sent[-1][1]["hidReport"], struct.pack("<Bbbb", 0x00, 0, 0, -1))

    def test_info_and_main_high_audio_decrypt_and_scorecard(self) -> None:
        from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305

        with tempfile.TemporaryDirectory() as tmp:
            plat = _make_platform(tmp, mode="baseline")
            s = ActiveSessionContext(6)
            info = plistlib.loads(plat._info_bplist(s))
            fmts = info.get("audioFormats", [])
            self.assertTrue(
                any(
                    isinstance(f, dict)
                    and f.get("type") == 102
                    and (int(f.get("audioOutputFormats", 0)) & 0x00800000) != 0
                    for f in fmts
                )
            )

            shk = bytes(range(32))
            plat.audio_hub.reset_session(shk=shk, stream_conn_id=102)
            plain_aac = b"\x21\x10\x04\x60\x8c\x1c\xde\xad\xbe\xef"
            rtp_hdr = struct.pack(">BBHII", 0x80, 0xE7, 7, 2048, 0x43415250)
            aad = rtp_hdr[4:12]
            nonce8 = struct.pack("<Q", 3)
            nonce12 = b"\x00\x00\x00\x00" + nonce8
            ct = ChaCha20Poly1305(shk).encrypt(nonce12, plain_aac, aad)
            adts = plat.audio_hub.process_packet(rtp_hdr + ct + nonce8)
            self.assertIsNotNone(adts)
            assert adts is not None
            self.assertEqual(len(adts), 7 + len(plain_aac))
            self.assertEqual(adts[0], 0xFF)
            self.assertEqual(adts[1], 0xF1)
            self.assertEqual(adts[7:], plain_aac)
            snap = plat.audio_hub.snapshot()
            self.assertEqual(snap["decrypt_ok"], 1)
            self.assertEqual(snap["decrypt_errors"], 0)
            self.assertEqual(snap["last_pt"], 103)

            bad = plat.audio_hub.process_packet(rtp_hdr + bytes([ct[0] ^ 0xFF]) + ct[1:] + nonce8)
            self.assertIsNone(bad)
            self.assertEqual(plat.audio_hub.snapshot()["decrypt_errors"], 1)

            # Scorecard allows MainAudio=(1,1) when audio_setup_seen=True, rejects when False
            s_sc = ActiveSessionContext(7)
            s_sc.peer_addr = "127.0.0.1:54321"
            s_sc.expected_display_dims = [2732, 794]
            s_sc.pair_verify_ok = True
            s_sc.control_encrypted = True
            s_sc.event_hap = object()  # type: ignore[assignment]
            s_sc.session_setup_seen = True
            s_sc.stream_setup_seen = True
            s_sc.accepted_setup_clean = True
            s_sc.events_sent = [{"cseq": 2, "type": "requestUI"}]
            s_sc.client_commands = [
                {"ts_mono": 1.0, "type": "modesChanged", "params": {"resources": [{"resourceID": 1, "entity": 1}]}}
            ]
            s_sc.event_acks = [
                {
                    "cseq": 3,
                    "type": "changeModes",
                    "transfer_types": {1: 3},
                    "ack_body": {
                        "status": 0,
                        "params": {
                            "resources": [
                                {"resourceID": 1, "entity": 2, "permanentEntity": 1},
                                {"resourceID": 2, "entity": 1, "permanentEntity": 1},
                            ]
                        },
                    },
                }
            ]
            v_snap = _base_video_snap(video_config_dims=[2732, 794], sps_dims=[2732, 794])
            by_key_no = {it["key"]: it["status"] for it in plat.compute_conformance_scorecard(s_sc, v_snap)["items"]}
            self.assertEqual(by_key_no["change_modes_acks"], "FAIL")
            s_sc.audio_setup_seen = True
            by_key_yes = {it["key"]: it["status"] for it in plat.compute_conformance_scorecard(s_sc, v_snap)["items"]}
            self.assertEqual(by_key_yes["change_modes_acks"], "PASS")


if __name__ == "__main__":
    unittest.main()
