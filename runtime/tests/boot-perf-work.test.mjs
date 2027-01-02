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
  bus.publish('prepare'); bus.publish('mount');
  bus.publish('bridge'); bus.publish('terminalHit'); bus.publish('terminalHit');
  bus.publish('terminalTransform'); bus.publish('unreported text');
  bus.publish({ kind: 'client', bytes: 81 }); bus.publish({ kind: 'client', bytes: 43 });
  bus.publish({ kind: 'import', ms: 50, name: 'unreported name' });
  bus.publish({ kind: 'import', ms: 71.9 }); bus.publish({ kind: 'import', ms: 0 });
  bus.publish({ kind: 'apply', ms: 1.1 }); bus.publish({ kind: 'apply', ms: NaN });
  bus.publish({ kind: 'unknown', ms: 400 }); bus.publish({ kind: 'client', bytes: 'secret' });
  bus.publish('mounted'); bus.publish('settled'); bus.publish('audited');
  stdout.write('?tok'); stdout.write('en=fixture'); stdout.write('?token=other');
  assert.equal(samples.length, 1);
  const info = samples[0];
  const stages = ['profile','overlay','prepare','mount','bridge','mounted','settled','audited','url'].map(key => `${key}AtMs`);
  assert.deepEqual(Object.keys(info).sort(), [...stages, 'manifestHits','pathHits','terminalHits','terminalTransforms',
    'deferredClients','deferredBytes','importCount','importSlow','importMaxMs','applyCount','applyMaxMs'].sort());
  assert.ok(Object.values(info).every(Number.isInteger));
  for (const [i, key] of stages.entries()) if (i) assert.ok(info[stages[i-1]] <= info[key]);
  assert.deepEqual([info.deferredClients, info.deferredBytes], [2,124]);
  assert.deepEqual([info.importCount, info.importSlow, info.importMaxMs], [3,2,72]);
  assert.deepEqual([info.applyCount, info.applyMaxMs], [1,1]);
  assert.equal(info.terminalHits, 2); assert.equal(info.terminalTransforms, 1);
  assert.equal(bus.hasSubscribers, false);
  const cancel = start(); cancel();
  assert.equal(bus.hasSubscribers, false);
  assert.equal(samples.length, 1);
});

test('empty execution rosters stay cold and a roster removed during import stays removed', async t => {
  const { createExecHostRoutes } = await import('../bridge/dsh-go-bridge/lib/exec-hosts/routes.js');
  let broker, stop, managers = 0, engineLookups = 0;
  const ctx = {
    provide(name, value) { assert.equal(name, 'dshGoExecHosts'); broker = value; },
    inject(names, mount) { mount(this); },
    get() { engineLookups++; },
    effect(setup, label) {
      if (label === 'dsh-go.app-exec-host-providers') managers++;
      else stop = setup();
    },
  };
  const routes = createExecHostRoutes(ctx, {enabled: true});
  t.after(async () => { await stop(); routes.dispose(); });
  broker.emit('hosts', []);
  await import('../bridge/dsh-go-bridge/lib/exec-hosts/provider.js');
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(managers, 0);
  broker.emit('hosts', [{id: 'example'}]);
  broker.emit('hosts', []);
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(managers, 1);
  assert.equal(engineLookups, 0);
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
