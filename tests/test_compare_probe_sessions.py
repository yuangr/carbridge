import unittest
import json
import sys
import tempfile
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parent.parent / "scripts"
sys.path.insert(0, str(SCRIPTS_DIR))

import importlib
compare_probe_sessions = importlib.import_module("compare-probe-sessions")

class TestCompareProbeSessions(unittest.TestCase):
    def test_compare_sessions(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            path_a = Path(tmpdir) / "session_a.json"
            path_b = Path(tmpdir) / "session_b.json"

            session_a = {
                "schema_version": 1,
                "tool_version": "0.1.12",
                "mode": "IAP2_INCOMING_IDENTITY",
                "result": "LINK_ACK_RECEIVED",
                "duration_ms": 5000,
                "events": [
                    {"elapsed_ms": 10, "stage": "START", "detail": "test start"},
                    {"elapsed_ms": 100, "stage": "RFCOMM_CONNECTED", "detail": "incoming"}
                ]
            }

            session_b = {
                "schema_version": 1,
                "tool_version": "0.1.12",
                "mode": "IAP2_INCOMING_IDENTITY",
                "result": "IDENTITY_MSG_RX",
                "duration_ms": 6000,
                "events": [
                    {"elapsed_ms": 10, "stage": "START", "detail": "test start"},
                    {"elapsed_ms": 100, "stage": "RFCOMM_CONNECTED", "detail": "incoming"},
                    {"elapsed_ms": 250, "stage": "IDENTITY_MSG_RX", "detail": "identification packet"}
                ]
            }

            path_a.write_text(json.dumps(session_a), encoding='utf-8')
            path_b.write_text(json.dumps(session_b), encoding='utf-8')

            output = compare_probe_sessions.compare_sessions(str(path_a), str(path_b))
            self.assertIn("IDENTITY_MSG_RX", output)
            self.assertIn("Breakthrough Signals in Group B", output)

if __name__ == '__main__':
    unittest.main()
