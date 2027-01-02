import assert from 'node:assert/strict';
import { hash } from 'node:crypto';
import { channel } from 'node:diagnostics_channel';
import fs from 'node:fs';
import { registerHooks, stripTypeScriptTypes } from 'node:module';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { pathToFileURL } from 'node:url';
import { createBootCache, install, PASS } from '../boot/boot-cache.mjs';

function fixture(t) {
  const root = fs.mkdtempSync(join(tmpdir(), 'web-perf-'));
  t.after(() => fs.rmSync(root, {recursive: true, force: true}));
  return root;
}

test('boot shares package text across verified aliases; ancestors and mutable paths stay outside', t => {
  const root = fixture(t), base = join(root, 'dependencies');
  fs.mkdirSync(join(base, 'pkg'), {recursive: true});
  fs.symlinkSync('pkg', join(base, 'linked'));
  const pkg = join(base, 'pkg', 'package.json'), alias = join(base, 'linked', 'package.json');
  fs.writeFileSync(pkg, '{}');
  const cache = createBootCache({ roots: [base + '/'] });
  assert.equal(cache.manifest(alias, () => fs.readFileSync(alias, 'utf8')), '{}');
  assert.equal(cache.real(alias), pkg);
  assert.equal(cache.manifest(pkg, () => assert.fail('redundant read')), '{}');
  assert.deepEqual(cache.stats, {pathHits: 1, manifestHits: 1});
  assert.equal(cache.real(root), PASS);
  assert.equal(cache.real(base + '/../dependencies/pkg'), PASS);
  assert.equal(cache.manifest(join(root, 'package.json'), () => assert.fail()), PASS);
  cache.clear();
  fs.writeFileSync(pkg, '{"updated":true}');
  assert.equal(cache.manifest(alias, () => fs.readFileSync(alias, 'utf8')), '{"updated":true}');
});

test('startup reports first milestones and numeric counts only once, releases observer on cancel', t => {
  const bus = channel('dsh-go.boot');
  const fsImpl = {...fs, readFileSync: () => 'unreported value'};
  const stdout = {write() {return true;}};
  const samples = [];
  const start = () => install({fsImpl, stdout, report: data => samples.push(data)});
  const stop = start();
  t.after(stop);
  fsImpl.readFileSync('/private/profiles/web/package.json', 'utf8');
  fsImpl.readFileSync('/private/etc/dsh-app/dsh-web.droidspaces.patch.yml', 'utf8');
  bus.publish('bridge'); bus.publish('terminalHit'); bus.publish('terminalHit');
  bus.publish('terminalTransform'); bus.publish('unreported text');
  stdout.write('?tok'); stdout.write('en=fixture'); stdout.write('?token=other');
  assert.equal(samples.length, 1);
  const info = samples[0];
  assert.deepEqual(Object.keys(info).sort(), ['bridgeAtMs','manifestHits','overlayAtMs','pathHits','profileAtMs','terminalHits','terminalTransforms','urlAtMs']);
  assert.ok(Object.values(info).every(Number.isInteger));
  assert.ok(info.profileAtMs <= info.overlayAtMs && info.overlayAtMs <= info.bridgeAtMs && info.bridgeAtMs <= info.urlAtMs);
  assert.equal(info.terminalHits, 2); assert.equal(info.terminalTransforms, 1);
  assert.equal(bus.hasSubscribers, false);
  const cancel = start(); cancel();
  assert.equal(bus.hasSubscribers, false);
  assert.equal(samples.length, 1);
});

test('pre-transformed terminal helpers use original source URLs; stale source and Node fall back', async t => {
  const events = [], bus = channel('dsh-go.boot'), observe = event => events.push(event);
  bus.subscribe(observe); t.after(() => bus.unsubscribe(observe));
  for (const mode of ['hit', 'changed', 'corrupt', 'oldNode']) {
    const root = fixture(t), loader = join(root, 'loader.mjs');
    fs.cpSync(new URL('./fixtures/host-terminal-engine/', import.meta.url), root, {recursive: true});
    fs.copyFileSync(new URL('../bridge/dsh-go-bridge/lib/terminals/engine.js', import.meta.url), loader);
    const src = join(root, 'node_modules/@deepseek-ai/dsh-api-terminal-controller/src');
    const files = {};
    for (const name of ['terminal.ts', 'shells.ts', 'retention.ts']) {
      const text = fs.readFileSync(join(src, name), 'utf8');
      const js = stripTypeScriptTypes(text, {mode: 'transform'});
      files[name] = {js, digest: hash('sha256', text + '\0' + js)};
    }
    if (mode === 'changed') fs.appendFileSync(join(src, 'shells.ts'), '\n// new install\n');
    if (mode === 'corrupt') files['terminal.ts'].js = 'invalid JS';
    fs.writeFileSync(join(root, 'prepared.json'), JSON.stringify({node: mode === 'oldNode' ? '1.0.0' : process.versions.node, files}));
    const { loadTerminalEngine } = await import(pathToFileURL(loader));
    events.length = 0;
    const engine = await loadTerminalEngine(join(root, 'package.json'));
    assert.equal(new engine.BrowserTerminal({}).retention, engine.TerminalRetention);
    assert.equal((await engine.resolveShell()).name, 'sh');
    assert.equal(events.length, 3);
    assert.equal(events.filter(s => s === 'terminalHit').length, {hit: 3, changed: 2, corrupt: 2, oldNode: 0}[mode]);
  }
});

test('the canvas asset loader stays off the bridge startup path and shares its first import', async t => {
  let loads = 0;
  const hooks = registerHooks({load(url, context, next) {
    if (url.endsWith('/native/canvas-route.js')) loads++;
    return next(url, context);
  }});
  t.after(() => hooks.deregister());
  const { createNativeRoutes } = await import('../bridge/dsh-go-bridge/lib/native/routes.js');
  const routes = createNativeRoutes({limits: {}, onChanged: () => () => {}, plugin() {}, ctx: {}});
  t.after(() => routes.dispose());
  assert.equal(await routes.handle({}, {}, '/dsh-go/v1/capabilities'), false);
  assert.equal(loads, 0);
  async function request() {
    const res = {writeHead(code) {this.code = code;}, end() {}};
    await routes.handle({method: 'GET'}, res, '/dsh-go/v1/canvas/example/view/_manifest');
    assert.equal(res.code, 404);
  }
  await Promise.all([request(), request()]);
  assert.equal(loads, 1);
});
