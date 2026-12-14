"""Exercise the work-only release check on small APK-shaped archives; no phone or build required."""
import gzip
import io
import json
from pathlib import Path
import sys
import tarfile
import tempfile
import unittest
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from check_work_only_apk import check


class WorkOnlyReleaseTest(unittest.TestCase):
    def apk(self, *, assets=(), guest='opt/dsh-go-bridge/lib/index.js', flavor='work-only', layered=False,
            manifest_xml=b'<manifest/>', second_dex=b''):
        tmp = tempfile.TemporaryDirectory(); self.addCleanup(tmp.cleanup)
        apk = Path(tmp.name, 'work.apk')
        stream = io.BytesIO()
        with tarfile.open(fileobj=stream, mode='w') as out:
            item = tarfile.TarInfo(guest); item.size = 1; out.addfile(item, io.BytesIO(b'x'))
        packed = gzip.compress(stream.getvalue()); abi = 'arm64-v8a'
        cfg = {'runtimeFlavor': flavor, 'abi': abi, 'schema': 2 if layered else 1}
        batches = ('base', 'engine') if layered else ('rootfs',)
        with zipfile.ZipFile(apk, 'w') as z:
            z.writestr('AndroidManifest.xml', manifest_xml)
            z.writestr('classes.dex', b'Lexample/Ordinary$Companion;')
            if second_dex: z.writestr('classes2.dex', second_dex)
            for name in ('libapp.so', 'libflutter.so'): z.writestr(f'lib/{abi}/{name}', 'fixture')
            for file in assets: z.writestr('assets/flutter_assets/' + file, b'asset')
            for kind in batches:
                name = f'{kind}-{abi}.tar.gz'; z.writestr('assets/runtime/' + name, packed)
                if layered: cfg.setdefault('layers', {})[kind] = {'asset': name}
                else: cfg['rootfs'] = name
            z.writestr('assets/runtime/manifest.json', json.dumps(cfg))
        return apk

    def test_accepts_single_and_layered_clean_guest_and_shared_plugin_islands(self):
        for layered in (False, True): check(self.apk(layered=layered, assets=('assets/islands/island.js',)))

    def test_blocks_each_retired_flutter_asset_family(self):
        for name in ('assets/companion/stage.js', 'assets/skills/companion-adapt/SKILL.md', 'assets/tavern/card.png',
                     'assets/whale_island/index.html', 'packages/dsh_tavern/assets/driver.js',
                     'assets/sounds/mode_companion.wav', 'assets/sounds/mode_tavern.wav'):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'feature assets'):
                check(self.apk(assets=(name,)))

    def test_rejects_retired_registered_names_in_either_manifest_encoding(self):
        for enc in ('utf-8', 'utf-16-le'):
            with self.subTest(enc=enc), self.assertRaisesRegex(ValueError, 'merged APK manifest'):
                check(self.apk(manifest_xml='.companion.CompanionService'.encode(enc)))

    def test_rejects_retired_classes_in_secondary_dex_across_chunks(self):
        value = b'0' * (512 * 1024 - 8) + b'Lio/github/ccch1mneyyy/dsh_app/companion/CompanionService;'
        with self.assertRaisesRegex(ValueError, 'classes2.dex'):
            check(self.apk(second_dex=value))

    def test_rejects_full_runtime_even_without_flutter_assets(self):
        with self.assertRaisesRegex(ValueError, 'runtime flavor'): check(self.apk(flavor='full'))

    def test_rejects_stale_files_inside_a_relabeled_runtime(self):
        for name in ('opt/dsh-go/dsh-go-bridge/lib/companion/routes.js', 'root/.dsh/skills/companion-adapt/SKILL.md'):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, 'retired feature in bundled'):
                check(self.apk(guest=name, layered=True))

    def test_accepts_droidspaces_only_schema3_and_blocks_stray_container_files(self):
        tmp = tempfile.TemporaryDirectory(); self.addCleanup(tmp.cleanup)
        abi = 'arm64-v8a'
        cfg = {'runtimeFlavor': 'work-only', 'runtimeMode': 'droidspaces', 'abi': abi, 'schema': 3, 'jniLibs': {}}

        def make_ds_apk(name, extra=()):
            path = Path(tmp.name, name)
            with zipfile.ZipFile(path, 'w') as z:
                z.writestr('AndroidManifest.xml', b'<manifest/>')
                z.writestr('classes.dex', b'Lexample/Ordinary$Companion;')
                for lib in ('libapp.so', 'libflutter.so'):
                    z.writestr(f'lib/{abi}/{lib}', 'fixture')
                z.writestr('assets/runtime/manifest.json', json.dumps(cfg))
                for k, v in extra:
                    z.writestr(k, v)
            return path

        check(make_ds_apk('slim.apk'))
        with self.assertRaisesRegex(ValueError, 'must not bundle runtime archives'):
            check(make_ds_apk('bad-tar.apk', [('assets/runtime/rootfs-arm64-v8a.tar.xz', b'x')]))
        with self.assertRaisesRegex(ValueError, 'must not bundle local container JNI'):
            check(make_ds_apk('bad-jni.apk', [(f'lib/{abi}/libproot.so', b'x')]))


if __name__ == '__main__':
    unittest.main()
