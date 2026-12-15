import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash, randomBytes, randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { auth } from '../dist/auth.js';
import { database, migrate, Store } from '../dist/store.js';
import { serve } from '../dist/server.js';
import { Taskdeck, TaskdeckError } from 'taskdeck-sdk';

const testUrl = process.env.TASKDECK_TEST_DATABASE_URL;
test('HTTP, SDK, and durable Postgres integration', { skip: !testUrl }, async t => {
  // This test is written for a fresh disposable database.
  const pool = database(testUrl);
  t.after(async () => { await pool.end(); });
  await Promise.all([migrate(pool), migrate(pool)]);
  const store = new Store(pool);
  assert.equal((await store.list()).length, 0);

  const credentials = [
    { id: 'app', client: 'android', scopes: ['read', 'write', 'chat'] },
    { id: 'integration', client: 'external', scopes: ['read', 'write'] },
    { id: 'writer', client: 'external', scopes: ['write'] },
    { id: 'reader', client: 'external', scopes: ['read'] },
  ].map(entry => {
    const raw = randomBytes(32).toString('hex');
    return { ...entry, raw, sha256: createHash('sha256').update(raw).digest('hex') };
  });
  const config = JSON.stringify(credentials.map(({ raw, ...entry }) => entry));
  const provider = async () => ({
    question: null,
    changes: [{ kind: 'add', targetId: null, title: 'Inspect samples', notes: null, done: null, deadline: 'date', datePhrase: 'tomorrow', timePhrase: null }],
  });
  let server;
  async function start() {
    server = serve({ authenticate: auth(config), store: new Store(pool), provider });
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    return 'http://127.0.0.1:' + server.address().port;
  }
  let baseUrl = await start();
  t.after(() => new Promise(resolve => server.close(resolve)));
  const sdk = id => new Taskdeck({ baseUrl, token: credentials.find(item => item.id === id).raw, allowLoopbackHttp: true, timeoutMs: 5000 });
  const appHeaders = { authorization: 'Bearer ' + credentials[0].raw, 'content-type': 'application/json' };
  const id = randomUUID();
  const requestId = randomUUID();
  const creation = { id, title: 'Review PCB', due: { kind: 'date', date: '2027-01-15' } };

  await t.test('auth, scope boundary and public health', async () => {
    const health = await fetch(baseUrl + '/healthz');
    assert.deepEqual(await health.json(), { ok: true });
    const unauth = await fetch(baseUrl + '/v1/tasks');
    assert.equal(unauth.status, 401);
    assert.deepEqual(await unauth.json(), { error: 'unauthorized' });
    await assert.rejects(sdk('writer').list(), error => error instanceof TaskdeckError && error.status === 403);
    await assert.rejects(sdk('reader').add(creation), error => error.status === 403);
    const forbiddenChat = await fetch(baseUrl + '/v1/chat/draft', {
      method: 'POST', headers: { ...appHeaders, authorization: 'Bearer ' + credentials[1].raw },
      body: JSON.stringify({ timeZone: 'Asia/Kolkata', messages: ['Inspect samples tomorrow'] }),
    });
    assert.equal(forbiddenChat.status, 403);
  });

  await t.test('concurrent replay is atomic and preserves a date-only external task', async () => {
    const [first, second] = await Promise.all([
      sdk('integration').add(creation, requestId), sdk('integration').add(creation, requestId),
    ]);
    assert.deepEqual(first, second);
    assert.equal(first.source, 'external');
    assert.equal(first.revision, 1);
    assert.deepEqual(first.due, creation.due);
    assert.equal((await sdk('reader').list()).length, 1);
    await assert.rejects(sdk('integration').add({ ...creation, title: 'Different' }, requestId),
      error => error.status === 409 && error.code === 'idempotency_key_reused');
  });

  await t.test('revision conflict rolls back the full batch', async () => {
    const saved = await sdk('writer').update(id, 1, { due: { kind: 'time', at: '2027-01-15T18:00:00+05:30', zone: 'Asia/Kolkata' } });
    assert.equal(saved.due.at, '2027-01-15T12:30:00Z');
    assert.equal(saved.revision, 2);
    await assert.rejects(sdk('writer').mutate([
      { kind: 'add', id: randomUUID(), task: { title: 'Roll back', notes: '', due: null, done: false } },
      { kind: 'update', id, revision: 1, patch: { done: true } },
    ]), error => error.code === 'revision_conflict');
    const tasks = await sdk('reader').list();
    assert.equal(tasks.length, 1);
    assert.equal(tasks[0].done, false);
  });

  await t.test('chat drafts do not mutate and apply through the regular write route', async () => {
    const response = await fetch(baseUrl + '/v1/chat/draft', {
      method: 'POST', headers: appHeaders,
      body: JSON.stringify({ timeZone: 'Asia/Kolkata', messages: ['Inspect samples tomorrow'] }),
    });
    assert.equal(response.status, 200);
    const draft = await response.json();
    assert.equal((await store.list()).length, 1);
    const applied = await fetch(baseUrl + '/v1/mutations', {
      method: 'POST', headers: { ...appHeaders, 'idempotency-key': randomUUID() },
      body: JSON.stringify({ operations: draft.operations }),
    });
    assert.equal(applied.status, 200);
    assert.equal((await applied.json()).tasks[0].source, 'chat');
    assert.equal((await store.list()).length, 2);
  });

  await t.test('API restart preserves results and idempotency receipts', async () => {
    await new Promise(resolve => server.close(resolve));
    baseUrl = await start();
    const replay = await sdk('integration').add(creation, requestId);
    assert.equal(replay.revision, 1);
    const current = await sdk('reader').list();
    assert.equal(current.length, 2);
    assert.equal(current.find(task => task.id === id).revision, 2);
  });
});
