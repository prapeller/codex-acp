import assert from 'node:assert/strict';
import test from 'node:test';
import { isDeepStrictEqual } from 'node:util';
import { createPendingPromptQueue } from '../codex-acp.mjs';

const text = (value) => ({ type: 'text', text: value });
const message = (sessionId, ...prompt) => ({ sessionId, prompt });
const heading = (index, count) => text(`User message ${index} of ${count}:\n`);

test('a retry sends each queued message and attachment in order', () => {
  const queue = createPendingPromptQueue(isDeepStrictEqual);
  const agent = {};
  const image = { type: 'image', data: 'AQID', mimeType: 'image/png' };
  const first = message('chat', text('First'), image);
  const second = message('chat', text('Second'));

  queue.enqueue(agent, first);
  queue.enqueue(agent, structuredClone(first));
  queue.enqueue(agent, second);

  const expected = [heading(1, 2), ...first.prompt, heading(2, 2), ...second.prompt];
  assert.deepEqual(queue.prepare(agent, structuredClone(second)).params.prompt, expected);
  // A failure before Codex accepts the turn keeps the whole batch available.
  assert.deepEqual(queue.prepare(agent, structuredClone(second)).params.prompt, expected);
});

test('a new message sends the queue and accepting the turn clears it', () => {
  const queue = createPendingPromptQueue(isDeepStrictEqual);
  const agent = {};
  const attachment = { type: 'resource_link', name: 'notes', uri: 'file:///example/notes.txt' };
  const first = message('chat', text('First'), attachment);
  const next = message('chat', text('Next'));
  let turnStarts = 0;

  queue.enqueue(agent, first);
  const pending = queue.prepare(agent, next, () => { turnStarts++; });
  assert.deepEqual(pending.params.prompt, [heading(1, 2), ...first.prompt, heading(2, 2), ...next.prompt]);
  pending.onTurnStarted();
  assert.equal(turnStarts, 1);
  assert.equal(queue.prepare(agent, next), undefined);
});

test('clearing one connection or session keeps the other queues', () => {
  const queue = createPendingPromptQueue(isDeepStrictEqual);
  const firstAgent = {};
  const secondAgent = {};
  const first = message('chat', text('On the first connection'));
  const second = message('other-chat', text('In the second session'));
  const third = message('chat', text('On the second connection'));

  queue.enqueue(firstAgent, first);
  queue.enqueue(firstAgent, second);
  queue.enqueue(secondAgent, third);
  queue.clear(firstAgent, first.sessionId);

  assert.equal(queue.prepare(firstAgent, first), undefined);
  assert.deepEqual(queue.prepare(firstAgent, second).params, second);
  const pending = queue.prepare(secondAgent, third);
  assert.deepEqual(pending.params, third);
  pending.clear();
  assert.equal(queue.prepare(secondAgent, third), undefined);
  assert.deepEqual(queue.prepare(firstAgent, second).params, second);
});
