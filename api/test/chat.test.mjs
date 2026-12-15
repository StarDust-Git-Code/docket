import { test } from 'node:test';
import assert from 'node:assert/strict';
import { Temporal } from '@js-temporal/polyfill';
import { draft, gemini } from '../dist/chat.js';

const pcb = {
  kind: 'add', targetId: null, title: 'Review the S-POD PCB', notes: null, done: null,
  deadline: 'time', datePhrase: 'tomorrow', timePhrase: '6',
};
const photos = {
  kind: 'add', targetId: null, title: 'Send the enclosure photos', notes: null, done: null,
  deadline: 'none', datePhrase: null, timePhrase: null,
};
const request = {
  timeZone: 'Asia/Kolkata',
  messages: ['Review the S-POD PCB tomorrow at 6 and add a task to send the enclosure photos.'],
};
const now = Temporal.Instant.from('2026-12-14T19:00:00Z');
const fake = (...changes) => async () => ({ question: null, changes });

test('clarifies a bare time without issuing a partial batch', async () => {
  const result = await draft(request, [], fake(pcb, photos), now);
  assert.equal(result.referenceDate, '2026-12-15');
  assert.match(result.question, /AM or PM/i);
  assert.equal(result.operations, undefined);
});

test('resolves the Asia/Kolkata follow-up against the original local date', async () => {
  const result = await draft({
    ...request,
    messages: [...request.messages, '6 PM'],
    referenceDate: '2026-12-14',
  }, [], fake({ ...pcb, timePhrase: '6 PM' }, photos), now);
  assert.deepEqual(result.operations.map(op => op.task.due), [
    { kind: 'time', at: '2026-12-15T12:30:00Z', zone: 'Asia/Kolkata' }, null,
  ]);
});

test('date-only requests remain date-only and unsupported dates are clarified', async () => {
  const result = await draft({
    ...request,
    messages: ['Review the S-POD PCB tomorrow'],
  }, [], fake({ ...pcb, deadline: 'date', timePhrase: null }), now);
  assert.deepEqual(result.operations[0].task.due, { kind: 'date', date: '2026-12-16' });
  const unclear = await draft({
    ...request,
    messages: ['Review the S-POD PCB next Friday'],
  }, [], fake({ ...pcb, deadline: 'date', datePhrase: 'next Friday', timePhrase: null }), now);
  assert.match(unclear.question, /calendar date/i);
});

test('rejects a made-up time and a DST-skipped time', async () => {
  const madeUp = await draft(request, [], fake({ ...pcb, timePhrase: '6 PM' }), now);
  assert.match(madeUp.question, /include the exact/i);
  const spring = await draft({
    timeZone: 'America/New_York',
    messages: ['Review the S-POD PCB on 2027-03-14 at 2:30 AM'],
  }, [], fake({ ...pcb, datePhrase: '2027-03-14', timePhrase: '2:30 AM' }), now);
  assert.match(spring.question, /clocks change/i);
});

test('validates provider output and uses a current revision for an existing task', async () => {
  const existing = { id: '6c77a499-b8d3-44a2-99bb-945190b83900', title: 'PCB', notes: '', due: null, done: false, revision: 4, updatedAt: now.toString(), source: 'manual' };
  const change = { ...photos, kind: 'update', targetId: existing.id, done: true, title: null, deadline: 'unchanged' };
  const result = await draft({ ...request, messages: ['Complete PCB'] }, [existing], fake(change), now);
  assert.deepEqual(result.operations, [{ kind: 'update', id: existing.id, revision: 4, patch: { done: true } }]);
  const unknown = await draft(request, [], fake(change), now);
  assert.match(unknown.question, /which task/i);
  await assert.rejects(draft(request, [], async () => ({ arbitraryWrite: true }), now));
});

test('Gemini adapter sends a schema and accepts only a completed JSON candidate', async () => {
  const original = globalThis.fetch;
  try {
    globalThis.fetch = async (url, options) => {
      assert.equal(url, 'https://generativelanguage.googleapis.com/v1beta/models/model-fixture:generateContent');
      assert.equal(options.headers['x-goog-api-key'], 'fixture-only');
      assert.equal(options.redirect, 'error');
      assert.equal(JSON.parse(options.body).generationConfig.responseJsonSchema.type, 'object');
      return new Response(JSON.stringify({
        candidates: [{ finishReason: 'STOP', content: { parts: [{ text: JSON.stringify({ question: null, changes: [photos] }) }] } }],
      }));
    };
    const result = await draft({ ...request, messages: ['Send the enclosure photos'] }, [], gemini('fixture-only', 'model-fixture'), now);
    assert.equal(result.operations[0].task.title, photos.title);
    globalThis.fetch = async () => new Response(JSON.stringify({ candidates: [{ finishReason: 'MAX_TOKENS' }] }));
    await assert.rejects(draft(request, [], gemini('fixture-only', 'model-fixture'), now), /incomplete/);
  } finally {
    globalThis.fetch = original;
  }
});

test('accepts explicit 24-hour 10:30 and clarifies colloquial ambiguity', async () => {
  const timed = { ...pcb, timePhrase: '10:30' };
  const result = await draft({
    ...request, messages: ['Review tomorrow at 10:30 (24-hour time)'],
  }, [], fake(timed), now);
  assert.deepEqual(result.operations[0].task.due,
    { kind: 'time', at: '2026-12-16T05:00:00Z', zone: 'Asia/Kolkata' });
  const ambiguous = await draft({
    ...request, messages: ['Review tomorrow at 10:30'],
  }, [], fake(timed), now);
  assert.match(ambiguous.question, /AM or PM/i);
});

test('latest deadline withdrawal overrides a stale model proposal', async () => {
  const timed = { ...pcb, timePhrase: '18:00' };
  const undated = await draft({
    ...request, messages: ['Review tomorrow at 18:00 (not 18:00 actually, leave undated)'],
  }, [], fake(timed), now);
  assert.equal(undated.operations[0].task.due, null);
  const dateOnly = await draft({
    ...request, messages: ['Review tomorrow at 18:00', 'Actually date only, drop the time'],
  }, [], fake(timed), now);
  assert.deepEqual(dateOnly.operations[0].task.due, { kind: 'date', date: '2026-12-16' });
  const conflicting = await draft({
    ...request, messages: ['Review tomorrow at 18:00', 'Actually 19:00 instead of 18:00'],
  }, [], fake(timed), now);
  assert.match(conflicting.question, /deadline changed/i);
  const sameClause = await draft({
    ...request, messages: ['Review tomorrow at 18:00 but actually make it 19:00'],
  }, [], fake(timed), now);
  assert.match(sameClause.question, /deadline changed/i);
  const multiple = await draft({
    ...request, messages: ['Review tomorrow at 18:00 and send photos', 'Leave it undated'],
  }, [], fake(timed, photos), now);
  assert.match(multiple.question, /which task/i);
});

test('keeps full month-and-year dates grounded when splitting corrections', async () => {
  const result = await draft({
    ...request, messages: ['Review January 15, 2027'],
  }, [], fake({ ...pcb, deadline: 'date', datePhrase: 'January 15, 2027', timePhrase: null }), now);
  assert.deepEqual(result.operations[0].task.due, { kind: 'date', date: '2027-01-15' });
});

test('“Don’t set a deadline after all” clears a stale date or time', async () => {
  for (const oldProposal of [
    { ...pcb, timePhrase: '18:00' },
    { ...pcb, deadline: 'date', timePhrase: null },
  ]) {
    const result = await draft({
      ...request,
      messages: ['Review tomorrow at 18:00', 'Don’t set a deadline after all'],
    }, [], fake(oldProposal), now);
    assert.equal(result.operations[0].task.due, null);
  }
});

test('an explicit date restores a deadline after a withdrawal without restoring an old time', async () => {
  const messages = ['Review tomorrow at 18:00', 'Leave it undated', 'Set the due date to tomorrow'];
  const expected = { kind: 'date', date: '2026-12-16' };
  for (const proposal of [
    { ...pcb, deadline: 'date', timePhrase: null },
    { ...pcb, deadline: 'none', datePhrase: null, timePhrase: null },
    { ...pcb, timePhrase: '18:00' },
  ]) {
    const result = await draft({ ...request, messages }, [], fake(proposal), now);
    assert.deepEqual(result.operations[0].task.due, expected);
  }
  const differentDate = await draft({
    ...request,
    messages: [...messages.slice(0, -1), 'Set the deadline for January 15, 2027'],
  }, [], fake({ ...pcb, timePhrase: '18:00' }), now);
  assert.deepEqual(differentDate.operations[0].task.due, { kind: 'date', date: '2027-01-15' });
  const withdrawnAgain = await draft({
    ...request, messages: [...messages, "Don't set a deadline after all"],
  }, [], fake({ ...pcb, deadline: 'date', timePhrase: null }), now);
  assert.equal(withdrawnAgain.operations[0].task.due, null);
});

test('a passing mention of a date does not restore a withdrawn deadline', async () => {
  const result = await draft({
    ...request,
    messages: ['Review tomorrow at 18:00', 'Leave it undated', "I'll be at a conference tomorrow"],
  }, [], fake({ ...pcb, timePhrase: '18:00' }), now);
  assert.equal(result.operations[0].task.due, null);
});
