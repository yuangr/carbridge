"""Execute the production C++ bookkeeping via a host-built shared library.

Build with scripts/test-native-sdp.ps1 on Windows. No Android process is used.
"""
import concurrent.futures
import ctypes
import os
import threading
import unittest


@unittest.skipUnless(os.environ.get('CARBRIDGE_NATIVE_TEST_DLL'), 'Run scripts/test-native-sdp.ps1')
class NativeSdpStateTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.native = ctypes.CDLL(os.environ['CARBRIDGE_NATIVE_TEST_DLL'])
        cls.native.observe.argtypes = [ctypes.c_int, ctypes.c_uint, ctypes.c_ushort, ctypes.c_int]
        cls.native.eligible.argtypes = [ctypes.c_int, ctypes.c_uint]

    def setUp(self):
        self.native.reset()

    def populate(self, slot=0, handle=0x1001a, ids=(1, 4, 5, 256)):
        for attr in ids:
            self.native.observe(slot, handle, attr, 1)

    def test_measured_four_attributes_and_optional_handle(self):
        for ids in [(1, 4, 5, 256), (0, 1, 4, 5, 256)]:
            self.native.reset()
            self.populate(ids=ids)
            self.assertEqual(self.native.eligible(0, 0x1001a), 1)

    def test_existing_profile_or_unknown_attribute_refused(self):
        for extra in [9, 8, 65535]:
            self.native.reset()
            self.populate(ids=(1, 4, 5, 256, extra))
            self.assertEqual(self.native.eligible(0, 0x1001a), 0)

    def test_each_required_attribute_must_be_observed(self):
        for missing in [1, 4, 5, 256]:
            self.native.reset()
            self.populate(ids=tuple(x for x in [1, 4, 5, 256] if x != missing))
            self.assertEqual(self.native.eligible(0, 0x1001a), 0)

    def test_failed_call_never_becomes_valid_after_success(self):
        self.native.observe(0, 0x1001a, 1, 0)
        self.populate()
        self.assertEqual(self.native.eligible(0, 0x1001a), 0)

    def test_duplicate_attribute_replacement_refused(self):
        self.populate(ids=(1, 4, 5, 256, 1))
        self.assertEqual(self.native.eligible(0, 0x1001a), 0)

    def test_mixed_or_returned_handle_mismatch_refused(self):
        self.populate()
        self.assertEqual(self.native.eligible(0, 0x1001b), 0)
        self.native.observe(0, 0x1001b, 0, 1)
        self.assertEqual(self.native.eligible(0, 0x1001a), 0)

    def test_invalid_record_handles_refused(self):
        for handle in [0, 1, 65535, 0xffffffff]:
            self.native.reset()
            self.populate(handle=handle)
            self.assertEqual(self.native.eligible(0, handle), 0)

    def test_nested_call_or_deletion_invalidates_capture(self):
        self.populate()
        self.native.invalidate(0)
        self.assertEqual(self.native.eligible(0, 0x1001a), 0)

    def test_separate_capture_buffers_do_not_combine_attributes(self):
        self.populate(slot=0, ids=(1, 4))
        self.populate(slot=1, ids=(5, 256))
        self.assertEqual(self.native.eligible(0, 0x1001a), 0)
        self.assertEqual(self.native.eligible(1, 0x1001a), 0)

    def test_concurrent_claim_has_one_winner(self):
        barrier = threading.Barrier(16)
        def claim(_):
            barrier.wait()
            return self.native.claim()
        with concurrent.futures.ThreadPoolExecutor(max_workers=16) as pool:
            self.assertEqual(sum(pool.map(claim, range(16))), 1)
        self.assertEqual(self.native.current_phase(), 1)

    def test_rejection_consumes_run(self):
        self.assertEqual(self.native.claim(), 1)
        self.assertEqual(self.native.finish_capture(0), 0)
        self.assertEqual(self.native.current_phase(), 4)
        self.assertEqual(self.native.claim(), 0)
        self.assertEqual(self.native.finish_capture(1), 0)

    def test_deletion_failure_keeps_pending_then_completes_once(self):
        self.native.claim()
        self.assertEqual(self.native.finish_capture(1), 1)
        self.assertEqual(self.native.finish_deletion(0), 0)
        self.assertEqual(self.native.current_phase(), 2)
        self.assertEqual(self.native.claim(), 0)
        self.assertEqual(self.native.finish_deletion(1), 1)
        self.assertEqual(self.native.finish_deletion(1), 0)
        self.assertEqual(self.native.claim(), 0)
        self.assertEqual(self.native.current_phase(), 3)

    def test_out_of_order_completion_cannot_skip_capture(self):
        self.assertEqual(self.native.finish_capture(1), 0)
        self.assertEqual(self.native.finish_deletion(1), 0)
        self.assertEqual(self.native.current_phase(), 0)

    def test_install_three_hooks_in_order(self):
        self.assertEqual(self.native.install(-1, 0, -1, 0), 1)
        self.assertEqual(self.native.hooks_called(), 123)
        self.assertEqual(self.native.rollback_called(), 0)
        self.assertEqual(self.native.remaining_hooks(), 3)

    def test_failure_at_each_step_rolls_back_reverse_order(self):
        for step, hooks, rollback in [(0, 1, 0), (1, 12, 1), (2, 123, 21)]:
            self.assertEqual(self.native.install(step, 0, -1, 0), 0)
            self.assertEqual(self.native.hooks_called(), hooks)
            self.assertEqual(self.native.rollback_called(), rollback)
            self.assertEqual(self.native.residual_mask(), 0)
            self.assertEqual(self.native.remaining_hooks(), 0)

    def test_failed_rollback_retains_passthrough_backups(self):
        self.assertEqual(self.native.install(2, 3, -1, 0), 0)
        self.assertEqual(self.native.residual_mask(), 3)
        self.assertEqual(self.native.remaining_hooks(), 2)
        for slot in [0, 1]: self.assertEqual(self.native.backup_result(slot, 7), 107)

    def test_successful_rollback_keeps_inflight_backups(self):
        self.native.install(2, 0, -1, 0)
        for slot in [0, 1]: self.assertEqual(self.native.backup_result(slot, 3), 103)

    def test_missing_backup_cannot_arm_and_rolls_back(self):
        self.assertEqual(self.native.install(-1, 0, 1, 0), 0)
        self.assertEqual(self.native.failed_index(), 1)
        self.assertEqual(self.native.rollback_called(), 21)
        self.assertEqual(self.native.remaining_hooks(), 0)

    def test_missing_unhook_refuses_before_installation(self):
        self.assertEqual(self.native.install(-1, 0, -1, 1), 0)
        self.assertEqual(self.native.hooks_called(), 0)

    def test_production_policy_defers_unhook_and_retains_passthrough(self):
        for step, mask in [(0, 0), (1, 1), (2, 3)]:
            self.assertEqual(self.native.install_deferred(step), 0)
            self.assertEqual(self.native.residual_mask(), mask)
            self.assertEqual(self.native.rollback_called(), 0)
            for slot in range(step):
                self.assertEqual(self.native.backup_result(slot, 7), 107)


if __name__ == '__main__':
    unittest.main()
