# Security Policy

## Security Boundaries
- `CarDisplayDaemon` runs with `UID 2000` (ADB/Shizuku shell) and enforces `Binder.getCallingUid()` allowlisting (`0`, `2000`, and `dev.carbridge.probe` UID) on every Binder transaction.
- `ShizukuBridgeProvider` enforces caller UID validation and a per-spawn 128-bit one-time registration token (`EXTRA_REG_TOKEN`) for in-app daemon launches.
- `CarPlayHomeActivity` and `CarPlayMediaCardActivity` are marked `exported="false"` to prevent arbitrary third-party launch.
- `CarPlayAutomationReceiver` is intentionally `exported="true"` to support Classic Bluetooth `ACL_CONNECTED` auto-connect and external automation intents (`ACTION_CONNECT`, `ACTION_DISCONNECT` for Tasker/Shortcuts); actual connection triggers remain gated by user preferences and device pairing state.
- `AndroidManifest.xml` disables cleartext HTTP traffic (`usesCleartextTraffic="false"`) and avoids broad storage or phone-state permissions. Location permissions (`ACCESS_COARSE_LOCATION` / `ACCESS_FINE_LOCATION`) are used strictly for optional vehicle GNSS/speed fusion and local wireless link state—never for background tracking.
- `tools/carplay_test_platform.py` binds to `127.0.0.1` by default.

## Reporting a Vulnerability
Please report security issues privately via GitHub Security Advisories on this repository rather than opening a public issue with exploit details.
