import OpusScript from 'opusscript';
import { MediaStreamTrack, OPUS_CLOCK_RATE, OpusPacketizer, RTCPeerConnection, RtpMediaClock, uint16Gt, useOPUS } from 'werift';
import { JitterBufferBase } from 'werift/nonstandard';

const rate = 24_000;
const frameMs = 20;
const frameSamples = rate * frameMs / 1000;
const packetBytes = frameSamples * 2; // Mono PCM16LE, not the 48 kHz RTP clock.
const silence = Buffer.alloc(packetBytes);

export function microphone() {
  const ring = new Int16Array(rate); // One second hard limit; never overwrite unread speech.
  const frame = Buffer.allocUnsafe(packetBytes);
  let head = 0, queued = 0;
  return {
    push(buf) {
      if (!Buffer.isBuffer(buf) || buf.length % 2 || buf.length < packetBytes || buf.length > 5 * packetBytes) return false;
      const count = buf.length / 2;
      if (queued + count > ring.length) return false;
      for (let i = 0; i < count; i++) ring[(head + queued + i) % ring.length] = buf.readInt16LE(2 * i);
      queued += count;
      return true;
    },
    read() {
      if (!queued) return silence;
      // Android drains post-wake speech at 20 ms per 17 ms. Above 100 ms
      // of jitter allowance, catch up gradually, at most 1.2x, without bursts.
      const extra = Math.min(frameSamples / 5, Math.max(0, Math.floor((queued - rate / 10) / 10)));
      const count = Math.min(queued, frameSamples + extra);
      if (extra) {
        for (let i = 0; i < frameSamples; i++) {
          const pos = (i + 0.5) * count / frameSamples - 0.5;
          const j = Math.floor(pos);
          const a = ring[(head + j) % ring.length], b = ring[(head + j + 1) % ring.length];
          frame.writeInt16LE(Math.round(a + (b - a) * (pos - j)), 2 * i);
        }
      } else {
        for (let i = 0; i < count; i++) frame.writeInt16LE(ring[(head + i) % ring.length], 2 * i);
        if (count < frameSamples) frame.fill(0, count * 2);
      }
      head = (head + count) % ring.length;
      queued -= count;
      return frame;
    },
  };
}

export function playback(onAudio, onPlaybackReady) {
  let partial, offset = 0, tail = 0, epoch = 0;
  let held = false, awaitingTurn = false, quiet = 0;
  let userId, assistantId, assistantOpen = false, boundary = false;
  let inputMs = -1, cutoffMs = -1;

  function flush() {
    epoch++;
    partial = undefined;
    offset = tail = quiet = 0;
    // PCM may already belong to a turn whose creation hasn't reached us.
    // Keep IDs and the time floor for deduplication, not pre-cut permission.
    boundary = false;
    held = awaitingTurn = true;
  }

  function resume(fresh) {
    if (!awaitingTurn) return;
    held = false;
    awaitingTurn = !fresh;
    onPlaybackReady?.(fresh);
  }

  // RTP has no turn ID. A turn.done can precede the last decoded samples, and
  // the next turn.created can arrive *after* the first syllables. Observe only
  // boundary metadata on the ordered channel; never send or retain transcripts.
  function message({ data }) {
    if (typeof data !== 'string' || data.length > 65536) return;
    let event;
    try { event = JSON.parse(data); } catch { return; }
    const { type, turn, item, start_ms, end_ms } = event ?? {};
    if (type === 'input_transcript.added' || type === 'output_transcript.added') {
      if (typeof item?.text !== 'string' || !item.text.trim() ||
          !Number.isFinite(start_ms) || !Number.isFinite(end_ms) || end_ms <= start_ms || start_ms < cutoffMs) return;
      if (type === 'input_transcript.added') {
        // Remember input even when an earlier boundary already armed playback.
        // Its replay after a cut is not a new utterance.
        if (start_ms <= inputMs) return;
        inputMs = start_ms;
        // Even if turn.done armed playback, older output still belongs before this input.
        if (!assistantOpen) {
          boundary = true;
          cutoffMs = start_ms;
        }
      } else {
        cutoffMs = end_ms;
        const fresh = boundary;
        boundary = false;
        if (fresh) resume(true);
      }
      return;
    }
    if (typeof turn?.id !== 'string' || !turn.id || turn.id.length > 256) return;
    if (turn.role === 'user' && type === 'turn.created') {
      if (turn.id === userId) return;
      if (turn.start_ms !== undefined) {
        if (!Number.isFinite(turn.start_ms) || turn.start_ms < cutoffMs) return;
        inputMs = Math.max(inputMs, turn.start_ms);
        cutoffMs = turn.start_ms;
      }
      userId = turn.id;
      boundary = true;
    } else if (turn.role === 'assistant' && type === 'turn.done') {
      if (assistantOpen ? assistantId !== turn.id : assistantId === turn.id) return;
      if (Number.isFinite(turn.end_ms)) cutoffMs = Math.max(cutoffMs, turn.end_ms);
      assistantId = turn.id;
      assistantOpen = false;
      boundary = true;
    } else if (turn.role === 'assistant' && type === 'turn.created' && turn.id !== assistantId) {
      assistantId = turn.id;
      assistantOpen = true;
      // An older creation must not consume a newer user's boundary.
      if (boundary && (turn.start_ms === undefined || (Number.isFinite(turn.start_ms) && turn.start_ms >= cutoffMs))) {
        boundary = false;
        resume(true);
      }
    }
  }

  function receive(pcm) {
    const current = epoch;
    let pos = 0;
    while (held && pos < pcm.length) {
      // Count decoded quiet, never wall time: a stalled peer is not silent.
      const value = pcm.readInt16LE(pos);
      pos += 2;
      if (Math.abs(value) > 16) quiet = 0;
      else if (++quiet >= (assistantOpen ? 2 * rate : 8 * frameSamples)) {
        resume(false);
        if (current !== epoch) return;
      }
    }
    while (pos < pcm.length) {
      // Pass ordinary 20 ms decodes straight through. Opus can also deliver
      // shorter or longer packets, and the quiet cutover can split a frame.
      let packet;
      if (!offset && pcm.length - pos >= packetBytes) {
        packet = pcm.length === packetBytes ? pcm : pcm.subarray(pos, pos + packetBytes);
        pos += packetBytes;
      } else {
        partial ??= Buffer.allocUnsafe(packetBytes);
        const count = pcm.copy(partial, offset, pos, pos + packetBytes - offset);
        offset += count;
        pos += count;
        if (offset < packetBytes) return;
        packet = partial;
        partial = undefined;
        offset = 0;
      }
      // Pass the first nonzero packet intact and 60 ms of trailing silence.
      if (!packet.equals(silence)) tail = 4;
      if (!tail) continue;
      tail--;
      onAudio(packet);
      if (current !== epoch) return; // The consumer may flush or close synchronously.
    }
  }
  return { receive, flush, message };
}

export function createMedia({ onConnected, onAudio, onPlaybackReady, onFailure, loopback = false }) {
  // RFC 7587 signals opus/48000/2 even when the actual audio is mono.
  const opus = useOPUS({ mimeType: 'audio/opus', payloadType: 111 });
  const pc = new RTCPeerConnection({
    codecs: { audio: [opus], video: [] },
    bundlePolicy: 'max-bundle',
    iceServers: [],
    iceUseDefaultStunServer: false,
    iceUseTcp: false,
    iceTcpPassive: false,
    iceGatheringCompletion: 'blocking', // One complete offer; no trickle signaling.
    ...(loopback && { iceInterfaceAddresses: { udp4: '127.0.0.1' } }),
  });
  const mic = microphone();
  const output = playback(onAudio, onPlaybackReady);
  const clock = new RtpMediaClock({ clockRate: OPUS_CLOCK_RATE, frameDurationMs: frameMs });
  let codec, local, sender, packetizer, remote, subscription, channel;
  let jitter, newest, gapTimer, connecting, disconnected, closing;
  let ready = false, closed = false, sending = false;

  function flush() {
    clearTimeout(gapTimer);
    gapTimer = jitter = undefined;
    output.flush();
  }

  function close() {
    if (closed) return closing;
    closed = true;
    clearTimeout(connecting);
    clearTimeout(disconnected);
    clock.stop();
    flush();
    pc.onconnectionstatechange = pc.oniceconnectionstatechange = pc.ontrack = null;
    subscription?.unSubscribe();
    if (remote) remote.onended = null;
    if (channel) channel.onerror = channel.onclose = channel.onmessage = null;
    local?.stop();
    codec?.delete();
    // Peer close owns the negotiated receiver, SCTP channel and ICE sockets.
    // Existing callers close synchronously; observe teardown errors even if
    // nobody awaits the returned promise.
    closing = pc.close().catch(reportFailure);
    return closing;
  }

  function reportFailure() {
    const notify = onFailure;
    onFailure = undefined;
    notify?.();
  }

  function fail() {
    if (closed) return;
    close();
    reportFailure();
  }

  async function send({ timestamp, skippedFrames }) {
    if (closed || sending) return;
    sending = true;
    try {
      if (skippedFrames) packetizer.startTalkspurt();
      const payload = codec.encode(mic.read(), frameSamples);
      const [packet] = packetizer.packetize(payload, timestamp);
      await sender.sendRtp(packet); // The negotiated sender owns RTCP and SRTP.
    } catch { fail(); }
    finally { sending = false; }
  }

  function play(batch) {
    const current = jitter;
    try {
      for (const { rtp } of batch) {
        if (current !== jitter || closed) return;
        if (rtp?.payload.length) output.receive(codec.decode(rtp.payload));
      }
    } catch { fail(); }
  }

  function receive(rtp) {
    if (!ready || closed || rtp.payload.length > OpusScript.MAX_PACKET_SIZE) return;
    const seq = rtp.header.sequenceNumber;
    if (newest === undefined || uint16Gt(seq, newest)) newest = seq;
    else if (!jitter) return; // A late packet from before a flush or gap drain.
    jitter ??= new JitterBufferBase(OPUS_CLOCK_RATE, { latency: 60, bufferSize: 6 });
    const batch = jitter.processInput({ rtp });
    // RTP time stops during DTX. Don't leave the last syllable waiting for
    // the next turn if the packet immediately before it was lost.
    if (!batch.length || gapTimer) {
      if (jitter.toJSON().rtpBufferLength) {
        gapTimer ??= setTimeout(() => {
          gapTimer = undefined;
          play(jitter.processInput({ eol: true }));
          jitter = undefined;
        }, 60);
      } else {
        clearTimeout(gapTimer);
        gapTimer = undefined;
      }
    }
    play(batch);
  }

  function stateChanged() {
    if (closed) return;
    const state = pc.connectionState, ice = pc.iceConnectionState;
    if (state === 'failed' || state === 'closed' || ice === 'failed' || ice === 'closed' || remote?.readyState === 'ended') return fail();
    if (state === 'disconnected' || ice === 'disconnected') {
      disconnected ??= setTimeout(fail, 5000);
      return;
    }
    if (state !== 'connected' || (ice !== 'connected' && ice !== 'completed')) return;
    clearTimeout(disconnected);
    disconnected = undefined;
    if (ready || !remote) return;
    clearTimeout(connecting);
    ready = true;
    clock.start(send);
    onConnected();
  }

  try {
    codec = new OpusScript(rate, 1, OpusScript.Application.VOIP);
    local = new MediaStreamTrack({ kind: 'audio' });
    sender = pc.addTrack(local);
    // Fresh random sequence and timestamp origins come from the packetizer
    // and clock. Only the sender chooses the SSRC advertised in the offer.
    packetizer = new OpusPacketizer({ payloadType: opus.payloadType, ssrc: sender.ssrc });
    channel = pc.createDataChannel('oai-events');
    channel.onerror = channel.onclose = fail;
    channel.onmessage = event => { if (!closed) output.message(event); };
    pc.onconnectionstatechange = pc.oniceconnectionstatechange = stateChanged;
    pc.ontrack = ({ track }) => {
      if (closed || remote || track.kind !== 'audio') return;
      remote = track;
      remote.onended = fail;
      subscription = remote.onReceiveRtp.subscribe(receive);
      stateChanged();
    };
  } catch {
    close();
    throw new Error('WebRTC setup failed');
  }

  return {
    async offer() {
      const deadline = setTimeout(fail, 1600);
      try {
        await pc.setLocalDescription(await pc.createOffer());
        if (closed) throw new Error('WebRTC closed');
        return pc.localDescription.sdp;
      } catch {
        fail();
        throw new Error('WebRTC offer failed');
      } finally { clearTimeout(deadline); }
    },
    async answer(sdp) {
      try {
        if (closed) throw new Error('WebRTC closed');
        connecting = setTimeout(fail, 15000);
        await pc.setRemoteDescription({ type: 'answer', sdp });
        if (closed || pc.getTransceivers()[0]?.currentDirection !== 'sendrecv') throw new Error('WebRTC audio unavailable');
      } catch {
        fail();
        throw new Error('WebRTC answer failed');
      }
    },
    push: buf => ready && !closed && mic.push(buf),
    flush,
    close,
  };
}
