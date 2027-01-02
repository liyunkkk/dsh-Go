#!/usr/bin/env python3
"""Offline checks: synthetic Node/npm inputs and the checked-in work-only bridge."""
import importlib.util
import io
import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest

RUNTIME = Path(__file__).resolve().parents[1]
BRIDGE = RUNTIME / 'bridge/dsh-go-bridge'
SCOPE = 'opt/dsh/node_modules/@deepseek-ai/'
SYSTEM = 'node-addon-system-linux-arm64/bin/glibc/system.node'


def elf(machine):
    # Minimal ELF64 header and null section; never run these bytes.
    return struct.pack('<16sHHIQQQIHHHHHH', b'\x7fELF\x02\x01', 3, machine, 1, 0, 0, 64,
                       0, 64, 56, 0, 64, 1, 0) + bytes(64)


class StandaloneWork(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix='engine fixture ')
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)

    def test_recipe_selects_only_engine_inputs_and_matches_slim(self):
        # Exercise the CLI dispatch, but replace all download/install routines with fixtures.
        script = (RUNTIME / 'build-runtime.sh').read_text().rsplit('main "$@"', 1)[0]
        harness = self.root / 'recipe.sh'
        harness.write_text(script + r'''
WORK="$HERE/work"; CACHE="$HERE/cache"; OUT="$HERE/out"
HERE="$1"; LOCKS="$HERE/locks"; PY=(capture)
fetch() { exit 90; }; ubuntu_base() { exit 91; }
node_dist() { [[ "$1" == arm64 ]] || exit 92; printf 'node-fixture'; }
install_dsh() { [[ "$1" == arm64 ]]; }
install_pnpm() { [[ "$1" == arm64 ]]; }
capture() {
  case "$1" in
    patch-dsh) [[ " $* " == *' --target android '* ]]; echo '[]' > "$work/dsh-patches.json" ;;
    assemble) printf '%s\0' "$@" ;;
    *) exit 93 ;;
  esac
}
verify_elf() { :; }
main --droidspaces arm64-v8a 'test shim' 'output archive'
''')
        command = ['bash', str(harness), str(RUNTIME)]
        env = {'PATH': os.environ['PATH'], 'RUNTIME_LAYERS': '1'}
        run = subprocess.run(command, capture_output=True, env=env, check=True)
        args = run.stdout.decode().split('\0')
        self.assertEqual(args[args.index('--droidspaces-shim') + 1], 'test shim')
        self.assertEqual(args[args.index('--out') + 1], 'output archive')
        self.assertNotIn('--base', args)
        self.assertFalse((self.root / 'out').exists())
        info = json.loads(args[args.index('--runtime-info') + 1])
        spec = importlib.util.spec_from_file_location('slim', RUNTIME / 'build-droidspaces-manifest.py')
        slim = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(slim)
        from unittest.mock import patch
        with patch.dict(os.environ, env, clear=True):
            manifest = json.loads(slim.generate('arm64-v8a', self.root / 'slim').read_bytes())
        for name in ('runtimeVersion', 'runtimeFlavor', 'runtimeMode', 'abi', 'dshVersion', 'nodeVersion'):
            self.assertEqual(info[name], manifest[name])

    def test_archive_keeps_engine_resources_and_rejects_wrong_optional_addon(self):
        with tarfile.open(self.root / 'node.tar', 'w') as archive:
            for name in ('bin/node', 'bin/npm', 'bin/npx', 'bin/corepack', 'LICENSE'):
                item = tarfile.TarInfo('dist/' + name)
                data = elf(183) if name == 'bin/node' else b'fixture'
                item.mode, item.size = 0o755, len(data)
                archive.addfile(item, io.BytesIO(data))
        scope = self.root / 'dsh/node_modules/@deepseek-ai'
        for name in ('dsh/LICENSE', 'dsh/lib/bin.js', 'dsh-session-persistence-jsonl/lib/dsh-go-deletion.mjs',
                     'libreoffice-kit-linux-arm64-glibc/bin/dsoffice', 'dsh-cua-macos/index.js', SYSTEM,
                     *(f'dsh-api-terminal-controller/src/{n}.ts' for n in ('terminal', 'retention', 'shells', 'screen', 'agent', 'stream'))):
            (scope / name).parent.mkdir(parents=True, exist_ok=True)
            (scope / name).write_bytes(elf(183) if name == SYSTEM else b'fixture')
        pnpm = self.root / 'pnpm/node_modules/pnpm'
        (pnpm / 'bin').mkdir(parents=True)
        for name in ('LICENSE', 'bin/pnpm.mjs', 'bin/pnpx.mjs'):
            (pnpm / name).write_text('fixture')
        (self.root / 'shim').write_text('#!/bin/sh\n')
        node = subprocess.check_output(['node', '-p', 'process.versions.node'], text=True).strip()
        command = [sys.executable, '-IB', str(RUNTIME / 'lib/rtbuild.py'), 'assemble', '--abi', 'arm64-v8a',
                   '--droidspaces-shim', 'shim', '--node', 'node.tar', '--bridge', str(BRIDGE),
                   '--pnpm-prefix', 'pnpm', '--dsh-prefix', 'dsh', '--prune-dev-metadata', '--compress', 'gz',
                   '--out', 'fixture.tar.gz', '--report', 'report.json', '--runtime-info',
                   json.dumps({'runtimeVersion': 'fixture', 'nodeVersion': node})]
        run = subprocess.run(command, cwd=self.root, capture_output=True, text=True)
        self.assertEqual(run.returncode, 0, run.stderr)
        with tarfile.open(self.root / 'fixture.tar.gz') as archive:
            names = set(archive.getnames())
            self.assertFalse(any(p.startswith(('root/', 'usr/local/bin/', 'etc/apt/', 'opt/python/', 'etc/hosts'))
                                 for p in names))
            self.assertNotIn(SCOPE + 'dsh-cua-macos/index.js', names)
            self.assertIn('opt/dsh-go/dsh-go-bridge/lib/vendor/agent-backends/agent-backends.mjs', names)
            self.assertIn('etc/dsh-app/licenses/LICENSE', names)
            self.assertIn('etc/dsh-app/licenses/THIRD_PARTY_NOTICES.md', names)
            prepared = json.load(archive.extractfile('opt/dsh-go/dsh-go-bridge/lib/terminals/prepared.json'))
            self.assertEqual(prepared['node'], node)
            self.assertEqual(len(prepared['files']), 6)
            self.assertEqual(prepared['files']['shells.ts']['js'].strip(), 'fixture;')
            self.assertEqual(archive.extractfile('.dsh-go-version').read(), b'fixture\n')
            self.assertEqual(archive.getmember('bin/dsh').mode, 0o755)
            self.assertEqual(archive.getmember('bin/pnpm').linkname, '../usr/local/lib/node_modules/pnpm/bin/pnpm.mjs')
            patch = archive.extractfile('etc/dsh-app/dsh-web.droidspaces.patch.yml').read()
            self.assertIn(b'/opt/dsh-go-runtime/current/opt/dsh-go/dsh-go-bridge/lib/index.js', patch)
            self.assertIn(b'appExecHosts: true', patch)
            self.assertNotIn(b'companion', patch)
        (scope / SYSTEM).write_bytes(elf(62))
        bad = subprocess.run(command, cwd=self.root, capture_output=True, text=True)
        self.assertNotEqual(bad.returncode, 0)
        self.assertIn('missing audited engine ELF: ' + SCOPE + SYSTEM, bad.stderr)


if __name__ == '__main__':
    unittest.main()
