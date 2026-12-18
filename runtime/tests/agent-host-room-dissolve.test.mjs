// A room's dissolved/deleted records are what makes a room read-only / gone, in the shared log.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { RoomLog } from '../bridge/dsh-go-bridge/lib/hive/room.js';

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
