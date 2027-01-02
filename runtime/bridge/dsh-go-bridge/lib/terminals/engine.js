import * as nodeModule from 'node:module';
import { createHash } from 'node:crypto';
import { channel } from 'node:diagnostics_channel';
import { readFileSync } from 'node:fs';
import { dirname, isAbsolute } from 'node:path';
import { pathToFileURL } from 'node:url';

const PACKAGE = '@deepseek-ai/dsh-api-terminal-controller';

// Only the standalone archive carries a build-time transform. Reuse it if
// both source (including any earlier loader changes) and Node still match.
function preparedFiles() {
  try {
    const cache = JSON.parse(readFileSync(new URL('./prepared.json', import.meta.url), 'utf8'));
    if (cache.node === process.versions.node) return cache.files;
  } catch { /* ordinary npm bridge, old archive or malformed cache */ }
}

// The engine publishes BrowserTerminal, TerminalRetention and shell discovery
// only through its `./src/*` TypeScript export. Node does not strip types
// under node_modules, so a load hook transpiles that one directory while the
// three entry points are imported from this Host's own install.
async function load(anchor) {
  const require = nodeModule.createRequire(anchor);
  const urls = ['terminal.ts', 'retention.ts', 'shells.ts'].map(name => pathToFileURL(require.resolve(`${PACKAGE}/src/${name}`)).href);
  const sources = `${dirname(urls[0])}/`;
  const prepared = preparedFiles();
  const stages = channel('dsh-go.boot');
  const hooks = nodeModule.registerHooks({
    load(url, context, next) {
      if (!url.startsWith(sources) || !url.endsWith('.ts')) return next(url, context);
      const { source } = next(url, { ...context, format: 'module' });
      const text = String(source);
      const cached = prepared?.[url.slice(sources.length)];
      if (typeof cached?.js === 'string' && cached.digest === createHash('sha256').update(text + '\0' + cached.js).digest('hex')) {
        stages.publish('terminalHit');
        return { format: 'module', source: cached.js, shortCircuit: true };
      }
      stages.publish('terminalTransform');
      return { format: 'module', source: nodeModule.stripTypeScriptTypes(text, { mode: 'transform' }), shortCircuit: true };
    },
  });
  try {
    const [{ BrowserTerminal }, { TerminalRetention }, { resolveShell, discoverShells }] = await Promise.all(urls.map(url => import(url)));
    return { BrowserTerminal, TerminalRetention, resolveShell, discoverShells };
  } finally { hooks.deregister(); }
}

/** The terminal helpers of the running engine, or undefined when they cannot be loaded. */
export async function loadTerminalEngine(anchor) {
  if (typeof anchor !== 'string' || !isAbsolute(anchor)) return;
  try {
    const engine = await load(anchor);
    if (Object.values(engine).every(value => typeof value === 'function')) return engine;
  } catch {}
}
