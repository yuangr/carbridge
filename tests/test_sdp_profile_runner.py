import importlib.util
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('sdp_runner', Path(__file__).resolve().parents[1]/'scripts/run-probe-sdp-profile.py')
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)

class FakeAdb:
    def __init__(self):
        self.commands=[]
        self.values={
            'getprop ro.product.device':'PLQ110', 'getprop ro.product.model':'PLQ110',
            'getprop ro.product.cpu.abi':'arm64-v8a', 'id':'uid=0(root)',
            'pidof com.android.bluetooth':'123', 'cat /proc/123/cmdline':'com.android.bluetooth\0',
            'sha256sum '+m.LIBRARY:m.EXPECTED_SHA+'  '+m.LIBRARY,
            'getenforce':'Enforcing', 'sha256sum /sys/fs/selinux/policy':'a'*64+'  /sys/fs/selinux/policy',
            'sha256sum /data/local/tmp/carbridge-runtime':'b'*64+'  runtime',
            'readlink /proc/456/exe':'/data/local/tmp/carbridge-runtime',
        }
    def read(self,command,root=False):
        self.commands.append(command)
        return self.values[command]

class RunnerTests(unittest.TestCase):
    def audit(self):
        return dict(schema=1,policy_patch_disabled=True,source_commit='c'*40,
            review_note='Test fixture only, never a device runtime approval',
            server_path='/data/local/tmp/carbridge-runtime',server_sha256='b'*64,
            server_pid=456,frida_version='1.2.3')

    def test_no_runtime_fails_closed_without_import_or_attach(self):
        adb=FakeAdb()
        with patch.object(m.hashlib,'sha256') as sha, patch.object(m.importlib.util,'find_spec',return_value=None):
            sha.return_value.hexdigest.return_value=m.EXPECTED_SHA
            state,blocked=m.preflight(adb,Path(__file__),None)
        self.assertIn('POLICY_SAFE_RUNTIME_MISSING',blocked)
        self.assertIn('HOST_FRIDA_BINDING_MISSING',blocked)
        self.assertEqual(state['bluetooth_pid'],123)
        self.assertTrue(all(not any(term in cmd for term in ['setenforce','/sys/fs/selinux/load','kill ','chmod ','mount ']) for cmd in adb.commands))

    def test_wrong_device_digest_refused(self):
        state=m.snapshot(FakeAdb());state['library_sha256']='0'*64
        with self.assertRaisesRegex(m.Refused,'UNSUPPORTED_FIRMWARE'):m.verify_snapshot(state)

    def test_permissive_not_accepted_as_workaround(self):
        state=m.snapshot(FakeAdb());state['selinux_mode']='Permissive'
        with self.assertRaisesRegex(m.Refused,'SELINUX_NOT_ENFORCING'):m.verify_snapshot(state)

    def test_ambiguous_bluetooth_pid_refused(self):
        adb=FakeAdb();adb.values['pidof com.android.bluetooth']='123 456'
        with self.assertRaisesRegex(m.Refused,'BLUETOOTH_PROCESS_NOT_UNIQUE'):m.snapshot(adb)

    def test_stale_pid_identity_refused(self):
        adb=FakeAdb();adb.values['cat /proc/123/cmdline']='another.process\0'
        with self.assertRaisesRegex(m.Refused,'BLUETOOTH_PROCESS_IDENTITY_MISMATCH'):m.snapshot(adb)

    def test_runtime_hash_must_match_reviewed_artifact(self):
        adb=FakeAdb();adb.values['sha256sum /data/local/tmp/carbridge-runtime']='d'*64+'  runtime'
        with self.assertRaisesRegex(m.Refused,'RUNTIME_DIGEST_MISMATCH'):m.verify_runtime(self.audit(),adb)

    def test_runtime_review_cannot_be_only_a_boolean(self):
        with self.assertRaisesRegex(m.Refused,'RUNTIME_SOURCE_REVISION_REQUIRED'):
            m.verify_runtime(dict(schema=1,policy_patch_disabled=True),FakeAdb())

    def test_runtime_pid_reuse_is_detected(self):
        adb=FakeAdb();adb.values['readlink /proc/456/exe']='/other/runtime'
        with self.assertRaisesRegex(m.Refused,'RUNTIME_PROCESS_MISMATCH'):m.verify_runtime(self.audit(),adb)

    def test_rejects_shell_metacharacters_and_non_temp_runtime(self):
        for path in ['/system/bin/runtime','/data/local/tmp/a;id','/data/local/tmp/../runtime']:
            audit=self.audit();audit['server_path']=path
            with self.assertRaisesRegex(m.Refused,'RUNTIME_PATH_NOT_ALLOWED'):m.verify_runtime(audit,FakeAdb())

    def test_network_endpoint_is_loopback_only(self):
        for endpoint in ['0.0.0.0:27042','example.org:27042','127.0.0.1:99999']:
            with self.assertRaisesRegex(m.Refused,'LOOPBACK_ENDPOINT_REQUIRED'):
                m.execute(FakeAdb(),{},'apply',endpoint,self.audit(),{})

    def test_state_changes_block_attachment_before_frida_import(self):
        adb=FakeAdb();state=m.snapshot(adb);state['selinux_policy_sha256']='b'*64
        with self.assertRaisesRegex(m.Refused,'DEVICE_STATE_CHANGED'):
            m.execute(adb,state,'apply','127.0.0.1:27042',self.audit(),{})

    def test_valid_audit_is_review_record_not_runtime_launch(self):
        adb=FakeAdb();m.verify_runtime(self.audit(),adb)
        self.assertEqual(adb.commands,['sha256sum /data/local/tmp/carbridge-runtime','readlink /proc/456/exe'])

    def test_detach_before_events_does_not_claim_no_mutation(self):
        report=dict(instrumentation_attached=True,requested_mode='apply',status='TARGET_PROCESS_DETACHED_REVIEW_CLEANUP')
        m.finalize_mutation_evidence(report)
        self.assertIsNone(report['phone_mutation_attempted'])
        self.assertTrue(report['mutation_evidence_incomplete'])

    def test_native_attempt_survives_error_reporting(self):
        report=dict(status='ERROR',events=[dict(event='PROFILE_ADD_ATTEMPTED',mutation_attempted=True)])
        m.finalize_mutation_evidence(report)
        self.assertTrue(report['phone_mutation_attempted'])
        self.assertTrue(report['cleanup_unconfirmed'])

    def test_attach_failure_reported_cleanly(self):
        adb=FakeAdb();state=m.snapshot(adb);report={}
        fake_frida=unittest.mock.MagicMock()
        fake_frida.__version__='1.2.3'
        fake_dev=unittest.mock.MagicMock()
        fake_dev.attach.side_effect=Exception('Device connection dropped')
        fake_frida.get_device_manager.return_value.add_remote_device.return_value=fake_dev
        with patch.dict('sys.modules', {'frida': fake_frida}):
            m.execute(adb, state, 'apply', '127.0.0.1:27042', self.audit(), report)
        self.assertEqual(report['status'], 'ATTACH_FAILED')
        self.assertFalse(report['instrumentation_attached'])

    def test_attach_timeout_bounds_blocked_device_attach(self):
        adb=FakeAdb();state=m.snapshot(adb);report={}
        fake_frida=unittest.mock.MagicMock()
        fake_frida.__version__='1.2.3'
        fake_dev=unittest.mock.MagicMock()
        fake_frida.get_device_manager.return_value.add_remote_device.return_value=fake_dev
        with patch.dict('sys.modules', {'frida': fake_frida}), patch.object(m.concurrent.futures.ThreadPoolExecutor, 'submit') as mock_submit:
            mock_future=unittest.mock.MagicMock()
            mock_future.result.side_effect=m.concurrent.futures.TimeoutError()
            mock_submit.return_value=mock_future
            m.execute(adb, state, 'apply', '127.0.0.1:27042', self.audit(), report)
        self.assertEqual(report['status'], 'ATTACH_TIMEOUT')
        self.assertEqual(report['attach_error'], 'ATTACH_TIMEOUT')
        self.assertFalse(report['instrumentation_attached'])

    def test_adb_forward_established_and_cleaned_up(self):
        class ForwardAdb(FakeAdb):
            def __init__(self):
                super().__init__()
                self.forward_called=[]
                self.remove_called=[]
            def forward(self, local_port, remote_port):
                self.forward_called.append((local_port, remote_port))
                return True
            def forward_remove(self, local_port):
                self.remove_called.append(local_port)
                return True

        adb=ForwardAdb()
        state=m.snapshot(adb)
        report={}
        fake_frida=unittest.mock.MagicMock()
        fake_frida.__version__='1.2.3'
        fake_dev=unittest.mock.MagicMock()
        fake_dev.attach.side_effect=Exception('Stop here')
        fake_frida.get_device_manager.return_value.add_remote_device.return_value=fake_dev
        with patch.dict('sys.modules', {'frida': fake_frida}):
            m.execute(adb, state, 'apply', '127.0.0.1:27042', self.audit(), report)
        self.assertEqual(adb.forward_called, [('27042', '27042')])
        self.assertEqual(adb.remove_called, ['27042'])

    def test_adb_forward_failure_refused(self):
        class BadForwardAdb(FakeAdb):
            def forward(self, local_port, remote_port):
                raise m.Refused("ADB_FORWARD_FAILED: port in use")

        adb=BadForwardAdb()
        state=m.snapshot(adb)
        report={}
        fake_frida=unittest.mock.MagicMock()
        fake_frida.__version__='1.2.3'
        with patch.dict('sys.modules', {'frida': fake_frida}):
            with self.assertRaisesRegex(m.Refused, "ADB_FORWARD_FAILED"):
                m.execute(adb, state, 'apply', '127.0.0.1:27042', self.audit(), report)
        self.assertEqual(report.get('status'), 'ADB_FORWARD_FAILED')

    def test_watchdog_timeout_bounds_execution(self):
        adb=FakeAdb();state=m.snapshot(adb);report={}
        fake_frida=unittest.mock.MagicMock()
        fake_frida.__version__='1.2.3'
        fake_session=unittest.mock.MagicMock()
        fake_script=unittest.mock.MagicMock()
        fake_script.exports_sync.status.return_value={'armed':True, 'consumed':False, 'record_deleted':False}
        fake_script.exports_sync.stop.return_value={'cleanup_pending':False, 'consumed':False, 'record_deleted':False}
        fake_session.create_script.return_value=fake_script
        fake_dev=unittest.mock.MagicMock()
        fake_dev.attach.return_value=fake_session
        fake_frida.get_device_manager.return_value.add_remote_device.return_value=fake_dev
        with patch.dict('sys.modules', {'frida': fake_frida}):
            m.execute(adb, state, 'apply', '127.0.0.1:27042', self.audit(), report, duration=0.05)
        self.assertIn(report.get('status'), ['NO_ELIGIBLE_LISTENER', 'CONTROLLER_WATCHDOG_TIMEOUT'])

    def test_collect_external_sdp_rejects_missing_or_invalid_address(self):
        r1=m.collect_external_sdp('/nonexistent/path', sys.executable, None, 'run1')
        self.assertEqual(r1['status'], 'PHONE_ADDRESS_FILE_MISSING')
        tmp=Path(tempfile.gettempdir())/'test_bad_addr.txt'
        tmp.write_text('not-a-mac\n')
        try:
            r2=m.collect_external_sdp(str(tmp), sys.executable, None, 'run1')
            self.assertEqual(r2['status'], 'INVALID_PHONE_ADDRESS_FORMAT')
        finally:
            if tmp.exists():tmp.unlink()

    def test_persist_report_writes_valid_json_atomically(self):
        tmp=Path(tempfile.gettempdir())/'test_atomic_report.json'
        try:
            m.persist_report({'hello':'world'}, tmp)
            self.assertTrue(tmp.exists())
            import json
            data=json.loads(tmp.read_text())
            self.assertEqual(data['hello'], 'world')
        finally:
            if tmp.exists():tmp.unlink()

if __name__=='__main__':unittest.main()
