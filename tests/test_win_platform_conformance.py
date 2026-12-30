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

import carplay_test_platform as plat_mod  # noqa: E402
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

    def test_ix_cluster_safe_area_preserves_main_and_hud(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            platform = _make_platform(tmp)
            original = plistlib.loads(platform._info_bplist())["displays"]
            platform.args.ix_cluster_safe_area = True
            displays = plistlib.loads(platform._info_bplist())["displays"]
            self.assertEqual(displays[0], original[0])
            self.assertEqual(displays[2], original[2])
            self.assertEqual(displays[1]["viewAreas"][0]["safeArea"], {
                "widthPixels": 612, "heightPixels": 526, "originXPixels": 514, "originYPixels": 192,
            })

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

    def test_iap2_hud_codec_and_decode(self) -> None:
        ident = plat_mod.build_bmw_hud_identification_msg(component_id=1, allow_5204=True)
        self.assertEqual(ident[:2], b"\x40\x40")
        self.assertEqual(struct.unpack(">H", ident[4:6])[0], 0x1D01)
        tlvs = dict(plat_mod.parse_iap2_tlvs(ident, 6))
        self.assertIn(0x0007, tlvs)
        self.assertIn(0x001E, tlvs)

        start_msg = plat_mod.build_start_route_guidance_msg(component_id=1)
        self.assertEqual(struct.unpack(">H", start_msg[4:6])[0], 0x5200)

        # Build a BMW-compliant 0x5201 control message and verify decoding & gate checks
        body_5201 = b"".join([
            plat_mod.build_iap2_tlv(0x0000, struct.pack(">H", 1)),
            plat_mod.build_iap2_tlv(0x0001, bytes([1])),
            plat_mod.build_iap2_tlv(0x0003, "华盛路".encode("utf-8") + b"\x00"),
            plat_mod.build_iap2_tlv(0x0005, struct.pack(">Q", 1800000000)),
            plat_mod.build_iap2_tlv(0x0007, struct.pack(">I", 29950)),
            plat_mod.build_iap2_tlv(0x0008, b"30.0\x00"),
            plat_mod.build_iap2_tlv(0x0009, bytes([0])),
            plat_mod.build_iap2_tlv(0x000E, struct.pack(">H", 1)),
            plat_mod.build_iap2_tlv(0x000D, struct.pack(">H", 0)),
            plat_mod.build_iap2_tlv(0x000A, struct.pack(">I", 120)),
            plat_mod.build_iap2_tlv(0x000B, b"120\x00"),
            plat_mod.build_iap2_tlv(0x000C, bytes([2])),
        ])
        msg_5201 = plat_mod.build_iap2_ctrl_msg(0x5201, body_5201)
        dec = plat_mod.decode_iap2_route_guidance_msg(msg_5201)
        self.assertIsNotNone(dec)
        self.assertEqual(dec["route_state"], 1)
        self.assertEqual(dec["current_road_name"], "华盛路")
        self.assertTrue(dec["has_bmw_4field_gate"])
        self.assertTrue(dec["order_0e_before_0d"])
        self.assertEqual(dec["maneuver_list"], [0])

        # Also verify link-framed (FF 5A) unwrapping for 0x5202
        body_5202 = b"".join([
            plat_mod.build_iap2_tlv(0x0000, struct.pack(">H", 1)),
            plat_mod.build_iap2_tlv(0x0001, struct.pack(">H", 0)),
            plat_mod.build_iap2_tlv(0x0003, bytes([2])),
            plat_mod.build_iap2_tlv(0x0004, "中山路".encode("utf-8") + b"\x00"),
        ])
        ctrl_5202 = plat_mod.build_iap2_ctrl_msg(0x5202, body_5202)
        link_5202 = plat_mod.CarPlayTestPlatform._build_iap2_frame(0x40, 1, 0, 1, ctrl_5202)
        dec_m = plat_mod.decode_iap2_route_guidance_msg(link_5202)
        self.assertIsNotNone(dec_m)
        self.assertEqual(dec_m["msg_id"], 0x5202)
        self.assertEqual(dec_m["maneuver_type"], 2)
        self.assertEqual(dec_m["after_road_name"], "中山路")

    def test_telephony_info_setup_and_aead_roundtrip(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            args = argparse.Namespace(
                host="127.0.0.1",
                rtsp_port=0,
                event_port=0,
                data_port=0,
                alt_data_port=0,
                audio_port=0,
                telephony_port=6050,
                telephony_control_port=6051,
                timing_port=0,
                keepalive_port=0,
                web_port=0,
                mode="viewareas",
                omit_echo_conn_id=False,
                strict_reject_nonstandard=False,
                auto_events=False,
                state_dir=td,
                java_classes_dir="",
                jbr_java="",
            )
            plat = plat_mod.CarPlayTestPlatform(args)
            info = plistlib.loads(plat._info_bplist())
            tel_fmts = [
                r for r in info.get("audioFormats", [])
                if r.get("type") == 100 and r.get("audioType") == "telephony"
            ]
            self.assertEqual(len(tel_fmts), 1)
            self.assertTrue(tel_fmts[0]["audioInputFormats"] & 0x10000000)
            self.assertTrue(tel_fmts[0]["audioOutputFormats"] & 0x10000000)

            sess = plat_mod.ActiveSessionContext(1)
            sess.peer_addr = "127.0.0.1:41234"
            sess.hap_shared_secret = bytes(range(32))
            req_pl = {
                "streams": [
                    {
                        "type": 100,
                        "audioType": "telephony",
                        "streamConnectionID": 505,
                        "audioFormat": 0x10000000,
                        "ct": 8,
                        "spf": 320,
                        "sr": 16000,
                        "input": True,
                        "dataPort": 49001,
                        "controlPort": 49002,
                    }
                ]
            }
            resp = plat._handle_telephony_setup(sess, "RTSP/1.0", 7, req_pl)
            try:
                hdr, body = resp.split(b"\r\n\r\n", 1)
                self.assertIn(b"200 OK", hdr)
                rsp_pl = plistlib.loads(body)
                st0 = rsp_pl["streams"][0]
                self.assertEqual(st0["type"], 100)
                self.assertEqual(st0["streamConnectionID"], 505)
                self.assertEqual(st0["dataPort"], 6050)
                self.assertEqual(st0["controlPort"], 6051)
                self.assertEqual(st0["status"], 0)

                # Simulate a phone -> HU downlink RTP AEAD packet using Output key
                dl_key = plat_mod.hkdf_sha512(
                    sess.hap_shared_secret,
                    b"DataStream-Salt505",
                    b"DataStream-Output-Encryption-Key",
                    32,
                )
                rtp_hdr = struct.pack(">BBHII", 0x80, 96, 42, 1600, 0x11223344)
                nonce8 = struct.pack("<Q", 9)
                ct_tag = plat_mod.ChaCha20Poly1305(dl_key).encrypt(
                    b"\x00\x00\x00\x00" + nonce8, b"\xb8\xff\xfe", rtp_hdr[4:12]
                )
                ok = plat.telephony_hub.process_downlink_packet(
                    rtp_hdr + ct_tag + nonce8, ("127.0.0.1", 49001)
                )
                self.assertTrue(ok)

                # Verify HU -> phone uplink packet decrypts with Input key
                ul_wire = plat.telephony_hub.build_uplink_packet(1, 0, 1, b"\xb8\xff\xfe")
                self.assertIsNotNone(ul_wire)
                ul_key = plat_mod.hkdf_sha512(
                    sess.hap_shared_secret,
                    b"DataStream-Salt505",
                    b"DataStream-Input-Encryption-Key",
                    32,
                )
                ul_plain = plat_mod.ChaCha20Poly1305(ul_key).decrypt(
                    b"\x00\x00\x00\x00" + ul_wire[-8:], ul_wire[12:-8], ul_wire[4:12]
                )
                self.assertEqual(ul_plain, b"\xb8\xff\xfe")

                snap = plat.telephony_hub.snapshot()
                self.assertTrue(snap["active"])
                self.assertEqual(snap["dl_decrypt_ok"], 1)
                self.assertEqual(snap["dl_decrypt_errors"], 0)
                self.assertEqual(snap["dl_last_seq"], 42)
            finally:
                if sess.telephony_stop_event is not None:
                    sess.telephony_stop_event.set()
                plat.telephony_hub.teardown()
            self.assertFalse(plat.telephony_hub.snapshot()["active"])


    def test_telephony_udp_loop_survives_connection_reset(self) -> None:
        """Windows raises ConnectionResetError on recvfrom after an ICMP port-unreachable caused
        by the shared uplink socket; the receive loop must keep processing downlink packets."""
        import socket as _socket
        import threading
        import time

        with tempfile.TemporaryDirectory() as td:
            plat = _make_platform(td)

            class _ScriptedSock:
                def __init__(self) -> None:
                    self.calls = 0

                def settimeout(self, _t: float) -> None:
                    pass

                def recvfrom(self, _n: int):
                    self.calls += 1
                    if self.calls == 1:
                        raise ConnectionResetError(10054, "WSAECONNRESET")
                    if self.calls == 2:
                        return b"\x00" * 40, ("127.0.0.1", 49001)
                    raise _socket.timeout()

            sock = _ScriptedSock()
            worker = threading.Thread(target=plat._telephony_udp_loop, args=(sock,), daemon=True)
            worker.start()
            deadline = time.time() + 5.0
            while sock.calls < 3 and time.time() < deadline:
                time.sleep(0.01)
            plat.stop_event.set()
            worker.join(timeout=2.0)
            snap = plat.telephony_hub.snapshot()
            self.assertGreaterEqual(sock.calls, 3)
            self.assertEqual(snap["dl_packets_rx"], 1)


if __name__ == "__main__":
    unittest.main()
