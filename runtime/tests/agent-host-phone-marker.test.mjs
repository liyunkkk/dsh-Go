// DSH_GO_PHONE is the explicit phone marker; DSH_GO_INSTANCE_ID is a lifecycle marker and never makes a phone.
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';

const MARKERS = ['DSH_GO_PHONE', 'DSH_GO_RUNTIME_ROOT', 'DSH_GO_OHOS_NATIVE_LIBRARY_DIR', 'DSH_GO_INSTANCE_ID', 'IS_SANDBOX'];

for (const [name, path] of [['host', '../agent-host/lib/agents/'], ['bridge', '../bridge/dsh-go-bridge/lib/agents/']]) {
  const [{ AgentHub }, { createAgentCommands, runAgentCommand }] = await Promise.all([
    import(new URL(`${path}hub.js`, import.meta.url)), import(new URL(`${path}commands.js`, import.meta.url)),
  ]);
  const settings = hub => runAgentCommand(createAgentCommands(hub), { op: 'settings' });

  for (const [label, env, phone] of [
    ['DSH_GO_PHONE=1', { DSH_GO_PHONE: '1' }, true],
    ['DSH_GO_INSTANCE_ID alone', { DSH_GO_INSTANCE_ID: 'inst-1' }, false],
  ]) {
    test(`${name}: ${label} -> phone=${phone}`, async t => {
      const saved = Object.fromEntries(MARKERS.map(key => [key, process.env[key]]));
      for (const key of MARKERS) delete process.env[key];
      Object.assign(process.env, env);
      const root = mkdtempSync(join(tmpdir(), 'agent-phone-marker-'));
      let hub, sandbox;
      try {
        hub = new AgentHub({ dataRoot: root, load: async () => ({ claudeBackend: { id: 'claude' }, codexBackend: { id: 'codex' }, ACP_PRESETS: [] }) });
        sandbox = process.env.IS_SANDBOX;
      } finally {
        for (const key of MARKERS) {
          if (saved[key] === undefined) delete process.env[key];
          else process.env[key] = saved[key];
        }
      }
      t.after(async () => { await hub.dispose(); rmSync(root, { recursive: true, force: true }); });
      const reply = await settings(hub);
      assert.equal(reply.ok, true, JSON.stringify(reply.error));
      assert.deepEqual(reply.result, { idleMinutes: phone ? 10 : 30, maxLive: phone ? 2 : 4, phone });
      if (phone) assert.equal(sandbox, '1');
      else assert.notEqual(sandbox, '1');
    });
  }
}
