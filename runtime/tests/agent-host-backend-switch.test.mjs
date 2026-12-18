// Per-backend start/stop: stop ends live sessions and refuses new ones; start clears the mark.
import assert from 'node:assert/strict';
import { existsSync, mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';

const create = { backendId: 'codex', target: { kind: 'create', cwd: '/switch-fixture' } };

for (const [name, path] of [['host', '../agent-host/lib/agents/'], ['bridge', '../bridge/dsh-go-bridge/lib/agents/']]) {
  const [{ AgentHub }, { createAgentCommands, runAgentCommand }] = await Promise.all([
    import(new URL(`${path}hub.js`, import.meta.url)), import(new URL(`${path}commands.js`, import.meta.url)),
  ]);
  const fixture = t => {
    const root = mkdtempSync(join(tmpdir(), 'agent-switch-'));
    const sessions = [];
    const backend = { id: 'codex', descriptor: { label: 'Codex' }, detect: async () => ({ installed: true }), async open() {
      const id = `s${sessions.length + 1}`;
      const session = {
        ref: { backendId: 'codex', sessionId: id }, cwd: '/switch-fixture', status: 'idle', capabilities: {},
        history: async () => [], subscribe: () => () => {}, async dispose() { session.status = 'disposed'; },
      };
      sessions.push(session);
      return session;
    } };
    const make = () => new AgentHub({ dataRoot: root, load: async () => ({ claudeBackend: { id: 'claude', descriptor: { label: 'Claude' }, detect: async () => ({ installed: true }) }, codexBackend: backend, ACP_PRESETS: [] }) });
    const hub = make();
    t.after(async () => { await hub.dispose(); rmSync(root, { recursive: true, force: true }); });
    return { root, hub, sessions, make };
  };

  test(`${name}: stop closes live sessions, refuses new ones, persists, start clears`, async t => {
    const f = fixture(t);
    const commands = createAgentCommands(f.hub);
    const run = message => runAgentCommand(commands, message);
    assert.equal((await f.hub.list({ only: [] })).find(row => row.id === 'codex').stopped, false);
    await f.hub.start(create);
    assert.equal(f.sessions.length, 1);
    const stopped = await run({ op: 'backend-stop', backend: 'codex' });
    assert.equal(stopped.ok, true, JSON.stringify(stopped.error));
    assert.deepEqual(stopped.result, { backend: 'codex', stopped: true, closed: 1 });
    assert.equal(f.sessions[0].status, 'disposed');
    await assert.rejects(f.hub.start(create), error => error.code === 'agent-stopped');
    assert.equal(f.sessions.length, 1);
    assert.equal((await f.hub.list({ only: [] })).find(row => row.id === 'codex').stopped, true);
    assert.ok(existsSync(join(f.root, 'backend-state.json')));
    assert.deepEqual(JSON.parse(readFileSync(join(f.root, 'backend-state.json'), 'utf8')), { disabled: ['codex'] });
    const next = f.make();
    await assert.rejects(next.start(create), error => error.code === 'agent-stopped');
    await next.dispose();
    const started = await run({ op: 'backend-start', backend: 'codex' });
    assert.equal(started.ok, true, JSON.stringify(started.error));
    assert.deepEqual(started.result, { backend: 'codex', stopped: false, closed: 0 });
    assert.equal((await f.hub.list({ only: [] })).find(row => row.id === 'codex').stopped, false);
    await f.hub.start(create);
    assert.equal(f.sessions.length, 2);
  });

  test(`${name}: stopping an unknown backend is refused`, async t => {
    const f = fixture(t);
    await assert.rejects(f.hub.setBackendStopped('nope', true), error => error.code === 'unknown-backend');
  });
}
