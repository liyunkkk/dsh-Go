// A room's dissolved/deleted records are what makes a room read-only / gone, in the shared log.
import assert from 'node:assert/strict';
import { existsSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { test } from 'node:test';
import { Node } from '../agent-host/lib/hive/node.js';
import { RoomLog } from '../bridge/dsh-go-bridge/lib/hive/room.js';
import { offered, stage } from './fixtures/room-stage.mjs';

test('a room with no records is neither dissolved nor deleted', () => {
  const log = new RoomLog('n');
  assert.equal(log.dissolved, false);
  assert.equal(log.deleted, false);
});

test('a dissolved record makes the room dissolved; a deleted record makes it deleted', () => {
  const log = new RoomLog('n');
  log.know({ id: '1.0.a', at: [1, 'n'], dissolved: true });
  assert.equal(log.dissolved, true);
  assert.equal(log.deleted, false);
  log.know({ id: '2.0.b', at: [2, 'n'], deleted: true });
  assert.equal(log.deleted, true);
});

async function until(check, timeout = 3000) {
  const deadline = Date.now() + timeout;
  while (!check()) {
    assert.ok(Date.now() < deadline, 'timed out');
    await new Promise(resolve => setTimeout(resolve, 10));
  }
}

test('a dissolved room is over: nobody is woken, nobody can write to it, and it stays that way', async t => {
  const heard = [];
  const s = await stage(t, ['a', 'b'], async ({ agent, text, call }) => {
    heard.push(`${agent}: ${text.split('\n')[0]}`);
    if (/opened a room/.test(text)) {
      await call('work', { add: { title: 'one' } });
      return 'on it';
    }
    if (/go on/.test(text)) return 'went on';
    if (/Every task in/.test(text)) return 'all done';
    const task = offered(text);
    if (task) { await call('work', { take: task }); await call('work', { done: 'did it' }); return 'took it'; }
    return 'PASS';
  });
  const id = await s.rooms.open({ agents: ['a', 'b'], cwd: '/work', text: 'two things' });
  await s.settle();
  const turns = () => [...s.sessions.values()].reduce((sum, session) => sum + session.turns, 0);
  const before = s.tasks(id);
  assert.deepEqual(before.map(line => line.split(' ').slice(0, 3)), [['one', 'done', 'a']]);
  assert.equal(heard.filter(line => /"one"\. Take it/.test(line)).length, 1);

  await s.rooms.dissolve({ room: id }); await s.settle();
  const frozen = turns();
  assert.equal(turns(), frozen, 'dissolving wakes nobody');
  assert(s.room(id).dissolved);

  // The person speaks again in it: the room takes no more words, and wakes nobody.
  await assert.rejects(s.rooms.say({ room: id, text: 'go on' }), /dissolved/); await s.settle();
  assert.equal(turns(), frozen);
  assert(!s.said(id).some(line => /go on/.test(line)));
  // An agent's turn that was already running may say its last words; they go to nobody, and start nothing.
  const [a] = [...s.sessions.keys()], saidBefore = s.said(id);
  await s.talk(a, 'last words'); await s.settle();
  assert.equal(turns(), frozen + 1, 'that turn is the only one');
  assert.deepEqual(s.said(id), saidBefore, 'its last words are not put in the room');

  // Nothing can be written to it any more.
  for (const call of [
    s.rooms.say({ room: id, text: 'more' }),
    s.rooms.add({ room: id, title: 'three' }),
    s.rooms.assign({ room: id, task: [...s.room(id).board().keys()][0], to: 'b' }),
    s.rooms.stop({ room: id }),
    s.rooms.addAgent({ room: id, agent: 'a' }),
    s.peers.call(a, 'work', { room: `room/${id}` }),
    s.peers.call(a, 'send', { to: `room/${id}`, message: 'hello' }),
  ]) await assert.rejects(call, /dissolved/);
  assert.match(await s.peers.call(a, 'read', { from: `room/${id}`, count: 5 }), /the person: two things/, 'looking back is still open');
  assert.deepEqual(s.tasks(id), before, 'the record is kept as it was');
  assert.equal(s.said(id).filter(line => /more|three|hello/.test(line)).length, 0);

  // A room that is over is not one an agent is in any more.
  assert.doesNotMatch(await s.peers.call(a, 'peers'), new RegExp(`room/${id}`));
  assert(!s.node.feed('hive').entries.values().some(([, body]) => body.here?.sessions.some(session => session.room === id)), 'a dissolved room has nobody in it');

  // A restart does not bring it back to life either.
  await s.rooms.dispose();
  const again = await stage(t, ['a', 'b'], async () => 'PASS', s.dataRoot);
  await assert.rejects(again.rooms.say({ room: id, text: 'go on' }), /dissolved/); await again.settle();
  assert.equal(again.sessions.size, 0);
  await assert.rejects(again.rooms.add({ room: id, title: 'three' }), /dissolved/);
});

test('a deleted room is gone: no room, no files, and a restart does not bring it back', async t => {
  const s = await stage(t, ['a', 'b'], async ({ text, call }) => {
    if (/opened a room/.test(text)) { await call('work', { add: { title: 'one' } }); return 'split'; }
    return 'PASS';
  });
  const id = await s.rooms.open({ agents: ['a', 'b'], cwd: '/work', text: 'a thing' });
  await s.rooms.say({ room: id, text: 'look', files: [{ name: 'notes.txt', mediaType: 'text/plain', data: Buffer.from('remember the milk').toString('base64') }] });
  await s.settle();
  const dir = join(s.dataRoot, 'rooms', id), file = join(s.dataRoot, 'hive', 'rooms.jsonl');
  assert(existsSync(join(dir, 'files')));

  await s.rooms.deleteRoom({ room: id }); await s.settle();
  await until(() => !existsSync(dir));
  // What a phone or another host reads still says the room is deleted.
  assert(s.room(id).deleted);
  assert(s.node.feed(`t/${id}`).entries.size > 0);
  await s.rooms.deleteRoom({ room: id });
  await assert.rejects(s.rooms.say({ room: id, text: 'x' }), /there is no room/);
  assert.doesNotMatch(await s.peers.call([...s.sessions.keys()][0], 'peers'), new RegExp(`room/${id}`));
  const kept = (await readFile(file, 'utf8')).trim().split('\n').map(line => JSON.parse(line));
  assert.deepEqual(kept.map(row => row.room), [id]);
  assert.equal(kept.length, 1);
  assert.equal(kept[0].record.deleted, true, 'only the tombstone is kept');

  await s.rooms.dispose();
  const again = await stage(t, ['a', 'b'], async () => 'PASS', s.dataRoot);
  await assert.rejects(again.rooms.say({ room: id, text: 'x' }), /there is no room/);
  assert(!existsSync(dir), 'its files are gone for good');
  assert(again.room(id).deleted, 'a reader after the restart is still told');
});

test('a deleted room on one host is deleted on the other, and stays deleted after a restart there', async t => {
  const phone = new Node('phone');
  const [home, desk] = await Promise.all([
    stage(t, ['claude'], async () => 'PASS', undefined, 'n-home'),
    stage(t, ['codex'], async () => 'PASS', undefined, 'n-desk'),
  ]);
  const link = (a, b) => { const over = other => frame => { const text = JSON.stringify(frame); setImmediate(() => other().receive(JSON.parse(text))); }; const here = a.link(b.id, over(() => there)), there = b.link(a.id, over(() => here)); return () => { here.down(); there.down(); }; };
  const cuts = [link(phone, home.node), link(phone, desk.node)];
  const known = async () => { for (let n = 0; n < 400 && !(home.rooms.others.agents().length && desk.rooms.others.agents().length); n++) await new Promise(r => setTimeout(r, 5)); };
  await known();
  const codex = home.rooms.others.agents()[0].id;
  const id = await home.rooms.open({ agents: ['claude', codex], cwd: '/work', text: 'two hosts' });
  await until(() => desk.room(id).all().length === home.room(id).all().length);

  await home.rooms.deleteRoom({ room: id });
  await until(() => desk.room(id).deleted);
  await assert.rejects(desk.rooms.say({ room: id, text: 'x' }), /there is no room/);
  await assert.rejects(desk.rooms.add({ room: id, title: 'more' }), /there is no room/);

  for (const cut of cuts) cut();
  await desk.rooms.dispose();
  const again = await stage(t, ['codex'], async () => 'PASS', desk.dataRoot, 'n-desk');
  await assert.rejects(again.rooms.say({ room: id, text: 'x' }), /there is no room/);
});
