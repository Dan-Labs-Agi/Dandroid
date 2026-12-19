import assert from 'node:assert/strict';
import { on, once } from 'node:events';
import { test } from 'node:test';
import WebSocket, { WebSocketServer } from 'ws';
import { startGateway } from './gateway.mjs';

const token = 'synthetic_pairing_token_for_local_test_only';
const key = 'synthetic-project-key';
const env = { OPENAI_API_KEY: key, DANDROID_VOICE_TOKEN: token };
const headers = { Authorization: `Bearer ${token}`, 'X-Phone': 'private' };
const realtime = 'gpt-realtime-2.1';
const original = 'gpt-realtime';
const live = 'gpt-live-1.2';
const pcm = rate => ({ type: 'audio/pcm', rate });

function peer(socket) {
  const stream = on(socket, 'message', { close: ['close'] });
  return {
    closed: once(socket, 'close'),
    close: () => socket.close(),
    terminate: () => socket.terminate(),
    send: value => socket.send(Buffer.isBuffer(value) ? value : JSON.stringify(value)),
    async read() {
      const { value, done } = await stream.next();
      assert.equal(done, false, 'socket closed before the expected message');
      const [raw, binary] = value;
      return binary ? raw : JSON.parse(raw);
    },
  };
}

function clients(gateway) {
  const base = `ws://127.0.0.1:${gateway.server.address().port}`;
  return {
    dial: () => new WebSocket(`${base}/voice`, { headers }),
    async reject(status, path = '/voice', auth = headers) {
      const socket = new WebSocket(base + path, { headers: auth });
      await assert.rejects(once(socket, 'open'), { message: `Unexpected server response: ${status}` });
    },
  };
}

async function fixture(t, model, verifyClient) {
  const origin = new WebSocketServer({ host: '127.0.0.1', port: 0, verifyClient });
  await once(origin, 'listening');
  const calls = [];
  const gateway = startGateway({
    env: { ...env, DANDROID_VOICE_MODEL: model }, port: 0,
    connect(url, options) {
      calls.push(url);
      const { pathname, search } = new URL(url);
      // Always dial our ephemeral loopback fixture, never the production URL.
      return new WebSocket(`ws://127.0.0.1:${origin.address().port}${pathname}${search}`, options);
    },
  });
  await once(gateway.server, 'listening');
  const { dial, reject } = clients(gateway);
  t.after(async () => {
    const closed = Promise.all([once(gateway.server, 'close'), once(origin, 'close')]);
    gateway.close();
    for (const socket of origin.clients) socket.terminate();
    origin.close();
    await closed;
  });
  return {
    calls, model, dial, reject,
    async connect() {
      const accepted = once(origin, 'connection');
      const phone = peer(dial());
      const [socket, request] = await accepted;
      const upstream = peer(socket);
      assert.equal(request.headers.authorization, `Bearer ${key}`);
      assert.equal(request.headers['x-phone'], undefined);
      assert.equal(request.url, model === live ? '/v1/live/sessions' : `/v1/realtime?model=${model}`);
      return { phone, upstream };
    },
  };
}

async function liveSession(rig) {
  const { phone, upstream } = await rig.connect();
  const start = await upstream.read();
  assert.equal(start.type, 'session.start');
  assert.equal(start.session.model, live);
  assert.deepEqual(start.session.audio.format, pcm(16000));
  assert.deepEqual(start.session.delegation, { type: 'client' });
  upstream.send({ type: 'session.started', session: start.session });
  assert.deepEqual(await phone.read(), { type: 'ready', model: live, rate: 16000 });
  return { phone, upstream };
}

async function realtimeSession(rig) {
  const { phone, upstream } = await rig.connect();
  upstream.send({ type: 'session.created', session: { type: 'realtime' } });
  const update = await upstream.read();
  assert.equal(update.type, 'session.update');
  assert.deepEqual(update.session.audio.input.format, pcm(24000));
  assert.deepEqual(update.session.audio.output.format, pcm(24000));
  assert.deepEqual(update.session.audio.input.turn_detection, { type: 'server_vad', interrupt_response: true, create_response: true });
  assert.deepEqual(update.session.tools.map(tool => tool.name), ['propose_phone_task']);
  upstream.send({ type: 'session.updated', session: update.session });
  assert.deepEqual(await phone.read(), { type: 'ready', model: rig.model, rate: 24000 });
  return { phone, upstream };
}

test('all modes validate pairing and reject unknown models before listening', () => {
  for (const model of [undefined, 'chatgpt-realtime', live, realtime, original]) {
    for (const code of [undefined, `sk-${token}`, 'x'.repeat(31), 'x'.repeat(129), token + '+']) {
      const config = { ...env, DANDROID_VOICE_MODEL: model, DANDROID_VOICE_TOKEN: code };
      assert.throws(() => startGateway({ env: config, port: 0 }), /DANDROID_VOICE_TOKEN/);
    }
  }
  for (const model of ['', 'wss://other.invalid/']) {
    assert.throws(() => startGateway({ env: { ...env, DANDROID_VOICE_MODEL: model }, port: 0 }), /DANDROID_VOICE_MODEL/);
  }
});

test('each paid model requires its own valid key distinct from the pairing code', () => {
  for (const model of [live, realtime, original]) {
    for (const value of [undefined, 'invalid\r\nheader', token]) {
      const config = { ...env, DANDROID_VOICE_MODEL: model, OPENAI_API_KEY: value };
      assert.throws(() => startGateway({ env: config, port: 0 }), value === token ? /DANDROID_VOICE_TOKEN/ : /OPENAI_API_KEY/);
    }
  }
});

test('default ChatGPT admits only a paired phone and holds the lease through account cleanup', async t => {
  const config = { DANDROID_VOICE_TOKEN: token };
  const sessions = [];
  const connect = t.mock.fn(() => { throw new Error('unexpected API connection'); });
  const gateway = startGateway({
    env: config, port: 0, connect,
    startChatGPT(phone, options) {
      sessions.push(options);
      return () => phone.close(1000);
    },
  });
  t.after(() => gateway.close());
  await once(gateway.server, 'listening');
  const { dial, reject } = clients(gateway);
  await reject(401, '/voice', {});
  await reject(401, '/voice', { Authorization: `Bearer ${token.toUpperCase()}` });
  await reject(404, '/voice?token=invalid');
  assert.equal(sessions.length, 0);
  const first = dial();
  await once(first, 'open');
  await reject(409);
  assert.equal(sessions.length, 1);
  assert.equal(sessions[0].env, config);
  first.close();
  await once(first, 'close');
  await reject(409);
  sessions[0].release();
  const next = dial();
  await once(next, 'open');
  assert.equal(sessions.length, 2);
  assert.equal(connect.mock.callCount(), 0);
  const closed = once(next, 'close');
  gateway.close();
  assert.equal((await closed)[0], 1000);
});

for (const model of [undefined, 'chatgpt-realtime']) test(`${model ?? 'default'}: account failure never reads or falls back to an ambient API key`, async t => {
  const readKey = t.mock.fn(() => key);
  const connect = t.mock.fn(() => { throw new Error(key); });
  const startChatGPT = t.mock.fn(() => { throw new Error(token); });
  const gateway = startGateway({
    env: { DANDROID_VOICE_TOKEN: token, DANDROID_VOICE_MODEL: model, get OPENAI_API_KEY() { return readKey(); } },
    port: 0, connect, startChatGPT,
  });
  t.after(() => gateway.close());
  await once(gateway.server, 'listening');
  const phone = peer(clients(gateway).dial());
  assert.deepEqual(await phone.read(), { type: 'error', code: 'chatgpt_unavailable' });
  assert.equal((await phone.closed)[0], 1011);
  assert.equal(startChatGPT.mock.callCount(), 1);
  assert.equal(readKey.mock.callCount(), 0);
  assert.equal(connect.mock.callCount(), 0);
});

test('bad auth, wrong path and query never open a paid connection', async t => {
  const rig = await fixture(t, live);
  await rig.reject(401, '/voice', {});
  await rig.reject(401, '/voice', { Authorization: `Bearer ${token.toUpperCase()}` });
  await rig.reject(404, '/voice?url=wss://other.invalid');
  await rig.reject(404, '/v1/live/sessions');
  assert.deepEqual(rig.calls, []);
});

test('Live: 16 kHz duplex PCM, exclusive lease through final usage, then reconnect', async t => {
  const rig = await fixture(t, live);
  const { phone, upstream } = await liveSession(rig);
  await rig.reject(409);
  const mic = Buffer.alloc(640, '3412', 'hex');
  const reply = Buffer.alloc(70000, '1234', 'hex');
  phone.send({ type: 'backlog', ms: 20 });
  phone.send(mic);
  upstream.send({ type: 'session.output_audio.delta', delta: reply.toString('base64') });
  assert.deepEqual(await upstream.read(), { type: 'session.input_audio.append', audio: mic.toString('base64') });
  const first = await phone.read();
  assert.ok(first.length <= 65536);
  assert.deepEqual(Buffer.concat([first, await phone.read()]), reply);
  phone.close();
  assert.deepEqual(await upstream.read(), { type: 'session.close' });
  await rig.reject(409);
  assert.deepEqual(rig.calls, ['wss://api.openai.com/v1/live/sessions']);
  upstream.send({ type: 'session.closed' });
  await upstream.closed;
  const next = await liveSession(rig);
  next.upstream.close();
  assert.deepEqual(await next.phone.read(), { type: 'error', code: 'upstream_closed' });
  await next.phone.closed;
});

test('Live: input activity is private; only a fresh delegated request becomes a proposal', async t => {
  const { phone, upstream } = await liveSession(await fixture(t, live));
  const fragment = (delta, start_ms) => upstream.send({ type: 'session.input_transcript.delta', start_ms, end_ms: start_ms + 100, delta });
  const delegate = (id, offset_ms) => upstream.send({ type: 'session.delegation.created', delegation: { id, target: 'client' }, offset_ms });
  fragment('Private conversation', 0);
  assert.deepEqual(await phone.read(), { type: 'speech', active: true });
  delegate('stale', 5000);
  assert.match((await upstream.read()).content, /No task proposed/);
  upstream.send({ type: 'session.output_transcript.delta', delta: 'Never a task' });
  fragment('Set a timer', 5500);
  fragment(' for three minutes', 5600);
  delegate('request', 5800);
  for (let i = 0; i < 2; i++) assert.deepEqual(await phone.read(), { type: 'speech', active: true });
  assert.deepEqual(await phone.read(), { type: 'task', text: 'Set a timer for three minutes' });
  const answer = await upstream.read();
  assert.equal(answer.type, 'session.commentary.append');
  assert.equal(answer.delegation_id, 'request');
  assert.match(answer.content, /Nothing was executed.*review.*phone/);
  delegate('again', 5900);
  assert.match((await upstream.read()).content, /No task proposed/);
  delegate('request', 6000);
  assert.deepEqual(await phone.read(), { type: 'error', code: 'upstream_protocol' });
});

test('Live: phone interrupt flushes playback and suppresses the old turn until fresh speech', async t => {
  const { phone, upstream } = await liveSession(await fixture(t, live));
  const fragment = (delta, start_ms) => upstream.send({ type: 'session.input_transcript.delta', start_ms, end_ms: start_ms + 100, delta });
  const audio = value => upstream.send({ type: 'session.output_audio.delta', delta: Buffer.alloc(640, value).toString('base64') });
  fragment('Old request', 0);
  audio(1);
  assert.deepEqual(await phone.read(), { type: 'speech', active: true });
  assert.deepEqual(await phone.read(), Buffer.alloc(640, 1));
  phone.send({ type: 'interrupt' });
  assert.deepEqual(await phone.read(), { type: 'interrupt', ack: true });
  fragment(' ', 100);
  audio(2);
  upstream.send({ type: 'session.delegation.created', delegation: { id: 'old', target: 'client' }, offset_ms: 200 });
  assert.match((await upstream.read()).content, /No task proposed/);
  fragment('Next request', 200);
  audio(3);
  assert.deepEqual(await phone.read(), { type: 'speech', active: true });
  assert.deepEqual(await phone.read(), Buffer.alloc(640, 3));
});

test('Realtime: explicit phone interrupt cancels and truncates active playback before server VAD', async t => {
  // The relay samples the same clock at connection time for its burst allowance.
  t.mock.method(performance, 'now', () => 1000);
  const rig = await fixture(t, original);
  const { phone, upstream } = await realtimeSession(rig);
  assert.deepEqual(rig.calls, ['wss://api.openai.com/v1/realtime?model=gpt-realtime']);
  const pcm = Buffer.alloc(960, 1);
  const audio = { type: 'response.output_audio.delta', item_id: 'a', content_index: 0, response_id: 'old', delta: pcm.toString('base64') };
  upstream.send({ type: 'response.created', response: { id: 'old' } });
  upstream.send(audio);
  assert.deepEqual(await phone.read(), pcm);
  phone.send({ type: 'interrupt' });
  assert.deepEqual(await phone.read(), { type: 'interrupt', ack: true });
  assert.deepEqual(await upstream.read(), { type: 'response.cancel', response_id: 'old' });
  assert.deepEqual(await upstream.read(), { type: 'conversation.item.truncate', item_id: 'a', content_index: 0, audio_end_ms: 0 });
  upstream.send({ type: 'error', error: { code: 'response_cancel_not_active' } });
  upstream.send(audio);
  upstream.send({ type: 'input_audio_buffer.speech_started' });
  upstream.send(audio);
  upstream.send({ type: 'input_audio_buffer.speech_stopped' });
  upstream.send({ type: 'response.created', response: { id: 'fresh' } });
  upstream.send({ ...audio, response_id: 'fresh', item_id: 'b' });
  assert.deepEqual(await phone.read(), { type: 'speech', active: true });
  assert.deepEqual(await phone.read(), { type: 'speech', active: false });
  assert.deepEqual(await phone.read(), pcm);
});

for (const manual of [false, true]) test(`Realtime: ${manual ? 'phone' : 'VAD'} barge-in before follow-up response.created`, async t => {
  const { phone, upstream } = await realtimeSession(await fixture(t, realtime));
  const call = { type: 'function_call', status: 'completed', name: 'propose_phone_task', call_id: 'call', arguments: '{"text":"Old request"}' };
  upstream.send({ type: 'response.done', response: { id: 'tool', status: 'completed', output: [call] } });
  assert.equal((await upstream.read()).type, 'conversation.item.create');
  assert.equal((await upstream.read()).type, 'response.create');
  if (manual) {
    phone.send({ type: 'interrupt' });
    assert.deepEqual(await phone.read(), { type: 'interrupt', ack: true });
  }
  upstream.send({ type: 'input_audio_buffer.speech_started' });
  assert.deepEqual(await phone.read(), { type: 'speech', active: true });
  if (!manual) {
    assert.deepEqual(await phone.read(), { type: 'interrupt' });
    // A crossed phone interruption still needs its own ordered acknowledgement.
    phone.send({ type: 'interrupt' });
    assert.deepEqual(await phone.read(), { type: 'interrupt', ack: true });
  }
  upstream.send({ type: 'input_audio_buffer.speech_stopped' });
  assert.deepEqual(await phone.read(), { type: 'speech', active: false });
  upstream.send({ type: 'response.created', response: { id: 'late' } });
  assert.deepEqual(await upstream.read(), { type: 'response.cancel', response_id: 'late' });
  const audio = { type: 'response.output_audio.delta', item_id: 'a', content_index: 0, response_id: 'late', delta: 'AAA=' };
  upstream.send(audio);
  upstream.send({ type: 'response.done', response: { id: 'late', status: 'completed', output: [call] } });
  upstream.send({ type: 'response.created', response: { id: 'fresh' } });
  upstream.send({ ...audio, response_id: 'fresh', item_id: 'b', delta: 'AQE=' });
  assert.deepEqual(await phone.read(), Buffer.from([1, 1]));
});

test('Realtime: outstanding tool follow-ups are bounded if the server never sends response.created', async t => {
  const { phone, upstream } = await realtimeSession(await fixture(t, realtime));
  for (let i = 0; i < 9; i++) {
    const call = { type: 'function_call', status: 'completed', name: 'propose_phone_task', call_id: `call-${i}`, arguments: '{}' };
    upstream.send({ type: 'response.done', response: { id: `tool-${i}`, status: 'completed', output: [call] } });
  }
  assert.deepEqual(await phone.read(), { type: 'error', code: 'overloaded' });
  await Promise.all([phone.closed, upstream.closed]);
});

test('Realtime: 24 kHz duplex, barge-in truncates unheard audio even after response.done', async t => {
  let now = 1000;
  t.mock.method(performance, 'now', () => now);
  const rig = await fixture(t, realtime);
  const { phone, upstream } = await realtimeSession(rig);
  assert.deepEqual(rig.calls, ['wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1']);
  const pcm = Buffer.alloc(4800, 'feff', 'hex');
  const audio = { type: 'response.output_audio.delta', item_id: 'reply', content_index: 2, response_id: 'resp', delta: pcm.toString('base64') };
  upstream.send({ type: 'response.created', response: { id: 'resp' } });
  upstream.send(audio);
  upstream.send({ type: 'response.done', response: { id: 'resp', status: 'completed', output: [] } });
  assert.deepEqual(await phone.read(), pcm);
  phone.send({ type: 'backlog', ms: 60 });
  phone.send(pcm);
  assert.deepEqual(await upstream.read(), { type: 'input_audio_buffer.append', audio: pcm.toString('base64') });
  now += 10;
  upstream.send({ type: 'input_audio_buffer.speech_started' });
  assert.deepEqual(await phone.read(), { type: 'speech', active: true });
  assert.deepEqual(await phone.read(), { type: 'interrupt' });
  assert.deepEqual(await upstream.read(), { type: 'conversation.item.truncate', item_id: 'reply', content_index: 2, audio_end_ms: 50 });
  upstream.send(audio);
  upstream.send({ type: 'input_audio_buffer.speech_stopped' });
  assert.deepEqual(await phone.read(), { type: 'speech', active: false });
  upstream.send({ ...audio, response_id: 'next', item_id: 'second' });
  assert.deepEqual(await phone.read(), pcm);
  phone.close();
  await upstream.closed;
});

test('Realtime: completed, user-initiated phone proposal only; no tool execution loop', async t => {
  const { phone, upstream } = await realtimeSession(await fixture(t, realtime));
  const text = 'Open my calendar';
  const call = { type: 'function_call', status: 'completed', name: 'propose_phone_task', arguments: JSON.stringify({ text }) };
  const request = id => upstream.send({ type: 'response.done', response: { id, status: 'completed', output: [{ ...call, call_id: id }] } });
  request('unsolicited');
  assert.match((await upstream.read()).item.output, /No task proposed/);
  assert.equal((await upstream.read()).type, 'response.create');
  upstream.send({ type: 'response.created', response: { id: 'follow-up' } });
  upstream.send({ type: 'response.done', response: { id: 'follow-up', status: 'completed', output: [] } });
  upstream.send({ type: 'input_audio_buffer.speech_started' });
  upstream.send({ type: 'input_audio_buffer.speech_stopped' });
  assert.deepEqual(await phone.read(), { type: 'speech', active: true });
  assert.deepEqual(await phone.read(), { type: 'speech', active: false });
  request('requested');
  assert.deepEqual(await phone.read(), { type: 'task', text });
  const result = await upstream.read();
  assert.equal(result.type, 'conversation.item.create');
  assert.equal(result.item.type, 'function_call_output');
  assert.equal(result.item.call_id, 'requested');
  assert.match(result.item.output, /Nothing was executed.*review.*phone/);
  assert.deepEqual(await upstream.read(), { type: 'response.create', response: { tool_choice: 'none' } });
});

for (const model of [live, realtime, original]) test(`${model}: no ready or audio before upstream configuration acceptance`, async t => {
  const { phone, upstream } = await (await fixture(t, model)).connect();
  if (model !== live) upstream.send({ type: 'session.created', session: {} });
  await upstream.read();
  phone.send(Buffer.alloc(model === live ? 640 : 960));
  assert.deepEqual(await phone.read(), { type: 'error', code: 'invalid_input' });
  await Promise.all([phone.closed, upstream.closed]);
});

test('synchronous upstream setup failure closes the authenticated socket without exposing details', async t => {
  const gateway = startGateway({
    env: { ...env, DANDROID_VOICE_MODEL: live }, port: 0,
    connect() { throw new Error(key); },
  });
  t.after(() => gateway.close());
  await once(gateway.server, 'listening');
  const phone = peer(clients(gateway).dial());
  assert.deepEqual(await phone.read(), { type: 'error', code: 'upstream_transport' });
  assert.equal((await phone.closed)[0], 1011);
});

for (const [code, verifyClient] of [
  ['upstream_transport', ({ req }) => { req.socket.destroy(); return false; }],
  ['upstream_error', () => false],
]) test(`API handshake: ${code} without retry or private details`, async t => {
  const rig = await fixture(t, live, verifyClient);
  const phone = peer(rig.dial());
  assert.deepEqual(await phone.read(), { type: 'error', code });
  assert.equal((await phone.closed)[0], 1011);
  assert.equal(rig.calls.length, 1);
});

test('abrupt API socket loss after setup reports transport failure without retry', async t => {
  const rig = await fixture(t, realtime);
  const { phone, upstream } = await realtimeSession(rig);
  upstream.terminate();
  assert.deepEqual(await phone.read(), { type: 'error', code: 'upstream_transport' });
  await Promise.all([phone.closed, upstream.closed]);
  assert.equal(rig.calls.length, 1);
});

test('upstream error is redacted, followed by close with no automatic retry', async t => {
  const rig = await fixture(t, live);
  const { phone, upstream } = await rig.connect();
  await upstream.read();
  upstream.send({ type: 'error', error: { message: key, code: token } });
  assert.deepEqual(await phone.read(), { type: 'error', code: 'upstream_error' });
  await Promise.all([phone.closed, upstream.closed]);
  assert.equal(rig.calls.length, 1);
});

test('invalid PCM, upstream commands and extra backlog fields fail closed', async t => {
  const rig = await fixture(t, live);
  for (const input of [Buffer.alloc(641), Buffer.alloc(3202), { type: 'session.start' }, { type: 'interrupt', ms: 0 }, { type: 'backlog', ms: 0, url: 'other' }]) {
    const { phone, upstream } = await liveSession(rig);
    phone.send(input);
    assert.deepEqual(await phone.read(), { type: 'error', code: 'invalid_input' });
    assert.deepEqual(await upstream.read(), { type: 'session.close' });
    upstream.send({ type: 'session.closed' });
    await Promise.all([phone.closed, upstream.closed]);
  }
});

test('disconnect cancels setup and bounds shutdown if Live never acknowledges session.close', { timeout: 4000 }, async t => {
  const rig = await fixture(t, live);
  const pending = await rig.connect();
  await pending.upstream.read();
  pending.phone.close();
  await pending.upstream.closed;
  const { phone, upstream } = await liveSession(rig);
  phone.close();
  assert.deepEqual(await upstream.read(), { type: 'session.close' });
  assert.equal((await upstream.closed)[0], 1006);
});
