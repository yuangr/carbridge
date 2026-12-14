import unittest
from pathlib import Path
import sys
import importlib
import tempfile
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).parent.parent / 'scripts'))
export_mod = importlib.import_module('export-lsposed-native-report')
parse_logcat = export_mod.parse_logcat

SAMPLE_LOGCAT = """
10-14 20:47:31.335 27532 27743 I CarBridgeSDP: TARGET_MATCHED: name=CarBridge Probe uuid=00000000-deca-fade-deca-deafdecacafe
10-14 20:47:31.337 27532 27565 I CarBridgeSDP_Native: TARGET_NAME_CANDIDATE: name=CarBridge Probe channel=13 u1=0xdefacade00000000 u2=0xfecacadeafdecade pid=27532
10-14 20:47:31.337 27532 27565 I CarBridgeSDP_Native: TARGET_ATTRIBUTES_BASELINE: handle=0x1001a attrs=0,1,4,5,256 pid=27532
10-14 20:47:31.337 27532 27565 I CarBridgeSDP_Native: TARGET_MATCHED: handle=0x1001a channel=13 name=CarBridge Probe pid=27532
10-14 20:47:31.337 27532 27565 I CarBridgeSDP_Native: PROFILE_ADDED: handle=0x1001a result=1 (0x1101, 0x0102) pid=27532
10-14 20:47:51.335 27532 27565 I CarBridgeSDP_Native: TARGET_RECORD_DELETED: handle=0x1001a result=1 pid=27532
"""

# Codex reproduction case: 3 different PIDs
THREE_PID_LOGCAT = """
10-14 20:47:31.337 10001 27565 I CarBridgeSDP_Native: TARGET_MATCHED: handle=0x1001a channel=13 name=CarBridge Probe
10-14 20:47:32.337 10002 27565 I CarBridgeSDP_Native: PROFILE_ADDED: handle=0x1001a result=1 (0x1101, 0x0102)
10-14 20:47:51.335 10003 27565 I CarBridgeSDP_Native: TARGET_RECORD_DELETED: handle=0x1001a result=1
"""

# Handle mismatch
HANDLE_MISMATCH_LOGCAT = """
10-14 20:47:31.337 27532 27565 I CarBridgeSDP_Native: TARGET_MATCHED: handle=0x1001a channel=13 name=CarBridge Probe
10-14 20:47:31.337 27532 27565 I CarBridgeSDP_Native: PROFILE_ADDED: handle=0x1001b result=1 (0x1101, 0x0102)
10-14 20:47:51.335 27532 27565 I CarBridgeSDP_Native: TARGET_RECORD_DELETED: handle=0x1001a result=1
"""

# Failed deletion
FAILED_DELETE_LOGCAT = """
10-14 20:47:31.337 27532 27565 I CarBridgeSDP_Native: TARGET_MATCHED: handle=0x1001a channel=13 name=CarBridge Probe
10-14 20:47:31.337 27532 27565 I CarBridgeSDP_Native: PROFILE_ADDED: handle=0x1001a result=1 (0x1101, 0x0102)
10-14 20:47:51.335 27532 27565 I CarBridgeSDP_Native: TARGET_RECORD_DELETE_FAILED: handle=0x1001a result=0
"""

MEASURED_LOGCAT = SAMPLE_LOGCAT.replace(
    '10-14 20:47:31.337 27532 27565 I CarBridgeSDP_Native: TARGET_ATTRIBUTES_BASELINE: handle=0x1001a attrs=0,1,4,5,256 pid=27532',
    '10-14 20:47:31.336 27532 27565 I CarBridgeSDP_Native: BASELINE_CAPTURE_STARTED: channel=13 pid=27532\n'
    '10-14 20:47:31.337 27532 27565 I CarBridgeSDP_Native: TARGET_ATTRIBUTES_MEASURED: handle=0x1001a attrs=1,4,5,256 result=1 pid=27532')

class TestExportLsposedReport(unittest.TestCase):
    def test_events_are_not_full_validation(self):
        r = parse_logcat(SAMPLE_LOGCAT, year=2026)
        self.assertEqual(r['status'], 'EVENTS_OBSERVED_FULL_GATE_INCOMPLETE')
        self.assertFalse(r['guarded_state_unchanged'])
        self.assertTrue(r['agent_final']['record_deleted'])
        self.assertTrue(r['agent_final']['cleanup_pending'])
        self.assertFalse(r['agent_final']['hooks_unloaded'])
        self.assertFalse(r['evidence_metadata']['baseline_attributes_verified'])
        self.assertNotIn('attribute_ids', r['events'][0])
        self.assertEqual(r['events'][1]['result'], 1)
        self.assertEqual(r['events'][2]['result'], 1)
        self.assertEqual(len({e['run_id'] for e in r['events']}), 1)

    def test_measured_attributes_are_correlated_and_exported(self):
        r = parse_logcat(MEASURED_LOGCAT, year=2026)
        self.assertTrue(r['evidence_metadata']['baseline_attributes_verified'])
        self.assertEqual(r['events'][0]['attribute_ids'], [1, 4, 5, 256])
        self.assertEqual(r['events'][0]['baseline_observation']['tid'], 27565)
        self.assertTrue(r['agent_final']['cleanup_pending'])
        self.assertNotIn('BASELINE_ATTRIBUTES_NOT_OBSERVED', r['evidence_metadata']['limitations'])

    def test_measured_baseline_mismatch_is_not_downgraded_to_success(self):
        for source, replacement in [
            ('attrs=1,4,5,256', 'attrs=1,4,5,9,256'),
            ('attrs=1,4,5,256', 'attrs=1,4,4,5,256'),
            ('attrs=1,4,5,256', 'attrs=1,4,5'),
            ('BASELINE_CAPTURE_STARTED: channel=13', 'BASELINE_CAPTURE_STARTED: channel=12'),
            ('TARGET_ATTRIBUTES_MEASURED: handle=0x1001a', 'TARGET_ATTRIBUTES_MEASURED: handle=0x1001b'),
            ('TARGET_ATTRIBUTES_MEASURED: handle=0x1001a attrs=1,4,5,256 result=1',
             'TARGET_ATTRIBUTES_MEASURED: handle=0x1001a attrs=1,4,5,256 result=0')]:
            with self.subTest(source=source, replacement=replacement):
                with self.assertRaises(RuntimeError): parse_logcat(MEASURED_LOGCAT.replace(source,replacement))

    def test_measurement_requires_same_thread_and_capture_start(self):
        for text in [MEASURED_LOGCAT.replace('27565 I CarBridgeSDP_Native: TARGET_ATTRIBUTES_MEASURED',
                                            '99999 I CarBridgeSDP_Native: TARGET_ATTRIBUTES_MEASURED'),
                     '\n'.join(x for x in MEASURED_LOGCAT.splitlines() if 'BASELINE_CAPTURE_STARTED:' not in x),
                     MEASURED_LOGCAT.replace('27565 I CarBridgeSDP_Native: PROFILE_ADDED',
                                            '99999 I CarBridgeSDP_Native: PROFILE_ADDED')]:
            with self.assertRaises(RuntimeError): parse_logcat(text)

    def test_measurement_requires_correct_order(self):
        lines=MEASURED_LOGCAT.splitlines()
        measured=next(i for i,x in enumerate(lines) if 'TARGET_ATTRIBUTES_MEASURED:' in x)
        lines[measured],lines[measured+1]=lines[measured+1],lines[measured]
        with self.assertRaises(RuntimeError):parse_logcat('\n'.join(lines))

    def test_rejected_target_prevents_event_export(self):
        extra='10-14 20:47:31.338 27532 27565 E CarBridgeSDP_Native: TARGET_REJECTED: handle=0x1001a mask=0x1f pid=27532'
        with self.assertRaises(RuntimeError):parse_logcat(MEASURED_LOGCAT+'\n'+extra)

    def test_reject_cross_pid_stitching(self):
        with self.assertRaises(RuntimeError): parse_logcat(THREE_PID_LOGCAT)

    def test_reject_handle_mismatch(self):
        with self.assertRaises(RuntimeError): parse_logcat(HANDLE_MISMATCH_LOGCAT)

    def test_reject_failed_deletion(self):
        with self.assertRaises(RuntimeError): parse_logcat(FAILED_DELETE_LOGCAT)

    def test_no_default_deletion_result(self):
        text = SAMPLE_LOGCAT.replace('TARGET_RECORD_DELETED: handle=0x1001a result=1',
                                     'TARGET_RECORD_DELETED: handle=0x1001a')
        with self.assertRaises(RuntimeError): parse_logcat(text)

    def test_single_snapshot_never_proves_unchanged_state(self):
        state = dict(bluetooth_pid=999, selinux_mode='Enforcing',
                     library_sha256=export_mod.EXPECTED_LIBRARY_SHA)
        self.assertFalse(parse_logcat(SAMPLE_LOGCAT, state)['guarded_state_unchanged'])

    def pair(self):
        common = dict(bluetooth_pid=27532, selinux_mode='Enforcing',
                      library_sha256=export_mod.EXPECTED_LIBRARY_SHA,
                      selinux_policy_sha256='a'*64)
        return (dict(common, started_utc='2026-10-14T12:47:20+00:00', at_utc='2026-10-14T12:47:25+00:00'),
                dict(common, started_utc='2026-10-14T12:48:00+00:00', at_utc='2026-10-14T12:48:05+00:00'))

    def test_correlated_snapshot_pair(self):
        before, after = self.pair()
        r = parse_logcat(SAMPLE_LOGCAT, before=before, after=after, year=2026)
        self.assertTrue(r['guarded_state_unchanged'])
        self.assertEqual(r['status'], 'EVENTS_OBSERVED_FULL_GATE_INCOMPLETE')

    def test_wrong_pid_or_changed_state_or_missing_policy(self):
        for change in [dict(bluetooth_pid=999), dict(selinux_mode='Permissive'),
                       dict(library_sha256='b'*64), dict(selinux_policy_sha256='b'*64),
                       dict(selinux_policy_sha256=None), dict(at_utc='invalid')]:
            with self.subTest(change=change):
                before, after = self.pair()
                after.update(change)
                self.assertFalse(parse_logcat(SAMPLE_LOGCAT, before=before, after=after,
                                              year=2026)['guarded_state_unchanged'])

    def test_snapshot_interval_must_bracket_run(self):
        for which, field, value in [
            (0, 'at_utc', '2026-10-14T12:48:00+00:00'),
            (1, 'started_utc', '2026-10-14T12:47:40+00:00'),
            (0, 'started_utc', '2026-10-14T12:49:00+00:00')]:
            states = self.pair()
            states[which][field] = value
            self.assertFalse(parse_logcat(SAMPLE_LOGCAT, before=states[0], after=states[1],
                                          year=2026)['guarded_state_unchanged'])

    def test_handle_reuse_not_combined(self):
        with self.assertRaisesRegex(RuntimeError, 'AMBIGUOUS'):
            parse_logcat(SAMPLE_LOGCAT + SAMPLE_LOGCAT)

    def test_null_function_failure_is_not_ignored(self):
        text = SAMPLE_LOGCAT + ('10-14 20:47:32.337 27532 27565 E CarBridgeSDP_Native: '
                               'PROFILE_ADD_FAILED: fn_SDP_AddProfileDescriptorList is NULL pid=27532')
        with self.assertRaises(RuntimeError): parse_logcat(text)

    def test_wrong_embedded_pid_rejected(self):
        with self.assertRaises(RuntimeError):
            parse_logcat(SAMPLE_LOGCAT.replace('pid=27532', 'pid=999'))

    def test_invalid_channel_and_service_name(self):
        for text in [SAMPLE_LOGCAT.replace('channel=13', 'channel=31'),
                     SAMPLE_LOGCAT.replace('name=CarBridge Probe', 'name=Other')]:
            with self.assertRaises(RuntimeError): parse_logcat(text)

    def test_duplicate_profile_event_rejected(self):
        line = next(line for line in SAMPLE_LOGCAT.splitlines() if 'PROFILE_ADDED:' in line)
        with self.assertRaises(RuntimeError):
            parse_logcat(SAMPLE_LOGCAT.replace(line, line+'\n'+line))

    def test_duplicate_deletion_event_rejected(self):
        line = next(line for line in SAMPLE_LOGCAT.splitlines() if 'TARGET_RECORD_DELETED:' in line)
        with self.assertRaises(RuntimeError): parse_logcat(SAMPLE_LOGCAT+'\n'+line)

    def test_cli_preserves_existing_report(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            source, output = root/'logcat.txt', root/'report.json'
            source.write_text(SAMPLE_LOGCAT, encoding='utf-8')
            output.write_text('original-evidence', encoding='utf-8')
            with patch.object(sys, 'argv', ['export', '--from-file', str(source), '--output', str(output)]):
                self.assertEqual(export_mod.main(), 2)
            self.assertEqual(output.read_text(), 'original-evidence')

    def test_record_deletion_before_add_rejected(self):
        lines = SAMPLE_LOGCAT.strip().splitlines()
        lines[-1], lines[-2] = lines[-2], lines[-1]
        with self.assertRaises(RuntimeError): parse_logcat('\n'.join(lines))


if __name__ == '__main__':
    unittest.main()
