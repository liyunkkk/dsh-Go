// Opt-in on the matching architecture in CI. Never snapshot a live Host, a
// profile, inherited environment, or real plugins. This probes a necessary
// condition for shipping the unbundled ESM entry, not DSH readiness or speed.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';

test('V8 snapshot: compare a builtin control with a file-backed ESM graph', {
  skip: process.env.DSH_GO_SNAPSHOT_PROBE !== '1' && 'cloud probe only',
}, t => {
  const cwd = mkdtempSync(join(tmpdir(), 'boot-snapshot-'));
  t.after(() => rmSync(cwd, {recursive: true, force: true}));
  const run = args => spawnSync(process.execPath, args, {
    cwd, env: {HOME: cwd, TMPDIR: cwd}, encoding: 'utf8', timeout: 30000,
  });
  const restore = 'startupSnapshot.setDeserializeMainFunction(() => console.log(value));';
  writeFileSync(join(cwd, 'control.cjs'), `const {startupSnapshot} = require('node:v8'); const value = 42; ${restore}`);
  writeFileSync(join(cwd, 'value.mjs'), 'export const value = 42;');
  writeFileSync(join(cwd, 'entry.mjs'), `import {startupSnapshot} from 'node:v8'; import {value} from './value.mjs'; ${restore}`);
  for (const entry of ['control.cjs','entry.mjs']) {
    const blob = `${entry}.blob`;
    const build = run(['--build-snapshot', `--snapshot-blob=${blob}`, entry]);
    assert.ifError(build.error);
    if (entry === 'entry.mjs' && build.status !== 0 && /Cannot use import statement|ERR_REQUIRE_ESM|ERR_NOT_SUPPORTED_IN_SNAPSHOT/.test(build.stderr)) {
      t.diagnostic(`${process.version}/${process.arch}: unbundled ESM rejected by snapshot builder`);
      continue;
    }
    assert.equal(build.status, 0, build.stderr);
    const restored = run([`--snapshot-blob=${blob}`]);
    assert.ifError(restored.error);
    assert.equal(restored.status, 0, restored.stderr);
    assert.equal(restored.stdout.trim(), '42');
    t.diagnostic(`${process.version}/${process.arch}: ${entry} restored, ${statSync(join(cwd, blob)).size} bytes`);
  }
});
