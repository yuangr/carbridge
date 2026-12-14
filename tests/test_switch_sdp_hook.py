import unittest
from unittest.mock import patch, MagicMock
import json
import sys
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parent.parent / "scripts"
sys.path.insert(0, str(SCRIPTS_DIR))

import importlib
switch_sdp_hook = importlib.import_module("switch-sdp-hook")

class TestSwitchSdpHook(unittest.TestCase):
    def test_get_module_status_enabled(self):
        with patch.object(switch_sdp_hook, "run_adb") as mock_adb:
            mock_res = MagicMock()
            mock_res.returncode = 0
            mock_res.stdout = json.dumps({
                "data": [
                    {"PACKAGE": "dev.carbridge.sdphook", "STATUS": "enabled"}
                ]
            })
            mock_adb.return_value = mock_res

            status, err = switch_sdp_hook.get_module_status()
            self.assertEqual(status, "enabled")
            self.assertIsNone(err)

    def test_get_module_status_disabled(self):
        with patch.object(switch_sdp_hook, "run_adb") as mock_adb:
            mock_res = MagicMock()
            mock_res.returncode = 0
            mock_res.stdout = json.dumps({
                "data": [
                    {"PACKAGE": "dev.carbridge.sdphook", "STATUS": "disabled"}
                ]
            })
            mock_adb.return_value = mock_res

            status, err = switch_sdp_hook.get_module_status()
            self.assertEqual(status, "disabled")
            self.assertIsNone(err)

    def test_get_module_status_not_found(self):
        with patch.object(switch_sdp_hook, "run_adb") as mock_adb:
            mock_res = MagicMock()
            mock_res.returncode = 0
            mock_res.stdout = json.dumps({
                "data": [
                    {"PACKAGE": "com.other.module", "STATUS": "enabled"}
                ]
            })
            mock_adb.return_value = mock_res

            status, err = switch_sdp_hook.get_module_status()
            self.assertEqual(status, "not_found")
            self.assertIsNone(err)

    def test_set_module_state_success(self):
        with patch.object(switch_sdp_hook, "run_adb") as mock_adb, \
             patch.object(switch_sdp_hook, "restart_bluetooth") as mock_restart:
            mock_res = MagicMock()
            mock_res.returncode = 0
            mock_adb.return_value = mock_res

            success = switch_sdp_hook.set_module_state(enable=True)
            self.assertTrue(success)
            mock_restart.assert_called_once()

    def test_set_module_state_failure(self):
        with patch.object(switch_sdp_hook, "run_adb") as mock_adb, \
             patch.object(switch_sdp_hook, "restart_bluetooth") as mock_restart:
            mock_res = MagicMock()
            mock_res.returncode = 1
            mock_res.stderr = "Permission denied"
            mock_adb.return_value = mock_res

            success = switch_sdp_hook.set_module_state(enable=False)
            self.assertFalse(success)
            mock_restart.assert_not_called()

if __name__ == '__main__':
    unittest.main()
