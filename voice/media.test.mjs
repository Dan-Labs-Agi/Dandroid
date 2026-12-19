import assert from 'node:assert/strict';
import { test } from 'node:test';
import { microphone, playback } from './media.mjs';

// One 20 ms frame at 24 kHz, mono PCM16LE, unless a sample count is given.
function pcm(value = 0, samples = 480) {
  const sample = Buffer.alloc(2);
  sample.writeInt16LE(value);
  return Buffer.alloc(samples * 2, sample);
}

function fixture() {
  const received = [], resumed = [];
  const output = playback(packet => received.push(packet), fresh => resumed.push(fresh));
  return {
    ...output, received, resumed,
    event(message) { output.message({ data: JSON.stringify(message) }); },
  };
}

test('mic rejects malformed packets and preserves signed samples across unaligned packet splits', () => {
  const mic = microphone();
  for (const invalid of [null, new Uint8Array(960), Buffer.alloc(958), Buffer.alloc(961), Buffer.alloc(4802)]) {
    assert.equal(mic.push(invalid), false);
  }
  assert.deepEqual(mic.read(), pcm());
  const buf = Buffer.alloc(4801).subarray(1); // Unaligned backing store, exactly 100 ms.
  for (let i = 0; i < 2400; i++) buf.writeInt16LE((i * 71 % 65536) - 32768, i * 2);
  assert.equal(mic.push(buf.subarray(0, 962)), true);
  assert.equal(mic.push(buf.subarray(962)), true);
  for (let i = 0; i < buf.length; i += 960) assert.deepEqual(mic.read(), buf.subarray(i, i + 960));
  assert.deepEqual(mic.read(), pcm());
});

function assertMarkers(sent, count, packetSamples) {
  // A set misses both replay of an earlier packet and an extra copy adjacent
  // to the original. Even at maximum catch-up each marker lasts at least 1/1.2.
  const runs = [];
  for (const frame of sent) {
    assert.equal(frame.length, 960);
    for (let i = 0; i < frame.length; i += 2) {
      const value = frame.readInt16LE(i);
      if (runs.at(-1)?.value !== value) runs.push({ value, length: 0 });
      runs.at(-1).length++;
    }
  }
  assert.deepEqual(runs.map(run => run.value), [...Array.from({ length: count }, (_, i) => i + 1), 0]);
  for (const { value, length } of runs) {
    if (value) assert.ok(length >= packetSamples / 1.2 && length <= packetSamples, `marker ${value}: ${length} samples`);
  }
}

test('startup catch-up preserves every speech packet and returns to silence without a growing delay', () => {
  const mic = microphone(), sent = [];
  // Android sends every 17 ms; the encoder consumes one reusable frame every 20 ms.
  for (let i = 1; i <= 100; i++) {
    assert.equal(mic.push(pcm(i)), true);
    while ((sent.length + 1) * 20 <= i * 17) sent.push(Buffer.from(mic.read()));
  }
  for (let i = 0; i < 10; i++) sent.push(Buffer.from(mic.read()));
  assertMarkers(sent, 100, 480);
  assert.deepEqual(sent.at(-1), pcm());
});

test('a stalled mic accepts one second without overwriting unread speech and recovers after draining', () => {
  const mic = microphone();
  for (let i = 1; i <= 10; i++) assert.ok(mic.push(pcm(i, 2400)));
  assert.equal(mic.push(pcm(255)), false);
  const sent = Array.from({ length: 51 }, () => Buffer.from(mic.read()));
  assertMarkers(sent, 10, 2400);
  assert.ok(mic.push(pcm(-123)));
  assert.deepEqual(mic.read(), pcm(-123));
});

test('flush discards partial playback and late speech without cutting or replaying the mic tail', () => {
  const mic = microphone();
  const { receive, flush, received, resumed } = fixture();
  assert.ok(mic.push(pcm(-256, 504))); // 21 ms
  receive(pcm(-1234, 239));
  flush();
  receive(pcm(-1234, 2400));
  receive(pcm(0, 2400));
  receive(pcm(-2345));
  assert.deepEqual(mic.read(), pcm(-256));
  assert.deepEqual(mic.read(), Buffer.concat([pcm(-256, 24), pcm(0, 456)]));
  assert.deepEqual(mic.read(), pcm());
  receive(pcm(0, 3839));
  assert.deepEqual(received, []);
  assert.deepEqual(resumed, []);
  receive(Buffer.concat([pcm(0, 1), pcm(1024)]));
  assert.deepEqual(received, [pcm(1024)]);
  assert.deepEqual(resumed, [false]);
});

test('old turn pauses, deltas and completion do not replay RTP; a fresh output transcript precedes the first syllable', () => {
  const { receive, flush, received, event, resumed, message } = fixture();
  const old = { id: 'old', role: 'assistant', start_ms: 4400 };
  event({ type: 'turn.created', turn: old });
  event({ type: 'output_transcript.added', start_ms: 4400, end_ms: 4600, item: { text: 'old' } });
  flush();
  receive(pcm(0, 7200));
  event({ type: 'turn.created', turn: old });
  event({ type: 'turn.delta', turn_id: 'old', delta: 'tail' });
  event({ type: 'output_transcript.added', start_ms: 4600, end_ms: 4800, item: { text: 'tail' } });
  receive(pcm(321));
  event({ type: 'turn.done', turn: old });
  event({ type: 'turn.created', turn: { id: 'user', role: 'user', start_ms: 6800 } });
  event({ type: 'output_transcript.added', start_ms: 4800, end_ms: 5000, item: { text: 'late' } });
  event({ type: 'output_transcript.added', start_ms: 8000, end_ms: 8200, item: { text: ' ' } });
  event({ type: 'output_transcript.added', start_ms: 8000, end_ms: 7999, item: { text: 'invalid' } });
  message({ data: 'not JSON' });
  message({ data: null });
  receive(pcm(456));
  assert.deepEqual(received, []);
  assert.deepEqual(resumed, []);
  event({ type: 'output_transcript.added', start_ms: 8200, end_ms: 8400, item: { text: 'next' } });
  assert.deepEqual(resumed, [true]);
  receive(pcm(-512));
  event({ type: 'turn.created', turn: { id: 'new', role: 'assistant', start_ms: 8200 } });
  assert.deepEqual(received, [pcm(-512)]);
  assert.deepEqual(resumed, [true]);
});

test('input after turn.done fences a delayed output transcript and its interrupted audio', () => {
  const { receive, flush, received, event, resumed } = fixture();
  const old = { id: 'old', role: 'assistant', start_ms: 4400 };
  event({ type: 'turn.created', turn: old });
  flush();
  event({ type: 'turn.done', turn: old });
  event({ type: 'input_transcript.added', start_ms: 6800, end_ms: 7400, item: { text: 'followup' } });
  event({ type: 'output_transcript.added', start_ms: 4800, end_ms: 5000, item: { text: 'tail' } });
  receive(pcm(456));
  event({ type: 'output_transcript.added', start_ms: 8200, end_ms: 8400, item: { text: 'next' } });
  receive(pcm(-512));
  assert.deepEqual(received.map(packet => packet.readInt16LE()), [-512]);
  assert.deepEqual(resumed, [true]);
});

test('a pre-cut user turn cannot authorize a delayed assistant onset; fresh transcript unlocks PCM before turn.created', () => {
  const mic = microphone();
  const { receive, flush, received, event, resumed } = fixture();
  const user = { id: 'first', role: 'user', start_ms: 1000 };
  event({ type: 'turn.created', turn: user });
  receive(pcm(321));
  flush();
  assert.ok(mic.push(pcm(1024)));
  event({ type: 'turn.created', turn: { id: 'late', role: 'assistant', start_ms: 2000 } });
  receive(pcm(456));
  event({ type: 'turn.created', turn: user });
  event({ type: 'output_transcript.added', start_ms: 2000, end_ms: 2300, item: { text: 'tail' } });
  receive(pcm(789));
  assert.deepEqual(mic.read(), pcm(1024));
  assert.deepEqual(resumed, []);
  assert.deepEqual(received, [pcm(321)]);

  event({ type: 'turn.created', turn: { id: 'followup', role: 'user', start_ms: 3000 } });
  event({ type: 'output_transcript.added', start_ms: 4000, end_ms: 4300, item: { text: 'new' } });
  receive(pcm(-512));
  event({ type: 'turn.created', turn: { id: 'next', role: 'assistant', start_ms: 4000 } });
  assert.deepEqual(resumed, [true]);
  assert.deepEqual(received, [pcm(321), pcm(-512)]);
});

test('a previous assistant ID alone is not evidence that a delayed turn belongs after the cut', () => {
  const { receive, flush, received, event, resumed } = fixture();
  const done = { type: 'turn.done', turn: { id: 'previous', role: 'assistant' } };
  const input = { type: 'input_transcript.added', start_ms: 1000, end_ms: 1600, item: { text: 'first' } };
  event(done);
  event(input);
  receive(pcm(321));
  flush();
  event(done);
  event(input);
  event({ type: 'turn.created', turn: { id: 'delayed', role: 'assistant' } });
  receive(pcm(456));
  assert.deepEqual(resumed, []);
  assert.deepEqual(received, [pcm(321)]);
});

test('an assistant turn created after its own PCM onset cannot undo a manual interrupt', () => {
  const { receive, flush, received, event, resumed } = fixture();
  event({ type: 'turn.done', turn: { id: 'previous', role: 'assistant' } });
  event({ type: 'output_transcript.added', start_ms: 4400, end_ms: 4600, item: { text: 'first' } });
  receive(pcm(321));
  flush();
  event({ type: 'turn.created', turn: { id: 'delayed', role: 'assistant', start_ms: 4400 } });
  receive(pcm(456));
  assert.deepEqual(resumed, []);
  assert.deepEqual(received, [pcm(321)]);
});

test('an older assistant onset cannot consume an overlapping user turn’s boundary', () => {
  const { receive, flush, received, event, resumed } = fixture();
  event({ type: 'turn.created', turn: { id: 'old', role: 'assistant', start_ms: 1000 } });
  flush();
  event({ type: 'turn.created', turn: { id: 'user', role: 'user', start_ms: 3000 } });
  event({ type: 'turn.created', turn: { id: 'delayed', role: 'assistant', start_ms: 2000 } });
  receive(pcm(456));
  assert.deepEqual(resumed, []);
  event({ type: 'turn.created', turn: { id: 'new', role: 'assistant', start_ms: 3100 } });
  receive(pcm(789));
  assert.deepEqual(resumed, [true]);
  assert.deepEqual(received, [pcm(789)]);
});

test('quiet fallback can later confirm a distinct turn, and a second interrupt fences it independently', () => {
  const { receive, flush, received, event, resumed } = fixture();
  const old = { id: 'old', role: 'assistant' };
  event({ type: 'turn.created', turn: old });
  flush();
  event({ type: 'turn.done', turn: old });
  receive(pcm(0, 4800));
  assert.deepEqual(resumed, [false]);
  event({ type: 'turn.created', turn: { id: 'next', role: 'assistant' } });
  assert.deepEqual(resumed, [false, true]);
  receive(pcm(123));
  flush();
  receive(pcm(456, 960));
  receive(pcm(0, 47999));
  assert.deepEqual(received, [pcm(123)]);
  assert.deepEqual(resumed, [false, true]);
  receive(pcm(0, 1));
  receive(pcm(789));
  assert.deepEqual(resumed, [false, true, false]);
  assert.deepEqual(received, [pcm(123), pcm(789)]);
});

test('fragmented and multi-frame decodes preserve 20 ms of signed mono PCM per packet', () => {
  const { receive, received } = fixture();
  receive(pcm());
  const audio = Buffer.concat([pcm(-32768, 239), pcm(32767, 241), pcm(-123), pcm(456)]);
  receive(audio.subarray(0, 478));
  assert.deepEqual(received, []);
  receive(audio.subarray(478, 2158));
  assert.deepEqual(received, [audio.subarray(0, 960), pcm(-123)]);
  receive(audio.subarray(2158));
  assert.deepEqual(received, [audio.subarray(0, 960), pcm(-123), pcm(456)]);
});

test('continuous silence stops after a 60 ms tail; the next quiet onset is intact', () => {
  const { receive, received } = fixture();
  receive(pcm(1200));
  const quiet = pcm(0, 240);
  for (let i = 0; i < 100; i++) receive(quiet);
  assert.deepEqual(received, [pcm(1200), pcm(), pcm(), pcm()]);
  const onset = pcm();
  onset.writeInt16LE(-1);
  receive(onset);
  assert.deepEqual(received, [pcm(1200), pcm(), pcm(), pcm(), onset]);
});

test('a synchronous interrupt inside onAudio stops the same decoded batch', () => {
  const received = [];
  const output = playback(packet => {
    received.push(packet);
    output.flush();
  });
  output.receive(pcm(33, 1440));
  output.receive(pcm(100));
  assert.deepEqual(received, [pcm(33)]);
});

test('a second interrupt inside onPlaybackReady suppresses the rest of the quiet cutover batch', () => {
  const received = [], resumed = [];
  const output = playback(packet => received.push(packet), fresh => {
    resumed.push(fresh);
    output.flush();
  });
  output.flush();
  output.receive(Buffer.concat([pcm(0, 3840), pcm(123)]));
  assert.deepEqual(resumed, [false]);
  assert.deepEqual(received, []);
});
