// The App's phone tools for every external agent session (Antigravity, Claude Code, Codex, pi, ...).
//
// DSH's own sessions reach the phone through the stdio relay the App writes at every engine start
// (/opt/dsh-app/phone/relay.cjs): it speaks MCP on stdio and forwards to the App's phone bridge
// named in /var/lib/dsh-app/phone/bridge.json. Handing the same relay to the hub's sessions gives
// every backend the phone_* tools without a second app. The relay carries no tool definitions (they
// live in the APK) and the bridge's token decides what the tools may do (phone_shell follows the
// Terminal Permission tier), so nothing here grants more than a DSH session has.
import { existsSync } from 'node:fs';

const RELAY = process.env.DSH_GO_PHONE_RELAY?.trim() || '/opt/dsh-app/phone/relay.cjs';
const BRIDGE = process.env.DSH_GO_PHONE_BRIDGE?.trim() || '/var/lib/dsh-app/phone/bridge.json';

/** The phone MCP server for a session about to open, or undefined where there is no phone bridge. */
export function phoneMcpServer() {
  if (process.env.DSH_GO_PHONE_MCP === 'off') return undefined;
  if (!existsSync(RELAY) || !existsSync(BRIDGE)) return undefined;
  return { name: 'phone', command: process.execPath, args: [RELAY, BRIDGE] };
}

/** What the hub's `mcpServers(cwd, key)` gets: the phone relay when this host has one. */
export const phoneMcpServers = async () => {
  const server = phoneMcpServer();
  return server ? [server] : [];
};
