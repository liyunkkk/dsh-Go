#!/usr/bin/env python3
"""Check the files that actually shipped, including the embedded engine, without extracting them."""
import argparse
import json
from pathlib import Path
import re
import subprocess
import tarfile
import zipfile


ASSET_PREFIXES = (
    'assets/flutter_assets/assets/companion/', 'assets/flutter_assets/assets/skills/companion-adapt/',
    'assets/flutter_assets/assets/tavern/', 'assets/flutter_assets/assets/whale_island/',
    'assets/flutter_assets/packages/dsh_tavern/',
)
OLD_COMPONENT = re.compile(r'\.companion\.|\.phone\.CompanionScreen(?:PauseReceiver|ProjectionActivity|ProjectionService)')
GUEST_FEATURE = re.compile(r'(?:^|/)(?:dsh-go-bridge/(?:lib/)?companion|skills/companion-adapt|dsh_tavern|whale_island)(?:/|$)')


# Kotlin emits $Companion for ordinary classes too. Match only the retired application package.
NATIVE_PREFIXES = (b'Lio/github/ccch1mneyyy/dsh_app/companion/', b'Lio/github/ccch1mneyyy/dsh_app/phone/CompanionScreen')
MANIFEST_NAMES = ('.dsh_app.companion.', '.companion.Companion', '.phone.CompanionScreen')


def contains_retired_dex(stream):
    tail = b''
    overlap = max(map(len, NATIVE_PREFIXES)) - 1
    for block in iter(lambda: stream.read(512 * 1024), b''):
        data = tail + block
        if any(prefix in data for prefix in NATIVE_PREFIXES):
            return True
        tail = data[-overlap:]
    return False


def check(apk_path, aapt2=None):
    with zipfile.ZipFile(apk_path) as apk:
        names = set(apk.namelist())
        retired_sounds = {f'assets/flutter_assets/assets/sounds/mode_{name}.wav' for name in ('companion', 'tavern')}
        leaked = sorted(n for n in names if n.startswith(ASSET_PREFIXES) or n in retired_sounds)
        if leaked:
            raise ValueError('feature assets in APK: ' + ', '.join(leaked[:5]))
        if 'AndroidManifest.xml' not in names:
            raise ValueError('missing AndroidManifest.xml')
        binary_xml = apk.read('AndroidManifest.xml')
        # Android XML string pools use UTF-8 or UTF-16LE. This check also runs without aapt2.
        if any(name.encode(codec) in binary_xml for name in MANIFEST_NAMES for codec in ('utf-8', 'utf-16-le')):
            raise ValueError('retired Android component in merged APK manifest')
        if 'classes.dex' not in names:
            raise ValueError('missing Android classes.dex')
        for dex in sorted(name for name in names if re.fullmatch(r'classes(?:[0-9]+)?\.dex', name)):
            with apk.open(dex) as stream:
                if contains_retired_dex(stream):
                    raise ValueError('retired native classes in ' + dex)
        manifest = json.loads(apk.read('assets/runtime/manifest.json'))
        if manifest.get('runtimeFlavor') != 'work-only':
            raise ValueError('APK contains the wrong runtime flavor')
        abi = manifest['abi']
        if abi not in ('arm64-v8a', 'x86_64') or not {f'lib/{abi}/libapp.so', f'lib/{abi}/libflutter.so'} <= names:
            raise ValueError('missing Agent Flutter binary for the runtime ABI')
        schema = manifest.get('schema', 1)
        if schema == 1:
            archives = [manifest['rootfs']]
        elif schema == 2 and set(manifest['layers']) == {'base', 'engine'}:
            archives = [manifest['layers'][k]['asset'] for k in ('base', 'engine')]
        elif schema == 3 and manifest.get('runtimeMode') == 'droidspaces':
            archives = []
            bundled_archives = sorted(n for n in names if n.startswith('assets/runtime/') and '.tar.' in n)
            if bundled_archives:
                raise ValueError('droidspaces-only APK must not bundle runtime archives: ' + ', '.join(bundled_archives))
            retired_jni = sorted(n for n in names if n in {
                f'lib/{abi}/libproot.so', f'lib/{abi}/libproot-loader.so', f'lib/{abi}/libtawcroot.so',
            })
            if retired_jni:
                raise ValueError('droidspaces-only APK must not bundle local container JNI: ' + ', '.join(retired_jni))
        else:
            raise ValueError('unrecognized runtime archive layout')
        for archive in archives:
            if not re.fullmatch(r'(?:rootfs|base|engine)-[a-zA-Z0-9_-]+\.tar\.(?:gz|xz)', archive):
                raise ValueError(f'invalid bundled archive: {archive!r}')
            with apk.open('assets/runtime/' + archive) as stream, tarfile.open(fileobj=stream, mode='r|*') as layer:
                for item in layer:
                    if GUEST_FEATURE.search(item.name) or ((item.islnk() or item.issym()) and GUEST_FEATURE.search(item.linkname)):
                        raise ValueError(f'retired feature in bundled {archive}: {item.name}')
    if aapt2:
        xml = subprocess.run([aapt2, 'dump', 'xmltree', '--file', 'AndroidManifest.xml', str(apk_path)],
                             check=True, stdout=subprocess.PIPE, text=True).stdout
        if OLD_COMPONENT.search(xml):
            raise ValueError('retired Android component in merged APK manifest')


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('apk', type=Path)
    p.add_argument('--aapt2', help='Also inspect the merged, binary Android manifest')
    args = p.parse_args()
    try:
        check(args.apk, args.aapt2)
    except (ValueError, KeyError, EOFError, OSError, zipfile.BadZipFile, tarfile.TarError, subprocess.CalledProcessError) as exc:
        p.exit(1, f'work-only APK check failed: {exc}\n')
    print('work-only APK assets and bundled runtime verified' + ('; Android manifest verified' if args.aapt2 else ''))


if __name__ == '__main__':
    main()
