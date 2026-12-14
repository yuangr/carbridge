#include "../lsposed-sdp-hook/jni/sdp_hook_state.h"
#ifdef _WIN32
#define EXPORT extern "C" __declspec(dllexport)
#else
#define EXPORT extern "C" __attribute__((visibility("default")))
#endif

// Build only this fixture on the host. Production uses the very same header.
struct HostAtomic {
    int value = carbridge::IDLE;
    bool compare_exchange_strong(int &expected, int desired) {
        return __atomic_compare_exchange_n(&value, &expected, desired, false,
                                           __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST);
    }
};
static HostAtomic phase;
static carbridge::AttributeBaseline baselines[2];
static int fail_at, rollback_fail_mask, null_backup_at, hook_order, rollback_order;
static int installed_count;
static void *backups[3];
static carbridge::InstallResult outcome;
static int original(int value) { return value + 100; }
static int fake_hook(void *target, void *, void **backup) {
    int index = (int)(unsigned long long)target - 1;
    hook_order = hook_order * 10 + index + 1;
    if (index == fail_at) return -1;
    if (index != null_backup_at) *backup = (void *)original;
    ++installed_count;
    return 0;
}
static int fake_unhook(void *target) {
    int index = (int)(unsigned long long)target - 1;
    rollback_order = rollback_order * 10 + index + 1;
    if (rollback_fail_mask & (1 << index)) return -1;
    --installed_count;
    return 0;
}

EXPORT void reset() {
    __atomic_store_n(&phase.value, carbridge::IDLE, __ATOMIC_SEQ_CST);
    for (auto &b : baselines) { b.handle = 0; b.mask = 0; b.invalid = false; }
}
EXPORT int claim() { return carbridge::claim(phase); }
EXPORT int finish_capture(int valid) { return carbridge::finish_capture(phase, valid != 0); }
EXPORT int finish_deletion(int successful) { return carbridge::finish_deletion(phase, successful != 0); }
EXPORT int current_phase() { return __atomic_load_n(&phase.value, __ATOMIC_SEQ_CST); }
EXPORT void observe(int slot, unsigned int handle, unsigned short id, int success) {
    baselines[slot].observe(handle, id, success != 0);
}
EXPORT int eligible(int slot, unsigned int handle) { return baselines[slot].eligible(handle); }
EXPORT void invalidate(int slot) { baselines[slot].invalid = true; }
static int install_fixture(int fail, int rollback_failures, int null_backup, int missing_unhook,
                           bool allow_unhook) {
    fail_at = fail; rollback_fail_mask = rollback_failures; null_backup_at = null_backup;
    hook_order = rollback_order = installed_count = 0;
    for (auto &backup : backups) backup = nullptr;
    carbridge::HookSlot slots[] = {
        {(void *)1, (void *)original, &backups[0]},
        {(void *)2, (void *)original, &backups[1]},
        {(void *)3, (void *)original, &backups[2]}
    };
    outcome = carbridge::install_transaction(fake_hook, missing_unhook ? nullptr : fake_unhook, slots, 3,
                                             allow_unhook);
    return outcome.ready;
}
EXPORT int install(int fail, int rollback_failures, int null_backup, int missing_unhook) {
    return install_fixture(fail, rollback_failures, null_backup, missing_unhook, true);
}
EXPORT int install_deferred(int fail) { return install_fixture(fail, 0, -1, 0, false); }
EXPORT int residual_mask() { return outcome.residual_mask; }
EXPORT int failed_index() { return outcome.failed_index; }
EXPORT int hooks_called() { return hook_order; }
EXPORT int rollback_called() { return rollback_order; }
EXPORT int remaining_hooks() { return installed_count; }
EXPORT int backup_result(int slot, int value) {
    return backups[slot] ? ((int (*)(int))backups[slot])(value) : -999;
}
