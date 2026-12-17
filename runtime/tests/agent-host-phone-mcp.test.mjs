// The phone MCP server the bridge hands to every external agent session.
//   node --test runtime/tests/agent-host-phone-mcp.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

async function load(env) {
  for (const key of ['DSH_GO_PHONE_RELAY', 'DSH_GO_PHONE_BRIDGE', 'DSH_GO_PHONE_MCP']) delete process.env[key];
  Object.assign(process.env, env);
  return import(`../bridge/dsh-go-bridge/lib/agents/phone-mcp.js?${Math.random()}`);
}

test('no relay or no bridge on this host: no phone server', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'phone-mcp-'));
  const { phoneMcpServers } = await load({ DSH_GO_PHONE_RELAY: join(dir, 'relay.cjs'), DSH_GO_PHONE_BRIDGE: join(dir, 'bridge.json') });
  assert.deepEqual(await phoneMcpServers(), []);
});

test('relay and bridge present: one stdio server named phone', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'phone-mcp-'));
  const relay = join(dir, 'relay.cjs'), bridge = join(dir, 'bridge.json');
  writeFileSync(relay, '// relay\n'); writeFileSync(bridge, '{"abstract":"x","tcpPort":1,"token":"t"}');
  const { phoneMcpServers, phoneMcpServer } = await load({ DSH_GO_PHONE_RELAY: relay, DSH_GO_PHONE_BRIDGE: bridge });
  const servers = await phoneMcpServers();
  assert.equal(servers.length, 1);
  assert.deepEqual(servers[0], { name: 'phone', command: process.execPath, args: [relay, bridge] });
  assert.equal(phoneMcpServer().name, 'phone');
});

test('DSH_GO_PHONE_MCP=off keeps the tools away', async () => {
  const dir = mkdtempSync(join(tmpdir(), 'phone-mcp-'));
  const relay = join(dir, 'relay.cjs'), bridge = join(dir, 'bridge.json');
  writeFileSync(relay, '// relay\n'); writeFileSync(bridge, '{}');
  const { phoneMcpServers } = await load({ DSH_GO_PHONE_RELAY: relay, DSH_GO_PHONE_BRIDGE: bridge, DSH_GO_PHONE_MCP: 'off' });
  assert.deepEqual(await phoneMcpServers(), []);
});
