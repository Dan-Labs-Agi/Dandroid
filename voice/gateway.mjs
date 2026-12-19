import { timingSafeEqual } from 'node:crypto';
import { createServer } from 'node:http';
import { fileURLToPath } from 'node:url';
import WebSocket, { WebSocketServer } from 'ws';
import { startChatGPT as startAccountSession } from './chatgpt.mjs';
import { conversation, LIVE, REALTIME, parseJson } from './session.mjs';

const endpoints = new Map([
  [LIVE, 'wss://api.openai.com/v1/live/sessions'],
  [REALTIME, 'wss://api.openai.com/v1/realtime?model=gpt-realtime-2.1'],
  ['gpt-realtime', 'wss://api.openai.com/v1/realtime?model=gpt-realtime'],
]);
const socketOptions = { perMessageDeflate: false, closeTimeout: 1000 };
const maxQueue = 256 * 1024;
const maxOutput = 64 * 1024;

function relay(phone, upstream, model, release) {
  let ending = false;
  let finalization;
  const deadline = setTimeout(() => finish('timeout'), 10000);
  const limit = setTimeout(() => finish('session_limit'), 15 * 60 * 1000);
  let pong = true;
  const heartbeat = setInterval(() => {
    if (!pong) return finish('timeout');
    if (upstream.readyState === WebSocket.OPEN) {
      pong = false;
      upstream.ping();
    }
  }, 10000);

  function send(socket, data) {
    if (ending || socket.readyState !== WebSocket.OPEN) return;
    if (socket.bufferedAmount + Buffer.byteLength(data) > maxQueue) return finish('overloaded');
    socket.send(data);
  }
  function notify(event) {
    if (!Buffer.isBuffer(event)) {
      if (event.type === 'ready') deadline.refresh();
      return send(phone, JSON.stringify(event));
    }
    if (event.length <= maxOutput) return send(phone, event);
    const parts = Math.ceil(event.length / maxOutput);
    const chunk = Math.ceil(event.length / (2 * parts)) * 2;
    for (let i = 0; i < event.length && !ending; i += chunk) {
      send(phone, event.subarray(i, i + chunk));
    }
  }
  const voice = conversation(model, event => send(upstream, JSON.stringify(event)), notify, finish);

  function finish(code, finalized = false) {
    if (ending) return;
    ending = true;
    clearTimeout(deadline);
    clearTimeout(limit);
    clearInterval(heartbeat);
    if (phone.readyState === WebSocket.OPEN) {
      if (code) phone.send(JSON.stringify({ type: 'error', code }));
      phone.close(!code ? 1000 : code === 'invalid_input' ? 1008 : 1011);
    }
    if (upstream.readyState === WebSocket.CONNECTING) upstream.terminate();
    else if (upstream.readyState === WebSocket.OPEN) {
      if (!finalized && voice.live && voice.ready) {
        upstream.send('{"type":"session.close"}');
        finalization = setTimeout(() => upstream.terminate(), 1500);
      } else upstream.close();
    }
  }

  // Keep the single-session lease through the paid socket's close handshake.
  function closed() {
    if (phone.readyState === WebSocket.CLOSED && upstream.readyState === WebSocket.CLOSED) release();
  }
  upstream.on('close', code => {
    clearTimeout(finalization);
    finish(code === 1006 ? 'upstream_transport' : 'upstream_closed');
    closed();
  });
  phone.on('close', () => { finish(); closed(); });
  phone.on('error', () => finish('invalid_input'));
  // A rejected HTTP upgrade is an explicit response; finish terminates the pending handshake.
  upstream.on('unexpected-response', () => finish('upstream_error'));
  upstream.on('error', () => finish('upstream_transport'));
  upstream.on('pong', () => { pong = true; });
  upstream.on('open', voice.open);
  upstream.on('message', (data, binary) => {
    const event = binary ? null : parseJson(data);
    if (event?.type === 'session.closed') {
      finish('upstream_closed', true);
      upstream.close();
    } else if (!ending) voice.receive(event);
  });

  // Continuous 20–100 ms microphone frames, allowing jitter and startup pre-roll.
  // Control messages consume a small part of the same bounded burst allowance.
  let credit = 3000;
  let last = performance.now();
  phone.on('message', (data, binary) => {
    if (ending) return;
    const now = performance.now();
    credit = Math.min(3000, credit + (now - last) * 1.25) - (binary ? data.length * 500 / voice.rate : 2);
    last = now;
    if (credit < 0) return finish('overloaded');
    if (binary) deadline.refresh();
    voice.input(data, binary);
  });
  return () => finish();
}

function reject(socket, status) {
  socket.end(`HTTP/1.1 ${status}\r\nConnection: close\r\nContent-Length: 0\r\n\r\n`);
}

export function startGateway({
  env = process.env, port = 8791,
  connect = (url, options) => new WebSocket(url, options),
  startChatGPT = startAccountSession,
} = {}) {
  const { DANDROID_VOICE_TOKEN: token, DANDROID_VOICE_MODEL: model = 'chatgpt-realtime' } = env;
  const account = model === 'chatgpt-realtime';
  if (!account && !endpoints.has(model)) throw new Error('Invalid DANDROID_VOICE_MODEL');
  const key = account ? undefined : env.OPENAI_API_KEY;
  if (!account && (typeof key !== 'string' || !/^[!-~]{1,512}$/.test(key))) {
    throw new Error('Missing or invalid OPENAI_API_KEY for the selected API voice model');
  }
  if (typeof token !== 'string' || token === key || token.startsWith('sk-') || !/^[A-Za-z0-9_-]{32,128}$/.test(token)) {
    throw new Error('Missing or invalid DANDROID_VOICE_TOKEN');
  }
  const bearer = Buffer.from(`Bearer ${token}`);
  const ws = new WebSocketServer({ ...socketOptions, noServer: true, maxPayload: 8192, clientTracking: false });
  const server = createServer({
    requestTimeout: 5000, headersTimeout: 5000, connectionsCheckingInterval: 1000, maxHeaderSize: 8192,
  }, (_, res) => res.writeHead(404, { Connection: 'close' }).end());
  server.maxConnections = 16;
  let stopSession;
  let stopping = false;
  server.on('upgrade', (request, socket, head) => {
    socket.on('error', () => socket.destroy());
    if (request.url !== '/voice') return reject(socket, '404 Not Found');
    const headers = request.headersDistinct.authorization;
    const supplied = Buffer.from(headers?.[0] ?? '');
    if (headers?.length !== 1 || supplied.length !== bearer.length || !timingSafeEqual(supplied, bearer)) {
      return reject(socket, '401 Unauthorized');
    }
    if (stopping || stopSession) return reject(socket, '409 Conflict');
    ws.handleUpgrade(request, socket, head, phone => {
      const release = () => { stopSession = undefined; };
      let upstream;
      try {
        if (account) {
          stopSession = startChatGPT(phone, { env, release });
          return;
        }
        upstream = connect(endpoints.get(model), {
          ...socketOptions, headers: { Authorization: `Bearer ${key}` },
          handshakeTimeout: 8000, maxPayload: 512 * 1024, followRedirects: false,
        });
      } catch {
        // No upstream was opened. Keep the lease until the phone has closed.
        stopSession = () => phone.close(1011);
        phone.on('error', () => phone.terminate());
        phone.once('close', release);
        phone.send(JSON.stringify({ type: 'error', code: account ? 'chatgpt_unavailable' : 'upstream_transport' }));
        return stopSession();
      }
      stopSession = relay(phone, upstream, model, release);
    });
  });
  server.listen(port, '127.0.0.1');
  return {
    server,
    close() {
      stopping = true;
      server.close();
      stopSession?.();
    },
  };
}

if (fileURLToPath(import.meta.url) === process.argv[1]) {
  const gateway = startGateway();
  gateway.server.on('listening', () => console.log('Voice gateway listening on ws://127.0.0.1:8791/voice'));
  process.once('SIGINT', gateway.close);
  process.once('SIGTERM', gateway.close);
}
