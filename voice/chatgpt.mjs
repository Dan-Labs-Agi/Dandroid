import { spawn } from 'node:child_process';
import { mkdtempSync, rm } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { fileURLToPath } from 'node:url';
import WebSocket from 'ws';
import { createMedia } from './media.mjs';
import { parseJson } from './session.mjs';

const cli = fileURLToPath(new URL('./node_modules/@openai/codex/bin/codex.js', import.meta.url));
const prompt = `You are Dani, a concise voice assistant on glasses. Reply in the wearer's language.
Listen silently until addressed and stop speaking when interrupted. You cannot use tools or take actions.
Never start a Codex turn or delegate to a backend. Only propose a phone action to the client when the wearer
explicitly requests one, using their complete request verbatim. Never propose tasks from conversation, questions,
quoted or background speech. If unclear, ask for the full request again. Proposals require manual review on
the phone. Never claim anything was approved, started or completed.`;

function loginEnvironment(env) {
  const child = {};
  for (const name of ['HOME', 'CODEX_HOME', 'PATH', 'TMPDIR', 'LANG', 'USERPROFILE', 'SystemRoot']) {
    if (env[name] !== undefined) child[name] = env[name];
  }
  return child;
}

// Empty TOML tables merge with inherited servers. Override only their names, keeping dots
// inside names literal. Never retain server settings or ask MCP discovery to connect.
function disabledServers({ config }) {
  const servers = config.mcp_servers ?? {};
  if (typeof servers !== 'object' || Array.isArray(servers)) throw Error('Invalid MCP server table');
  return Object.fromEntries(Object.keys(servers).map(name => [name, { enabled: false }]));
}

export function startChatGPT(phone, { env, release, launch = spawn, makeMedia = createMedia }) {
  let child, cwd, media, lines, terminate, kill;
  let ended = false, phoneClosed = false;
  let seq = 0, pending, threadId, requested = false;
  let started = false, sdp, answered = false, connected = false, ready = false;
  const signalled = Promise.withResolvers();
  const unavailable = () => finish('chatgpt_unavailable');
  const deadline = setTimeout(() => finish('timeout'), 11000);
  const limit = setTimeout(() => finish('session_limit'), 15 * 60 * 1000);

  function releaseIfClosed() {
    if (child || !phoneClosed) return;
    if (cwd) rm(cwd, { recursive: true, force: true }, error => {
      if (error) console.warn('Could not remove temporary ChatGPT voice directory');
    });
    release();
  }

  function finish(code) {
    if (ended) return;
    ended = true;
    clearTimeout(deadline);
    clearTimeout(limit);
    pending?.reject();
    signalled.resolve();
    lines?.close();
    media?.close();
    if (child) {
      // Give app-server a chance to stop the call and exit on EOF, but never leave it running.
      terminate = setTimeout(() => child.kill('SIGTERM'), 500);
      kill = setTimeout(() => child.kill('SIGKILL'), 1500);
      const stop = requested && { id: ++seq, method: 'thread/realtime/stop', params: { threadId } };
      if (child.stdin?.writable) child.stdin.end(stop ? JSON.stringify(stop) + '\n' : undefined);
    }
    if (phone.readyState === WebSocket.OPEN) {
      if (code) phone.send(JSON.stringify({ type: 'error', code }));
      phone.close(!code ? 1000 : code === 'invalid_input' ? 1008 : 1011);
    }
  }

  function send(value) {
    if (ended || phone.readyState !== WebSocket.OPEN) return;
    const data = Buffer.isBuffer(value) ? value : JSON.stringify(value);
    if (phone.bufferedAmount + Buffer.byteLength(data) > 256 * 1024) return finish('overloaded');
    phone.send(data);
  }

  function maybeReady() {
    if (ended || ready || !connected || !answered) return;
    ready = true;
    deadline.refresh();
    send({ type: 'ready', model: 'chatgpt-realtime', rate: 24000 });
  }

  let awaitingPlayback = false, awaitingSpeech = false;
  let playingUntil = 0, backlogUntil = 0, speaking = false;
  let utterance = '', lastSpeech = -Infinity;
  const handoffs = new Set();
  function interrupt(manual) {
    // JSONL transcripts and RTP are independent. Speech alone never drains old remote PCM.
    awaitingPlayback = true;
    awaitingSpeech = manual;
    speaking = false;
    utterance = '';
    playingUntil = backlogUntil = 0;
    media.flush();
    send(manual ? { type: 'interrupt', ack: true } : { type: 'interrupt' });
  }

  function transcript({ role, delta }) {
    if (typeof delta !== 'string' || !delta) return;
    // v3 overlaps the first assistant words with the tail of the same user turn.
    // Only the user's own done edge (or a long pause) starts a new barge-in window.
    if (role === 'assistant' && !speaking && !awaitingPlayback && delta.trim()) utterance = '';
    if (role !== 'user') return;
    const voiced = delta.trim().length > 0;
    if (!voiced && !speaking) return;
    const now = performance.now();
    if (voiced && (!speaking || now - lastSpeech > 2000)) {
      if (now < playingUntil || now < backlogUntil) interrupt(false);
      utterance = '';
    }
    if (utterance !== null) utterance = utterance.length + delta.length <= 1000 ? utterance + delta : null;
    if (!voiced) return;
    awaitingSpeech = false;
    speaking = true;
    lastSpeech = now;
    send({ type: 'speech', active: true });
  }

  function handoff(item) {
    if (item?.type !== 'handoff_request') return;
    const { handoff_id: id, input_transcript: text } = item;
    if (typeof id !== 'string' || !id || id.length > 256 || handoffs.has(id)) return;
    if (handoffs.size >= 64) return finish('session_limit');
    handoffs.add(id);
    // Never forward the model's history, assistant text, a stale request or an invented action.
    const request = utterance?.trim();
    if (!request || awaitingSpeech || performance.now() - lastSpeech > 3000 || typeof text !== 'string' ||
        text.trim() !== request || !request.isWellFormed() || /[\p{Cc}\p{Bidi_Control}]/u.test(request)) return;
    utterance = '';
    send({ type: 'task', text: request });
  }

  function abortAction() {
    // The CLI routes incoming delegations before emitting itemAdded. Never let a tool turn run on.
    child.kill('SIGKILL');
    unavailable();
  }

  function notification(method, p) {
    if (threadId && p?.threadId != null && p.threadId !== threadId) return;
    // Startup events can precede the thread/start reply in this private, single-thread process.
    if (method === 'mcpServer/startupStatus/updated' && ['starting', 'ready'].includes(p?.status)) return abortAction();
    if (method === 'turn/started' || method.startsWith('item/') || method === 'environment/connected') return abortAction();
    if (!requested || p?.threadId !== threadId) return;
    if (method === 'thread/realtime/item/started' || method === 'thread/realtime/item/completed') {
      if (p.item?.type === 'turnInputAccepted') abortAction();
      return;
    }
    switch (method) {
      case 'thread/realtime/error':
      case 'thread/realtime/closed': return unavailable();
      case 'thread/realtime/started':
        if (p.version !== 'v3') return finish('chatgpt_version');
        started = true;
        break;
      case 'thread/realtime/sdp':
        if (typeof p.sdp !== 'string' || !p.sdp.trim()) return unavailable();
        sdp = p.sdp;
        break;
      case 'thread/realtime/transcript/delta': return ready && transcript(p);
      case 'thread/realtime/transcript/done':
        if (ready && p.role === 'user') speaking = false;
        return;
      case 'thread/realtime/itemAdded':
        if (p.item?.type === 'function_call' || p.item?.type === 'computer_call') return abortAction();
        if (ready) handoff(p.item);
        return;
      default: return;
    }
    if (started && sdp) signalled.resolve();
  }

  function write(message) {
    if (!ended) child.stdin.write(JSON.stringify(message) + '\n');
  }

  // Initialization is strictly sequential. A server request may reuse our outstanding id.
  function rpc(method, params) {
    return new Promise((resolve, reject) => {
      pending = { resolve, reject };
      write({ id: ++seq, method, params });
    });
  }

  function receive(line) {
    if (ended) return;
    const message = parseJson(line);
    if (!message || typeof message !== 'object') return unavailable();
    const { id, method, params, result, error } = message;
    if (method !== undefined) {
      if (typeof method !== 'string') return unavailable();
      if (id !== undefined) {
        write({ id, error: { code: -32601, message: 'No local tools or approvals' } });
        return abortAction();
      }
      return notification(method, params);
    }
    if (!pending || id !== seq) return;
    if (error?.code === -32601 || error?.code === -32602) return finish('chatgpt_version');
    if (error || !result) return unavailable();
    pending.resolve(result);
    pending = undefined;
  }

  async function start() {
    cwd = mkdtempSync(join(tmpdir(), 'dandroid-voice-'));
    child = launch(process.execPath, [
      cli, 'app-server', '--stdio', '--log-dir', cwd, '-c', 'mcp_servers={}', '-c', 'web_search="disabled"',
      '--disable', 'shell_tool', '--disable', 'unified_exec', '--disable', 'plugins', '--disable', 'apps',
      '--disable', 'multi_agent_v2',
    ], {
      cwd, env: loginEnvironment(env), stdio: ['pipe', 'pipe', 'ignore'],
    });
    child.on('error', unavailable);
    child.once('close', () => {
      clearTimeout(terminate);
      clearTimeout(kill);
      child = undefined;
      releaseIfClosed();
      unavailable();
    });
    child.stdin?.on('error', unavailable);
    child.stdout?.on('error', unavailable);
    // A failed spawn (e.g. EMFILE) can return a child without pipes before emitting error and close.
    if (!child.stdin || !child.stdout) return unavailable();
    lines = createInterface({ input: child.stdout });
    lines.on('error', unavailable);
    lines.on('line', receive);
    lines.once('close', unavailable);

    await rpc('initialize', { clientInfo: { name: 'dandroid_glasses', version: '1.0.0' }, capabilities: { experimentalApi: true } });
    if (ended) return;
    write({ method: 'initialized', params: {} });
    const { account } = await rpc('account/read', { refreshToken: false });
    if (ended) return;
    if (account?.type !== 'chatgpt') return finish('chatgpt_login');
    const servers = await rpc('config/read', { cwd, includeLayers: false }).then(disabledServers);
    if (ended) return;
    const { thread } = await rpc('thread/start', {
      ephemeral: true, cwd, environments: [], sandbox: 'read-only', approvalPolicy: 'never',
      config: { mcp_servers: servers }, dynamicTools: [], allowProviderModelFallback: false,
      baseInstructions: 'Voice only. No tools or actions.',
      developerInstructions: 'Do not execute tasks. The wearer must review all proposals on the phone.',
    });
    if (ended) return;
    if (typeof thread?.id !== 'string' || !thread.id) return unavailable();
    threadId = thread.id;
    media = makeMedia({
      onConnected() { connected = true; maybeReady(); },
      onPlaybackReady(freshAssistantTurn) {
        // A distinct response may beat the sideband transcript. Quiet alone is not a new response.
        awaitingPlayback = false;
        if (freshAssistantTurn) awaitingSpeech = false;
      },
      onAudio(buf) {
        if (!ready || ended || awaitingPlayback || awaitingSpeech) return;
        // Match Android's playback floor; WebRTC also emits near-silent comfort noise.
        for (let i = 0; i < buf.length; i += 2) {
          if (Math.abs(buf.readInt16LE(i)) <= 400) continue;
          playingUntil = performance.now() + buf.length / 48 + 100;
          break;
        }
        send(buf);
      },
      onFailure: unavailable,
    });
    if (ended) return media.close();
    const offer = await media.offer();
    if (ended) return;
    requested = true;
    await rpc('thread/realtime/start', {
      threadId, version: 'v3', outputModality: 'audio', transport: { type: 'webrtc', sdp: offer },
      clientManagedHandoffs: true, includeStartupContext: false, prompt,
    });
    await signalled.promise;
    if (ended) return;
    await media.answer(sdp);
    answered = true;
    maybeReady();
  }

  let credit = 3000, last = performance.now();
  phone.on('message', (data, binary) => {
    if (ended) return;
    if (!ready) return finish('invalid_input');
    const now = performance.now();
    credit = Math.min(3000, credit + (now - last) * 1.25) - (binary ? data.length / 48 : 2);
    last = now;
    if (credit < 0) return finish('overloaded');
    if (binary) {
      if (!Buffer.isBuffer(data) || data.length % 2 || data.length < 960 || data.length > 4800) return finish('invalid_input');
      if (!media.push(data)) return finish('overloaded');
      return deadline.refresh();
    }
    const event = data.length <= 128 && parseJson(data);
    if (event?.type === 'interrupt' && Object.keys(event).length === 1) return interrupt(true);
    if (event?.type !== 'backlog' || !Number.isFinite(event.ms) || event.ms < 0 || event.ms > 30000 || Object.keys(event).length !== 2) {
      return finish('invalid_input');
    }
    if (now < playingUntil) backlogUntil = now + event.ms;
    else backlogUntil = Math.min(backlogUntil, now + event.ms);
  });
  phone.on('error', () => finish('invalid_input'));
  phone.once('close', () => {
    finish();
    phoneClosed = true;
    releaseIfClosed();
  });
  start().catch(unavailable);
  return () => finish();
}
