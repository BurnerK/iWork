import assert from 'node:assert/strict';
import test from 'node:test';
import { agentLoop } from '@earendil-works/pi-agent-core';
import { createAssistantMessageEventStream } from '@earendil-works/pi-ai';
import { obj, str } from '@earendil-works/pi-schema';

const model = {
  id: 'fixture', name: 'fixture', provider: 'openai', api: 'openai-responses',
  reasoning: false, input: ['text'], cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
  contextWindow: 8192, maxTokens: 2048,
};
const usage = { ...model.cost, totalTokens: 0, cost: { ...model.cost, total: 0 } };
const user = content => ({ role: 'user', content, timestamp: 1 });
const call = (id, name = 'echo', args = { label: id }) => ({ type: 'toolCall', id, name, arguments: args });
const batch = (...calls) => ({ content: calls, stopReason: 'toolUse' });
const answer = { content: [{ type: 'text', text: 'OK' }], stopReason: 'stop' };

async function run(steps, { execute, config, sequential = false } = {}) {
  const requests = [], executions = [], events = [];
  const echo = {
    name: 'echo', label: 'echo', description: 'Return the label', parameters: obj({ label: str() }),
    async execute(id, { label }) {
      executions.push(id);
      return { content: [{ type: 'text', text: label }], ...await execute?.(id) };
    },
  };
  const tools = [echo];
  if (sequential) tools.push({ ...echo, name: 'write', executionMode: 'sequential' });
  const stream = agentLoop([user('task')], { messages: [], tools }, {
    model, convertToLlm: messages => messages, ...config,
  }, undefined, (_, context) => {
    const step = steps[requests.length];
    requests.push(structuredClone(context.messages));
    const response = createAssistantMessageEventStream();
    const message = { role: 'assistant', api: model.api, provider: model.provider, model: model.id,
      usage, timestamp: 1, ...(step ?? { content: [], stopReason: 'error', errorMessage: 'Unexpected model call' }) };
    queueMicrotask(() => response.push({ type: step ? 'done' : 'error', reason: message.stopReason,
      ...(step ? { message } : { error: message }) }));
    return response;
  });
  for await (const event of stream) events.push(event.type);
  assert.equal(requests.length, steps.length);
  assert.equal(events.at(-1), 'agent_end');
  return { requests, executions, events };
}

const receipts = messages => messages.filter(m => m.role === 'toolResult').map(m => [m.toolCallId, m.isError]);

test('plain text has no tool execution', async () => {
  const { requests, executions } = await run([answer]);
  const [registry, ...messages] = requests[0];
  assert.equal(registry.role, 'system');
  assert.deepEqual(registry.toolsAdded.map(tool => tool.name), ['echo']);
  assert.deepEqual(messages, [user('task')]);
  assert.deepEqual(executions, []);
});

test('unknown, invalid, and throwing tools preserve successful siblings', async () => {
  const { requests, executions } = await run([
    batch(call('A', 'missing'), call('B', 'echo', {}), call('C'), call('D')), answer,
  ], { execute(id) { if (id === 'C') throw Error('tool failed'); } });
  assert.deepEqual(executions, ['C', 'D']);
  assert.deepEqual(receipts(requests[1]), [['A', true], ['B', true], ['C', true], ['D', false]]);
});

test('length skips both complete calls and allows a fresh call', async () => {
  const { requests, executions } = await run([
    { ...batch(call('A'), call('B')), stopReason: 'length' }, batch(call('retry')), answer,
  ]);
  assert.deepEqual(receipts(requests[1]), [['A', true], ['B', true]]);
  assert.deepEqual(executions, ['retry']);
});

test('parallel completion preserves request order', { timeout: 3000 }, async () => {
  const secondDone = Promise.withResolvers();
  const finished = [];
  const { requests } = await run([batch(call('A'), call('B')), answer], {
    async execute(id) {
      if (id === 'A') await secondDone.promise;
      finished.push(id);
      if (id === 'B') secondDone.resolve();
    },
  });
  assert.deepEqual(finished, ['B', 'A']);
  assert.deepEqual(receipts(requests[1]), [['A', false], ['B', false]]);
});

test('one sequential tool serializes the full batch', async () => {
  const order = [];
  await run([batch(call('A'), call('B'), call('C', 'write')), answer], {
    sequential: true, async execute(id) {
      order.push('start ' + id);
      await new Promise(resolve => setImmediate(resolve));
      order.push('end ' + id);
    },
  });
  assert.deepEqual(order, ['start A', 'end A', 'start B', 'end B', 'start C', 'end C']);
});

test('only a unanimous successful termination ends a batch directly', async () => {
  const first = batch(call('A'), call('B'));
  await run([first], { execute: () => ({ terminate: true }) });
  await run([first, answer], { execute: id => ({ terminate: id === 'A' }) });
  await run([first, answer], { execute(id) {
    if (id === 'A') throw Error('tool failed');
    return { terminate: true };
  } });
});

test('eleven tool rounds can continue to a final answer', async () => {
  const steps = Array.from({ length: 11 }, (_, i) => batch(call(String(i))));
  const { executions } = await run([...steps, answer]);
  assert.equal(executions.length, 11);
});

test('queued steering follows the batch and follow-up follows the answer', async () => {
  const steering = [], followUp = [];
  const { requests, executions } = await run([batch(call('A'), call('B')), answer, answer, answer, answer], {
    execute(id) {
      if (id === 'A') { steering.push(user('steer-1'), user('steer-2')); followUp.push(user('follow-1'), user('follow-2')); }
    },
    config: { getSteeringMessages: () => steering.splice(0, 1), getFollowUpMessages: () => followUp.splice(0, 1) },
  });
  assert.deepEqual(requests[1].slice(-3).map(m => m.toolCallId ?? m.content), ['A', 'B', 'steer-1']);
  assert.deepEqual(requests.map(messages => messages.at(-1).content), ['task', 'steer-1', 'steer-2', 'follow-1', 'follow-2']);
  assert.deepEqual(executions, ['A', 'B']);
});
