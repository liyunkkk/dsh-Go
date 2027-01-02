// Run with DSH_TEST_PREFIX pointing at a patched npm prefix. No profile or network.
import assert from 'node:assert/strict';
import { channel } from 'node:diagnostics_channel';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import test from 'node:test';
import { pathToFileURL } from 'node:url';
import { runInNewContext } from 'node:vm';

const prefix = process.env.DSH_TEST_PREFIX ?? process.env.DSH_PREFIX;
const prepared = {skip: !prefix && 'prepared DSH prefix required'};
const entry = name => join(resolve(prefix), 'node_modules/@deepseek-ai', name, 'lib/index.js');

test('busy probes stop at the first pending nested entry; await still joins the entire tree', prepared, async t => {
  const { EntryTree } = await import(pathToFileURL(entry('cordis-plugin-loader')));
  const tree = Object.create(EntryTree.prototype), subtree = Object.create(EntryTree.prototype);
  const first = Promise.withResolvers(), last = Promise.withResolvers();
  let visits = 0;
  subtree.store = { a: { _initTask: first.promise } };
  tree.store = { group: { subtree }, ...Object.fromEntries(Array.from({length: 256}, (_, i) =>
    [`row${i}`, { get fiber() { visits++; return i === 255 ? {inertia: last.promise} : undefined; } }])) };
  assert.equal(tree.hasTasks(), true);
  assert.equal(visits, 0);
  assert.deepEqual(tree.getTasks(), [first.promise, last.promise]);
  assert.equal(visits, 256);
  let finished = false;
  const pending = tree.await().then(() => { finished = true; });
  delete subtree.store.a;
  first.resolve();
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(finished, false);
  assert.equal(tree.hasTasks(), true);
  delete tree.store.row255;
  last.resolve();
  await pending;
  assert.equal(tree.hasTasks(), false);
  t.diagnostic('pending-first: 0 remaining fiber reads vs 256 for full barrier');
});

test('real boot reaches audit only after an enabled fixture plugin has activated', prepared, async t => {
  const { boot } = await import(pathToFileURL(entry('dsh-app-boot')));
  const dir = mkdtempSync(join(tmpdir(), 'boot-empty-'));
  const events = [], bus = channel('dsh-go.boot'), observe = event => events.push(event);
  let ctx;
  t.after(async () => {
    bus.unsubscribe(observe);
    try { await ctx?.fiber.dispose(); } finally { rmSync(dir, {recursive: true, force: true}); }
  });
  const plugin = join(dir, 'fixture.mjs'), main = join(dir, 'main.json');
  writeFileSync(plugin, 'export async function apply(ctx) {await new Promise(r => setImmediate(r)); ctx.markFixture();}');
  writeFileSync(main, JSON.stringify([{id:'sample', name:pathToFileURL(plugin).href}]));
  bus.subscribe(observe);
  ctx = await boot('dsh', main, [], c => c.provide('markFixture', () => events.push('active')));
  assert.deepEqual(events.filter(e => typeof e === 'string' && e !== 'active'), ['prepare','mount','mounted','settled','audited']);
  assert.ok(events.indexOf('active') > events.indexOf('mount') && events.indexOf('active') < events.indexOf('settled'));
  for (const kind of ['import','apply']) {
    const samples = events.filter(e => e.kind === kind);
    assert.ok(samples.length > 0);
    for (const e of samples) { assert.deepEqual(Object.keys(e), ['kind','ms']); assert.ok(e.ms >= 0); }
  }
});

test('only the fixed release defers bytes, retaining readability and old revision checks', prepared, () => {
  const source = readFileSync(entry('dsh-client-modules'), 'utf8');
  const code = source.slice(source.indexOf('function clientBuffer('), source.indexOf('/** Remove bundle-local debug directives'));
  const scope = '/opt/dsh-go-runtime/releases/example/opt/dsh/node_modules/@deepseek-ai/';
  const name = '@deepseek-ai/dsh-fixture', path = scope + 'dsh-fixture/lib/client.js';
  const events = [];
  let reads = 0, revision = 1, readable = true, real = path;
  const statSync = () => ({size: 20, revision, isFile: () => true});
  const clientBuffer = runInNewContext(`(${code})`, {
    releaseScope: scope, realpathSync: {native: () => real}, statSync, constants: {R_OK: 4},
    accessSync() { if (!readable) throw new Error('unreadable'); },
    readFileSync() { reads++; return Buffer.from('example'); },
    artifactRevision: st => st.revision, bootChannel: () => ({publish: e => events.push(e.bytes)}),
  });
  const deferred = clientBuffer(name, path, statSync());
  assert.equal(reads, 0);
  assert.deepEqual(events, [20]);
  assert.equal(deferred(), deferred());
  assert.equal(reads, 1);
  const stale = clientBuffer(name, path, statSync());
  revision++;
  assert.throws(stale, /changed after activation/);
  readable = false;
  assert.throws(() => clientBuffer(name, path, statSync()), /unreadable/);
  assert.ok(Buffer.isBuffer(clientBuffer(name, '/profile/lib/client.js', statSync())));
  real = '/other/lib/client.js';
  assert.ok(Buffer.isBuffer(clientBuffer(name, path, statSync())));
});

test('combo partitions preserve exact UTF-8 URL limits with one size probe per row', prepared, () => {
  const source = readFileSync(entry('dsh-client-modules'), 'utf8');
  const code = source.slice(source.indexOf('function partitionComboRecords('), source.indexOf('const releaseScope ='));
  const size = rows => Buffer.byteLength('plugins/??' + rows.map(r => r.entry.id + '/client.js.map').join(',') + '&rev=000000000000');
  let calls = 0;
  const partition = runInNewContext(`(${code})`, {
    MAX_COMBO_URL_BYTES: 3072, projectedComboUrlBytes: rows => { calls++; return size(rows); },
  });
  const row = id => ({entry: {id}});
  const exact = row('a'.repeat(3072 - size([row('')])));
  const rows = [exact, ...Array.from({length: 300}, (_, i) => row(`@sample/鲸鱼-${i}`))];
  const groups = partition(rows);
  assert.equal(calls, rows.length + 1);
  assert.deepEqual([...groups.flat()], rows);
  for (const [i, group] of groups.entries()) {
    assert.ok(size(group) <= 3072);
    if (groups[i+1]) assert.ok(size([...group, groups[i+1][0]]) > 3072);
  }
  assert.throws(() => partition([row(exact.entry.id + 'a')]), /exceeds/);
});
