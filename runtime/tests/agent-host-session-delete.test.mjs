// What a Host can do to an agent's saved session: Claude deletes it, Codex archives it,
// agy is deleted through its own CLI, and a backend with neither is refused. A live
// session is closed before its saved one goes, and what was read of it is forgotten.
import assert from 'node:assert/strict';
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { delimiter, join } from 'node:path';
import { test } from 'node:test';

for (const [name, path] of [['host', '../agent-host/lib/agents/'], ['bridge', '../bridge/dsh-go-bridge/lib/agents/']]) {
  const [{ AgentHub }, { createAgentCommands, runAgentCommand }] = await Promise.all([
    import(new URL(`${path}hub.js`, import.meta.url)), import(new URL(`${path}commands.js`, import.meta.url)),
  ]);
  const ok = reply => { assert.equal(reply.ok, true, JSON.stringify(reply.error)); return reply.result; };
  const failed = (reply, code) => { assert.equal(reply.ok, false); assert.equal(reply.error.code, code, reply.error.message); };

  function fixture(t, { codexAction = 'archive', plain = true, agy = false } = {}) {
    const root = mkdtempSync(join(tmpdir(), 'agent-session-delete-'));
    const calls = [];
    const opened = [];
    const sessionOf = (id, sessionId) => {
      const session = {
        ref: { backendId: id, sessionId }, cwd: root, status: 'idle', capabilities: {},
        history: async () => [], subscribe: () => () => {}, async dispose() { session.status = 'disposed'; },
      };
      opened.push(session);
      return session;
    };
    const backend = (id, catalog) => ({
      id, descriptor: { label: id }, detect: async () => ({ installed: true }),
      async open(target) { return sessionOf(id, target.sessionId ?? 'new'); },
      ...(catalog ? { catalog } : {}),
    });
    const claude = backend('claude', {
      async list() { calls.push(['list', 'claude']); return [{ id: 'gone', title: { text: 'Gone' }, cwd: root }]; },
      async delete(sessionId, cwd) { calls.push(['delete', sessionId, cwd, opened[0]?.status]); },
    });
    const codex = backend('codex', {
      ...(codexAction ? { deleteAction: codexAction } : {}),
      async list() { calls.push(['list', 'codex']); return []; },
      async delete(sessionId, cwd) { calls.push(['delete', sessionId, cwd, opened[0]?.status]); },
    });
    const plainBackend = backend('acp:plain');
    const presets = [
      ...(plain ? [{ key: 'plain', label: 'Plain', command: 'plain' }] : []),
      ...(agy ? [{ key: 'agy', label: 'Antigravity', command: 'agy' }] : []),
    ];
    const hub = new AgentHub({ dataRoot: join(root, 'agents'), maxLive: 8, load: async () => ({
      claudeBackend: claude, codexBackend: codex, ACP_PRESETS: presets,
      createAcpBackend: spec => backend(`acp:${spec.key}`, { async list() { calls.push(['list', `acp:${spec.key}`]); return []; } }),
    }) });
    const ops = createAgentCommands(hub);
    t.after(async () => { await hub.dispose(); rmSync(root, { recursive: true, force: true }); });
    return { root, hub, calls, opened, run: message => runAgentCommand(ops, { id: 1, ...message }),
      open: (backendId, sessionId) => hub.start({ backendId, target: { kind: 'resume', sessionId, cwd: root } }),
      action: async backendId => (await hub.list()).find(row => row.id === backendId).deleteAction };
  }

  test(`${name}: a live session is closed, then its saved one is deleted and forgotten`, async t => {
    const f = fixture(t);
    assert.equal(await f.action('claude'), 'delete');
    await f.open('claude', 'gone');
    assert.deepEqual((await f.hub.sessions('claude', { cwd: f.root, cached: true })).map(row => row.id), ['gone']);
    assert.deepEqual(ok(await f.run({ op: 'session-delete', backend: 'claude', sessionId: 'gone', cwd: f.root })),
      { backend: 'claude', sessionId: 'gone', action: 'delete' });
    // Deleted only once the agent that was writing it had stopped.
    assert.deepEqual(f.calls.at(-1), ['delete', 'gone', f.root, 'disposed']);
    assert.equal(f.hub.liveSessions().length, 0);
    // What was read of the backend, and of the session, no longer holds.
    assert.deepEqual((await f.hub.sessions('claude', { cwd: f.root, cached: true })).map(row => row.id), ['gone']);
    assert.equal(f.calls.filter(call => call[0] === 'list').length, 2);
  });

  test(`${name}: a backend that only archives says so, and one that can do neither is refused`, async t => {
    const f = fixture(t);
    assert.equal(await f.action('codex'), 'archive');
    assert.equal(await f.action('acp:plain'), null);
    assert.deepEqual(ok(await f.run({ op: 'session-delete', backend: 'codex', sessionId: 'thread-1' })),
      { backend: 'codex', sessionId: 'thread-1', action: 'archive' });
    failed(await f.run({ op: 'session-delete', backend: 'acp:plain', sessionId: 's1' }), 'unsupported');
    failed(await f.run({ op: 'session-delete', backend: 'nope', sessionId: 's1' }), 'unknown-backend');
    for (const message of [{ op: 'session-delete', sessionId: 's1' }, { op: 'session-delete', backend: 'claude' }]) {
      failed(await f.run(message), 'bad-request');
    }
    // A backend's own word for it is what the App is told.
    const declared = fixture(t, { codexAction: 'trash' });
    assert.equal(await declared.action('codex'), 'trash');
  });

  test(`${name}: the folder of a session may be written as ~`, async t => {
    const f = fixture(t);
    ok(await f.run({ op: 'session-delete', backend: 'claude', sessionId: 's1', cwd: '~' }));
    assert.deepEqual(f.calls.at(-1), ['delete', 's1', homedir(), undefined]);
  });

  test(`${name}: agy is deleted by its own CLI, beside a launcher of the same name`, { skip: process.platform === 'win32' }, async t => {
    const f = fixture(t, { plain: false, agy: true });
    const bin = join(f.root, 'bin'), records = join(f.root, 'records');
    mkdirSync(bin);
    const script = (body) => { const file = join(bin, body.name); writeFileSync(file, `#!/bin/sh\n${body.text}\n`); chmodSync(file, 0o755); };
    script({ name: 'agy', text: 'echo "the launcher must not run" >&2\nexit 9' });
    script({ name: 'agy.real', text: `printf '%s\\n' "$*" >> "${records}"\nexit "\${AGY_EXIT:-0}"` });
    const saved = { PATH: process.env.PATH, AGY_EXIT: process.env.AGY_EXIT };
    process.env.PATH = `${bin}${delimiter}${process.env.PATH}`;
    t.after(() => { for (const [key, value] of Object.entries(saved)) { if (value === undefined) delete process.env[key]; else process.env[key] = value; } });

    assert.equal(await f.action('acp:agy'), 'delete');
    await f.open('acp:agy', 'conv-1');
    assert.deepEqual(ok(await f.run({ op: 'session-delete', backend: 'acp:agy', sessionId: 'conv-1' })),
      { backend: 'acp:agy', sessionId: 'conv-1', action: 'delete' });
    assert.equal(f.opened[0].status, 'disposed');
    assert.equal(readFileSync(records, 'utf8').trim(), 'conversations clean -y conv-1');

    // A refusal by the CLI is the Host's failure, not a silent success.
    process.env.AGY_EXIT = '3';
    failed(await f.run({ op: 'session-delete', backend: 'acp:agy', sessionId: 'conv-2' }), 'delete-failed');
  });
}
