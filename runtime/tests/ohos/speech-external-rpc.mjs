// Real OH entry/voice/PCM channel handlers. Tests control the HMS listener and
// PCM backend callbacks; accepting a method never fabricates playback completion.
import readline from 'node:readline';
import { systemTtsFixture, deferred } from './system-tts-fixture.mjs';

const f = systemTtsFixture();
const pcm = new Map();
let delivered = 0, creation;
const send = row => process.stdout.write(JSON.stringify(row) + '\n');
function deliverEvents() {
  while (delivered < f.events.length) {
    const { channel, messenger, method, ...event } = f.events[delivered++];
    if (method !== 'event') throw Error('unexpected native callback ' + method);
    send({ channel, event });
  }
}
async function handle({ method, args = {} }) {
  switch (method) {
    case 'voice': return f.call(f.methods, args.method, args.arguments).done;
    case 'pcm': {
      const data = { ...args.arguments };
      if (args.method === 'write') data.bytes = Uint8Array.from(data.bytes);
      const result = await f.call(f.pcm, args.method, data).done;
      if (args.method === 'open' && result.value === true) pcm.set(data.id, f.streams.at(-1));
      return result;
    }
    case 'sdk': {
      const e = f.engines.findLast(engine => engine.calls.some(c => c.text === args.text));
      const call = e?.calls.findLast(c => c.text === args.text);
      if (!call) throw Error('no native speech request for ' + args.text);
      const id = call.params.requestId;
      if (args.kind === 'start') e.start(id);
      else if (args.kind === 'done') e.complete(id, 1);
      else if (args.kind === 'error') e.error(id);
      else if (args.kind === 'stopped') e.stopped(id);
      else throw Error('unknown HMS callback ' + args.kind);
      return id;
    }
    case 'renderer': {
      const backend = pcm.get(args.id);
      if (!backend) throw Error('no native PCM owner for ' + args.id);
      if (args.kind === 'start') backend.listener.started();
      else if (['done', 'stopped', 'error'].includes(args.kind)) backend.listener.terminal(args.kind, 'fixture');
      else throw Error('unknown renderer callback ' + args.kind);
      return null;
    }
    case 'background': f.background(); return null;
    case 'gate-create': creation = deferred(); f.change({ create: () => creation.promise }); return null;
    case 'release-create': creation?.resolve(); return null;
    case 'unavailable': f.change({ createError: true }); return null;
    case 'snapshot': return { trace: f.trace, engines: f.engines.map(e => ({ closed: e.closed === true,
      calls: e.calls.map(c => ({ text: c.text, nativeId: c.params.requestId, soundChannel: c.params.extraParams.soundChannel })) })) };
    case 'close':
      creation?.resolve();
      await f.call(f.methods, 'stop').done;
      await f.call(f.pcm, 'stop').done;
      return null;
    default: throw Error('unknown fixture operation ' + method);
  }
}
readline.createInterface({ input: process.stdin }).on('line', line => {
  const row = JSON.parse(line);
  handle(row).then(result => { deliverEvents(); send({ id: row.id, result }); },
    error => { deliverEvents(); send({ id: row.id, error: String(error) }); });
});
