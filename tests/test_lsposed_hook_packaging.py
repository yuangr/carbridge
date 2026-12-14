import os
import unittest
import zipfile
from pathlib import Path

class LsposedHookPackagingTests(unittest.TestCase):
    def setUp(self):
        self.root = Path(__file__).resolve().parent.parent
        self.hook_dir = self.root / 'lsposed-sdp-hook'
        self.manifest = self.hook_dir / 'AndroidManifest.xml'
        self.xposed_init = self.hook_dir / 'assets' / 'xposed_init'
        self.hook_entry = self.hook_dir / 'src' / 'dev' / 'carbridge' / 'sdphook' / 'HookEntry.java'
        built = list((self.hook_dir / 'build').glob('run-*/carbridge-sdp-hook.apk'))
        latest = max(built, key=lambda path:path.stat().st_mtime) if built else self.hook_dir / 'build' / 'carbridge-sdp-hook.apk'
        self.apk = Path(os.environ.get('CARBRIDGE_HOOK_APK', str(latest)))

    def test_manifest_metadata(self):
        self.assertTrue(self.manifest.exists(), "AndroidManifest.xml must exist")
        text = self.manifest.read_text(encoding='utf-8')
        self.assertIn('package="dev.carbridge.sdphook"', text)
        self.assertIn('android:name="xposedmodule"', text)
        self.assertIn('android:name="xposedscope"', text)
        self.assertIn('android:name="xposedminversion"', text)

    def test_xposed_init_entry(self):
        self.assertTrue(self.xposed_init.exists(), "assets/xposed_init must exist")
        entry = self.xposed_init.read_text(encoding='utf-8').strip()
        self.assertEqual(entry, 'dev.carbridge.sdphook.HookEntry')

    def test_hook_entry_source_constants(self):
        self.assertTrue(self.hook_entry.exists(), "HookEntry.java must exist")
        code = self.hook_entry.read_text(encoding='utf-8')
        self.assertIn('CarBridge Probe', code)
        self.assertIn('00000000-deca-fade-deca-deafdecacafe', code)
        self.assertIn('com.android.bluetooth', code)
        self.assertIn('createSocketChannel', code)

    def test_built_apk_structure(self):
        if not self.apk.exists():
            self.skipTest("APK not yet built")
        with zipfile.ZipFile(self.apk) as z:
            names = z.namelist()
            self.assertIn('AndroidManifest.xml', names)
            self.assertIn('classes.dex', names)
            self.assertIn('assets/xposed_init', names)
            self.assertIn('assets/native_init', names)
            self.assertEqual(z.read('assets/native_init').decode().strip(), 'libcarbridge_sdp_hook.so')
            self.assertIn('lib/arm64-v8a/libcarbridge_sdp_hook.so', names)
            self.assertEqual(z.read('lib/arm64-v8a/libcarbridge_sdp_hook.so')[:4], b'\x7fELF')
            dex = z.read('classes.dex')
            
            import struct
            type_ids_size, type_ids_off = struct.unpack_from('<II', dex, 64)
            string_ids_size, string_ids_off = struct.unpack_from('<II', dex, 56)
            class_defs_size, class_defs_off = struct.unpack_from('<II', dex, 96)

            def get_str(idx):
                off = struct.unpack_from('<I', dex, string_ids_off + idx * 4)[0]
                p = off
                while dex[p] & 0x80: p += 1
                p += 1
                end = dex.find(b'\x00', p)
                return dex[p:end].decode('latin1')

            def get_typ(idx):
                return get_str(struct.unpack_from('<I', dex, type_ids_off + idx * 4)[0])

            defined_classes = []
            for i in range(class_defs_size):
                off = class_defs_off + i * 32
                c_idx = struct.unpack_from('<I', dex, off)[0]
                defined_classes.append(get_typ(c_idx))

            # Stubs must NOT be defined in DEX (only imported)
            for c in defined_classes:
                self.assertTrue(c.startswith('Ldev/carbridge/sdphook/'), f"Unexpected defined class: {c}")
            self.assertIn('Ldev/carbridge/sdphook/HookEntry;', defined_classes)

    def test_native_hook_source_files(self):
        jni_dir = self.hook_dir / 'jni'
        header = jni_dir / 'lsposed_native.h'
        cpp = jni_dir / 'native_hook.cpp'
        build_sh = self.hook_dir / 'build-native.sh'

        self.assertTrue(header.exists(), "lsposed_native.h must exist")
        header_text = header.read_text(encoding='utf-8')
        self.assertIn('NativeAPIEntries', header_text)
        self.assertIn('native_init', header_text)

        self.assertTrue(cpp.exists(), "native_hook.cpp must exist")
        cpp_text = cpp.read_text(encoding='utf-8')
        self.assertIn('TARGET_SERVICE', cpp_text)
        self.assertIn('0x856e98', cpp_text)
        self.assertIn('0x907778', cpp_text)
        self.assertIn('0x906dec', cpp_text)
        self.assertIn('0x1101', cpp_text)
        self.assertIn('0x0102', cpp_text)

        self.assertTrue(build_sh.exists(), "build-native.sh must exist")
        sh_text = build_sh.read_text(encoding='utf-8')
        self.assertIn('libcarbridge_sdp_hook.so', sh_text)

        build_ps1 = self.hook_dir / 'build-native.ps1'
        self.assertTrue(build_ps1.exists(), "build-native.ps1 must exist")
        ps1_text = build_ps1.read_text(encoding='utf-8')
        self.assertIn('libcarbridge_sdp_hook.so', ps1_text)

    def test_native_diagnostic_jni_is_a_defined_dynamic_symbol(self):
        if not self.apk.exists(): self.skipTest('APK not yet built')
        import struct
        with zipfile.ZipFile(self.apk) as archive:
            elf = archive.read('lib/arm64-v8a/libcarbridge_sdp_hook.so')
        self.assertEqual(elf[:6], b'\x7fELF\x02\x01')
        section_offset = struct.unpack_from('<Q', elf, 40)[0]
        section_size, section_count = struct.unpack_from('<HH', elf, 58)
        sections = [struct.unpack_from('<IIQQQQIIQQ', elf, section_offset+i*section_size)
                    for i in range(section_count)]
        exports = set()
        for section in sections:
            if section[1] != 11: continue  # SHT_DYNSYM, not a string search
            strings = sections[section[6]]
            table = elf[strings[4]:strings[4]+strings[5]]
            for offset in range(section[4], section[4]+section[5], section[9]):
                name, info, other, index, value, size = struct.unpack_from('<IBBHQQ', elf, offset)
                if index != 0 and (info >> 4) in (1, 2) and (other & 3) == 0:
                    exports.add(table[name:table.index(b'\0',name)].decode())
        self.assertIn('native_init', exports)
        self.assertIn('Java_dev_carbridge_sdphook_HookEntry_nativeDiagnostics', exports)

if __name__ == '__main__':
    unittest.main()
