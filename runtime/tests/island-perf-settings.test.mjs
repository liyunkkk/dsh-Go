import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const app = new URL('../../app/', import.meta.url);
const general = { id: 'general', label: 'General' };
const memo = { id: 'memo', label: 'Memo' };

function settings(extra = {}) {
  const out = JSON.parse(execFileSync(process.execPath, [
    fileURLToPath(new URL('test/plugins/islands/support/island_page_harness.mjs', app)),
    fileURLToPath(new URL('assets/islands/island.js', app)),
    JSON.stringify({ target: 'settings', cell: 'memo', package: 'private-package', names: ['Memo'],
      sections: [general, memo], mutations: true, ...extra }),
  ], { encoding: 'utf8' }));
  assert.equal(out.thrown, undefined);
  assert.equal(out.waitObservers, 0);
  assert.equal(out.messages.length, 1);
  return out;
}

test('settings: rendered selection completes on DOM changes without a fixed settle delay', () => {
  const out = settings({ pluginManagerSection: 'background' });
  assert.equal(out.messages[0].t, 'ready');
  assert.equal(out.island, 'memo');
  assert.deepEqual(out.clicks, ['open settings:true', 'section:memo']);
  assert.ok(out.terminalMs < 120, `virtual clock: ${out.terminalMs}`);
  assert.deepEqual(out.progress, ['boot', 'navigation', 'section', 'slot', 'isolate']
    .map(stage => ({ t: 'progress', stage, load: 1 })));
});

test('settings: a silent observer still permits a checked selection, without the extra 150 ms', () => {
  const out = settings({ mutations: false });
  assert.equal(out.island, 'memo');
  assert.equal(out.terminalMs, 240);
});

test('settings: failed opener retries without accepting a stale visible outlet', () => {
  const out = settings({ webOpenOk: false });
  assert.equal(out.messages[0].t, 'empty');
  assert.equal(out.island, null);
  assert.equal(out.progress.filter(m => m.stage === 'navigation').length, 3);
  assert.ok(out.terminalMs < 150);
});

test('settings: aria-current alone never certifies old content, even on retry', () => {
  const out = settings({ ariaOnly: true });
  assert.equal(out.messages[0].t, 'empty');
  assert.equal(out.shown, 'general');
  assert.equal(out.island, null);
  assert.ok(out.terminalMs < 9000);
});
