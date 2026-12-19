import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { statSync } from 'node:fs';
import { PassThrough } from 'node:stream';
import { test } from 'node:test';
import { setImmediate as tick } from 'node:timers/promises';
import { startChatGPT } from './chatgpt.mjs';

const threadId = 'ephemeral';
const ready = { type: 'ready', model: 'chatgpt-realtime', rate: 24000 };
const pulse = { type: 'speech', active: true };
const failure = code => ({ type: 'error', code });

// Both external boundaries are in-memory. Drive the real JSONL and phone handlers, including close races.
function session(t, { offer = async () => 'offer', answer = async () => {}, push = () => true, pipes = true } = {}) {
  const sent = [], requests = [], signals = [], frames = [], answers = [];
  let releases = 0, closes = 0, flushes = 0, hooks, launch;
  const phone = Object.assign(new EventEmitter(), {
    readyState: 1, bufferedAmount: 0,
    send(data) { sent.push(Buffer.isBuffer(data) ? data : JSON.parse(data)); },
    close(code) { this.readyState = 2; this.code = code; },
  });
  const child = Object.assign(new EventEmitter(), {
    stdin: pipes ? new PassThrough() : undefined, stdout: pipes ? new PassThrough() : undefined,
    kill(signal) { signals.push(signal); },
  });
  child.stdin?.setEncoding('utf8').on('data', line => requests.push(JSON.parse(line)));
  const env = { HOME: '/voice-home', CODEX_HOME: '/voice-login', PATH: '/usr/bin' };
  for (const name of ['OPENAI_API_KEY', 'CODEX_API_KEY', 'DANDROID_VOICE_TOKEN', 'NODE_OPTIONS', 'OPENAI_BASE_URL']) {
    Object.defineProperty(env, name, { enumerable: true, get() { throw Error('Unexpected private environment read'); } });
  }
  const stop = startChatGPT(phone, {
    env, release() { releases++; },
    launch(executable, args, options) {
      launch = { executable, args, ...options };
      return child;
    },
    makeMedia(callbacks) {
      hooks = callbacks;
      return {
        offer, answer(sdp) { answers.push(sdp); return answer(sdp); },
        push(frame) { frames.push(frame); return push(frame); },
        flush() { flushes++; }, close() { closes++; },
      };
    },
  });
  function disconnect() { phone.readyState = 3; phone.emit('close'); }
  t.after(() => { stop(); disconnect(); child.emit('close'); });
  const line = data => child.stdout.write(JSON.stringify(data) + '\n');
  const event = (name, params) => line({ method: `thread/realtime/${name}`, params: { threadId, ...params } });
  function request(method) {
    const message = requests.at(-1);
    assert.equal(message?.method, method);
    return message;
  }
  async function reply(method, result) {
    line({ id: request(method).id, result });
    await tick();
  }
  async function login(account = { type: 'chatgpt' }) {
    await reply('initialize', {});
    assert.equal(requests[1].method, 'initialized');
    assert.deepEqual(request('account/read').params, { refreshToken: false });
    await reply('account/read', { account });
    if (account?.type === 'chatgpt') {
      assert.deepEqual(request('config/read').params, { cwd: launch.cwd, includeLayers: false });
      await reply('config/read', { config: {
        mcp_servers: { 'one.local': { enabled: true, command: 'private' }, two: {} },
      } });
    }
  }
  async function negotiate() {
    await login();
    await reply('thread/start', { thread: { id: threadId } });
    return request('thread/realtime/start');
  }
  async function connect() {
    await negotiate();
    event('started', { version: 'v3' });
    event('sdp', { sdp: 'answer' });
    await reply('thread/realtime/start', {});
    hooks.onConnected();
    assert.deepEqual(sent.shift(), ready);
  }
  return {
    child, phone, launch, stop, sent, requests, signals, frames, answers, line, event, request, reply,
    login, negotiate, connect, disconnect,
    input(value) { phone.emit('message', Buffer.isBuffer(value) ? value : Buffer.from(JSON.stringify(value)), Buffer.isBuffer(value)); },
    get media() { return hooks; }, get releases() { return releases; },
    get closes() { return closes; }, get flushes() { return flushes; },
  };
}

test('requires a ChatGPT login before opening any thread or media and isolates the CLI environment', async t => {
  const s = session(t);
  assert.equal(s.launch.executable, process.execPath);
  assert.match(s.launch.args[0], /node_modules\/@openai\/codex\/bin\/codex\.js$/);
  assert.deepEqual(s.launch.args.slice(1, 3), ['app-server', '--stdio']);
  assert.deepEqual(s.launch.env, { HOME: '/voice-home', CODEX_HOME: '/voice-login', PATH: '/usr/bin' });
  assert.equal(statSync(s.launch.cwd).mode & 0o077, 0);
  await s.login({ type: 'apiKey' });
  assert.deepEqual(s.sent, [failure('chatgpt_login')]);
  assert.equal(s.phone.code, 1011);
  assert.equal(s.media, undefined);
  assert.equal(s.requests.some(x => x.method === 'thread/start'), false);
});

test('only v3 on the current thread, RPC success, applied answer and connected media unlock the phone', async t => {
  const applying = Promise.withResolvers();
  const s = session(t, { answer: () => applying.promise });
  const { params } = await s.negotiate();
  const thread = s.requests.find(x => x.method === 'thread/start').params;
  assert.equal(thread.cwd, s.launch.cwd);
  assert.equal(thread.ephemeral, true);
  assert.equal(thread.approvalPolicy, 'never');
  assert.equal(thread.sandbox, 'read-only');
  assert.deepEqual(thread.environments, []);
  assert.deepEqual(thread.dynamicTools, []);
  assert.deepEqual(thread.config, {
    mcp_servers: { 'one.local': { enabled: false }, two: { enabled: false } },
  });
  assert.equal(params.threadId, threadId);
  assert.equal(params.version, 'v3');
  assert.equal(params.clientManagedHandoffs, true);
  assert.equal(params.includeStartupContext, false);
  assert.deepEqual(params.transport, { type: 'webrtc', sdp: 'offer' });
  s.event('started', { threadId: 'other', version: 'v1' });
  s.event('error', { threadId: 'other', message: 'private' });
  s.event('sdp', { sdp: 'remote' });
  s.event('started', { version: 'v3' });
  await tick();
  assert.deepEqual(s.answers, []);
  await s.reply('thread/realtime/start', {});
  assert.deepEqual(s.answers, ['remote']);
  s.media.onConnected();
  s.media.onAudio(Buffer.alloc(960, 1));
  assert.deepEqual(s.sent, []);
  applying.resolve();
  await tick();
  s.media.onConnected();
  assert.deepEqual(s.sent, [ready]);
});

test('rejects downgraded transport without fallback or leaked upstream details', async t => {
  const s = session(t);
  await s.negotiate();
  s.event('started', { version: 'v1' });
  s.event('error', { message: 'private' });
  assert.deepEqual(s.sent, [failure('chatgpt_version')]);
  assert.equal(s.request('thread/realtime/stop').params.threadId, threadId);
  assert.deepEqual(s.answers, []);
});

test('a turn, MCP startup or tool request is denied and stops the private process immediately', async t => {
  for (const method of ['turn/started', 'mcpServer/startupStatus/updated', 'item/commandExecution/requestApproval']) {
    const s = session(t);
    const rpc = await s.negotiate();
    const message = { method, params: { threadId, status: 'ready' } };
    if (method.endsWith('requestApproval')) message.id = rpc.id;
    s.line(message);
    if (message.id) assert.equal(s.requests.find(x => x.error)?.error.code, -32601);
    assert.deepEqual(s.signals, ['SIGKILL']);
    assert.deepEqual(s.sent, [failure('chatgpt_unavailable')]);
    assert.deepEqual(s.answers, []);
  }
});

test('EMFILE without child pipes reports one failure and holds the lease until child close', t => {
  const s = session(t, { pipes: false });
  s.child.emit('error', Object.assign(Error('private launch details'), { code: 'EMFILE' }));
  assert.deepEqual(s.sent, [failure('chatgpt_unavailable')]);
  assert.equal(s.phone.code, 1011);
  s.disconnect();
  assert.equal(s.releases, 0);
  s.child.emit('close');
  assert.equal(s.releases, 1);
});

test('disconnect while offering cannot start realtime later or release the lease before child close', async t => {
  const offering = Promise.withResolvers();
  const s = session(t, { offer: () => offering.promise });
  await s.login();
  await s.reply('thread/start', { thread: { id: threadId } });
  s.disconnect();
  s.stop();
  assert.equal(s.releases, 0);
  offering.resolve('too late');
  await tick();
  assert.equal(s.requests.at(-1).method, 'thread/start');
  s.child.emit('close');
  assert.equal(s.closes, 1);
  assert.equal(s.releases, 1);
  assert.deepEqual(s.sent, []);
});

test('late answer rejection, EPIPE, media failure and close race produce no second error or ready', async t => {
  const applying = Promise.withResolvers();
  const s = session(t, { answer: () => applying.promise });
  await s.negotiate();
  await s.reply('thread/realtime/start', {});
  s.event('started', { version: 'v3' });
  s.event('sdp', { sdp: 'answer' });
  await tick();
  s.child.stdin.emit('error', Error('private details'));
  s.child.emit('close');
  applying.reject(Error('late failure'));
  s.media.onConnected();
  s.media.onFailure();
  await tick();
  assert.equal(s.releases, 0);
  s.disconnect();
  assert.equal(s.releases, 1);
  assert.equal(s.closes, 1);
  assert.deepEqual(s.sent, [failure('chatgpt_unavailable')]);
});

test('abandoned setup times out and escalates a stuck subprocess without giving up its lease', t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const s = session(t);
  t.mock.timers.tick(11000);
  assert.deepEqual(s.sent, [failure('timeout')]);
  s.disconnect();
  t.mock.timers.tick(1500);
  assert.deepEqual(s.signals, ['SIGTERM', 'SIGKILL']);
  assert.equal(s.releases, 0);
  s.child.emit('close');
  assert.equal(s.releases, 1);
});

test('admits only ready 20–100 ms whole PCM samples and propagates jitter buffer overflow', async t => {
  const early = session(t);
  early.input(Buffer.alloc(960));
  assert.deepEqual(early.sent, [failure('invalid_input')]);
  for (const size of [958, 961, 4802]) {
    const s = session(t);
    await s.connect();
    s.input(Buffer.alloc(size));
    assert.deepEqual(s.sent, [failure('invalid_input')]);
    assert.deepEqual(s.frames, []);
  }
  const s = session(t, { push: frame => frame.length !== 2400 });
  await s.connect();
  for (const size of [960, 4800, 2400]) s.input(Buffer.alloc(size));
  assert.deepEqual(s.frames.map(x => x.length), [960, 4800, 2400]);
  assert.deepEqual(s.sent, [failure('overloaded')]);
});

test('neither manual nor natural interruption replays delayed RTP when user transcripts beat the next response', async t => {
  const s = session(t);
  await s.connect();
  const pcm = Buffer.alloc(960, 3);
  s.media.onAudio(pcm);
  s.input({ type: 'interrupt' });
  s.input(Buffer.alloc(960));
  s.event('transcript/delta', { role: 'assistant', delta: 'not the wearer' });
  s.event('transcript/delta', { role: 'user', delta: '  ' });
  s.event('transcript/done', { role: 'user', text: 'old' });
  s.media.onAudio(pcm);
  assert.equal(s.frames.length, 1);
  assert.equal(s.flushes, 1);
  assert.deepEqual(s.sent, [pcm, { type: 'interrupt', ack: true }]);
  s.event('transcript/delta', { role: 'user', delta: 'hello' });
  s.event('transcript/done', { role: 'user', text: 'hello' });
  const stale = Buffer.alloc(960, 4);
  s.media.onAudio(stale);
  assert.equal(s.flushes, 1);
  assert.deepEqual(s.sent.slice(2), [pulse]);
  s.media.onPlaybackReady(true);
  s.media.onAudio(pcm);
  s.input({ type: 'backlog', ms: 0 });
  s.event('transcript/delta', { role: 'user', delta: 'stop' });
  s.media.onAudio(stale);
  s.input(Buffer.alloc(960, 2));
  s.event('transcript/delta', { role: 'assistant', delta: 'late output' });
  s.event('transcript/delta', { role: 'user', delta: ' please' });
  s.media.onAudio(stale);
  assert.equal(s.flushes, 2);
  assert.equal(s.frames.length, 2);
  assert.deepEqual(s.sent.slice(2), [pulse, pcm, { type: 'interrupt' }, pulse, pulse]);
  s.media.onPlaybackReady(true);
  s.media.onAudio(pcm);
  assert.equal(s.sent.at(-1), pcm);
});

test('decoder noise and overlapping words of the same user turn never cancel the new answer', async t => {
  const s = session(t);
  await s.connect();
  const noise = Buffer.alloc(960);
  noise.writeInt16LE(-1);
  const answer = Buffer.alloc(960);
  answer.writeInt16LE(-1200);
  s.media.onAudio(noise);
  s.input({ type: 'backlog', ms: 200 });
  s.event('transcript/delta', { role: 'user', delta: 'How far' });
  s.event('transcript/delta', { role: 'assistant', delta: 'About' });
  s.media.onAudio(answer);
  s.event('transcript/delta', { role: 'user', delta: ' away?' });
  s.event('transcript/done', { role: 'user', text: 'How far away?' });
  assert.equal(s.flushes, 0);
  assert.deepEqual(s.sent, [noise, pulse, answer, pulse]);
  s.event('transcript/delta', { role: 'user', delta: 'Wait' });
  assert.equal(s.flushes, 1);
  assert.deepEqual(s.sent.slice(-2), [{ type: 'interrupt' }, pulse]);
});

test('quiet after a button interrupt still needs speech, but a confirmed new turn may beat its transcript', async t => {
  const s = session(t);
  await s.connect();
  const pcm = Buffer.alloc(960, 5);
  const ack = { type: 'interrupt', ack: true };
  s.input({ type: 'interrupt' });
  s.media.onPlaybackReady(false);
  s.media.onAudio(pcm);
  assert.deepEqual(s.sent, [ack]);
  s.event('transcript/delta', { role: 'user', delta: 'Hello' });
  s.media.onAudio(pcm);
  s.input({ type: 'interrupt' });
  s.media.onAudio(pcm);
  s.media.onPlaybackReady(true);
  s.media.onAudio(pcm);
  assert.deepEqual(s.sent, [ack, pulse, pcm, ack, pcm]);
  assert.equal(s.flushes, 2);
});

test('the 256 KiB phone queue counts UTF-8 bytes for a proposed task', async t => {
  t.mock.method(performance, 'now', () => 1000);
  const task = { type: 'task', text: 'Rappelle-moi le thé' };
  for (const extra of [0, 1]) {
    const s = session(t);
    await s.connect();
    s.event('transcript/delta', { role: 'user', delta: task.text });
    s.phone.bufferedAmount = 256 * 1024 - Buffer.byteLength(JSON.stringify(task)) + extra;
    s.event('itemAdded', { item: { type: 'handoff_request', handoff_id: 'request', input_transcript: task.text } });
    assert.deepEqual(s.sent, [pulse, extra ? failure('overloaded') : task]);
  }
});

test('only a fresh matching handoff can propose a task once, never active history or assistant instructions', async t => {
  const s = session(t);
  await s.connect();
  const text = 'Text Alex that I am late';
  const handoff = (id, input) => s.event('itemAdded', { item: {
    type: 'handoff_request', handoff_id: id, item_id: id, input_transcript: input,
    active_transcript: [{ role: 'assistant', text: 'private' }],
  } });
  handoff('early', text);
  s.event('transcript/delta', { role: 'user', delta: text });
  s.event('transcript/done', { role: 'user', text });
  s.event('itemAdded', { item: { type: 'delegation', text } });
  handoff('early', text);
  handoff('changed', 'do something else');
  handoff('review', text);
  handoff('review', text);
  handoff('extra', text);
  s.event('transcript/delta', { role: 'user', delta: text });
  s.input({ type: 'interrupt' });
  handoff('interrupted', text);
  assert.deepEqual(s.sent, [pulse, { type: 'task', text }, pulse, { type: 'interrupt', ack: true }]);
  assert.equal(s.requests.at(-1).method, 'thread/realtime/start');
});
