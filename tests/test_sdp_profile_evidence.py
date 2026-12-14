import copy
import importlib.util
import unittest
from pathlib import Path
spec=importlib.util.spec_from_file_location('sdp_evidence',Path(__file__).resolve().parents[1]/'scripts/verify-probe-sdp-profile.py')
m=importlib.util.module_from_spec(spec);spec.loader.exec_module(m)
def seq(*items):return dict(type=6,children=list(items),children_limited=False)
def uuid(n):return dict(type=3,uuid_hex=f'{n:08x}')
def num(n):return dict(type=1,number=n)
class EvidenceTests(unittest.TestCase):
    def setUp(self):
        self.native={'guarded_state_unchanged':True,'agent_final':{'cleanup_pending':False,'record_deleted':True},'events':[
            dict(event='TARGET_CREATED',at_utc='2026-10-14T08:00:00+00:00',handle=65550,channel=23,attribute_ids=[1,4,5,256]),
            dict(event='PROFILE_ADDED',at_utc='2026-10-14T08:00:01+00:00'),
            dict(event='TARGET_RECORD_DELETED',at_utc='2026-10-14T08:00:30+00:00')]}
        self.row={'0000':num(65550),'0001':dict(type=3,uuid_hex=m.UUID),
            '0004':seq(seq(uuid(0x100)),seq(uuid(3),num(23))),
            '0005':seq(uuid(0x1002)),'0009':seq(seq(uuid(0x1101),num(0x102))),
            'all_attribute_ids':[0,1,4,5,9,256]}
        self.sdp={'records_source':'system_cache','services_updated_unix':m.timestamp('2026-10-14T08:00:15+00:00'),'records':[self.row]}
    def fails(self,reason):
        with self.assertRaisesRegex(m.InvalidEvidence,reason):m.verify(self.native,self.sdp)
    def test_matching_metadata_preserves_evidence_limits(self):
        r=m.verify(self.native,self.sdp)
        self.assertFalse(r['vehicle_handshake_verified']);self.assertFalse(r['raw_sdp_pdu_verified'])
    def test_lsposed_legacy_booleans_cannot_pass_full_gate(self):
        for e in self.native['events']: e['run_id']='run-lsposed-100-1000-time'
        self.fails('LSPOSED_FULL_GATE_NOT_IMPLEMENTED')
    def test_selected_only_keeps_metadata_proof_without_claiming_full_gate(self):
        self.native['evidence_source']='lsposed_native_logcat'
        self.native['schema_version']=2
        self.native['guarded_state_unchanged']=False
        self.native['agent_final']['cleanup_pending']=True
        del self.native['events'][0]['attribute_ids']
        for e in self.native['events'][1:]: e['result']=1
        result=m.verify(self.native,self.sdp,selected_only=True)
        self.assertEqual(result['validation_scope'],'selected_metadata_only')
        self.assertFalse(result['full_experiment_verified'])
        self.row['0004']['children'][1]['children'][1]['number']=24
        with self.assertRaisesRegex(m.InvalidEvidence,'RFCOMM_CHANNEL_MISMATCH'):
            m.verify(self.native,self.sdp,selected_only=True)
    def test_selected_only_requires_explicit_new_lsposed_results(self):
        self.native.update(schema_version=2,evidence_source='lsposed_native_logcat')
        with self.assertRaisesRegex(m.InvalidEvidence,'NATIVE_RESULT_NOT_EXPLICIT'):
            m.verify(self.native,self.sdp,selected_only=True)
    def test_native_success_alone_is_insufficient(self):
        self.sdp['records']=[];self.fails('CAFE_RECORD_NOT_UNIQUE')
    def test_stale_or_future_cache_refused(self):
        for t in ['2026-10-14T07:59:59+00:00','2026-10-14T08:00:31+00:00']:
            self.sdp['services_updated_unix']=m.timestamp(t);self.fails('CACHE_OUTSIDE_LISTENER_WINDOW')
    def test_duplicate_uuid_is_not_accepted(self):
        self.sdp['records'].append(copy.deepcopy(self.row));self.fails('CAFE_RECORD_NOT_UNIQUE')
    def test_changed_channel_refused(self):
        self.row['0004']['children'][1]['children'][1]['number']=24;self.fails('RFCOMM_CHANNEL_MISMATCH')
    def test_changed_handle_refused(self):
        self.row['0000']['number']=65551;self.fails('RECORD_HANDLE_MISMATCH')
    def test_unknown_attribute_refused(self):
        self.row['all_attribute_ids'].append(8);self.fails('UNEXPECTED_ATTRIBUTE_CHANGE')
    def test_wrong_profile_value_refused(self):
        self.row['0009']['children'][0]['children'][1]['number']=0x103;self.fails('PROFILE_VALUE_MISMATCH')
    def test_truncated_sequence_refused(self):
        self.row['0009']['children_limited']=True;self.fails('INCOMPLETE_SEQUENCE')
    def test_unconfirmed_cleanup_refused(self):
        self.native['agent_final']['cleanup_pending']=True;self.fails('CLEANUP_NOT_CONFIRMED')
    def test_unconfirmed_record_deletion_refused(self):
        self.native['agent_final']['record_deleted']=False;self.fails('RECORD_DELETION_NOT_CONFIRMED')
    def test_detach_error_refused(self):
        self.native['detach_error']=True;self.fails('DETACH_ERROR_PRESENT')
    def test_watchdog_timeout_in_report_refused(self):
        self.native['watchdog_timeout']=True;self.fails('WATCHDOG_TIMEOUT_PRESENT')
    def test_native_status_error_refused(self):
        for bad in ['AGENT_ERROR', 'AGENT_RPC_STOP_FAILED', 'LISTENER_CLOSE_NOT_CONFIRMED', 'CONTROLLER_WATCHDOG_TIMEOUT', 'ATTACH_FAILED']:
            self.native['status']=bad;self.fails('NATIVE_STATUS_ERROR')
    def test_missing_agent_final_refused(self):
        del self.native['agent_final'];self.fails('MISSING_AGENT_FINAL')
    def test_extra_service_uuid_in_target_record_refused(self):
        self.row['0001']=seq(dict(type=3,uuid_hex=m.UUID),uuid(0x1101))
        self.fails('UNEXPECTED_SERVICE_UUID_IN_RECORD')
    def test_duplicate_target_uuid_in_other_record_refused(self):
        extra={'0000':num(65552),'0001':dict(type=3,uuid_hex=m.UUID)}
        self.sdp['records'].append(extra);self.fails('CAFE_RECORD_NOT_UNIQUE')
    def test_global_service_uuid_drift_refused(self):
        self.sdp['baseline_service_uuids']=['0000110500001000800000805f9b34fb']
        self.sdp['records'].append({'0000':num(70000),'0001':dict(type=3,uuid_hex='0000110600001000800000805f9b34fb')})
        self.fails('UNEXPECTED_GLOBAL_SERVICE_UUID_DRIFT')
    def test_changed_policy_or_pid_refused(self):
        self.native['guarded_state_unchanged']=False;self.fails('DEVICE_STATE_NOT_VERIFIED')
    def test_failure_event_present_refused(self):
        self.native['events'].append(dict(event='PROFILE_ADD_FAILED'))
        self.fails('FAILURE_EVENT_PRESENT')
    def test_out_of_order_events_refused(self):
        self.native['events']=[
            dict(event='TARGET_RECORD_DELETED',at_utc='2026-10-14T08:00:30+00:00'),
            dict(event='PROFILE_ADDED',at_utc='2026-10-14T08:00:01+00:00'),
            dict(event='TARGET_CREATED',at_utc='2026-10-14T08:00:00+00:00',handle=65550,channel=23,attribute_ids=[1,4,5,256])]
        self.fails('INVALID_EVENT_SEQUENCE')
    def test_handle_mismatch_in_events_refused(self):
        self.native['events'][1]['handle']=65551
        self.fails('PROFILE_ADDED_HANDLE_MISMATCH')
    def test_run_id_mismatch_refused(self):
        self.native['events'][0]['run_id']='run_a'
        self.native['events'][1]['run_id']='run_b'
        self.native['events'][2]['run_id']='run_a'
        self.fails('RUN_ID_MISMATCH')
    def test_malformed_input_types_refused(self):
        with self.assertRaises(m.InvalidEvidence):m.verify([], self.sdp)
        with self.assertRaises(m.InvalidEvidence):m.verify(self.native, 'not_a_dict')
        with self.assertRaises(m.InvalidEvidence):m.verify({'events': []}, self.sdp)
if __name__=='__main__':unittest.main()
