import assert from 'node:assert/strict';
import { fork } from 'node:child_process';
import { once } from 'node:events';
import { test } from 'node:test';
import { setTimeout as sleep } from 'node:timers/promises';
import OpusScript from 'opusscript';
import { MediaStreamTrack, RTCPeerConnection, RtpHeader, RtpPacket, useOPUS } from 'werift';
import { createMedia } from './media.mjs';

function tone(rate, hz) {
  const pcm = Buffer.alloc(rate / 50 * 2); // 20 ms, whole cycles
  for (let i = 0; i < pcm.length / 2; i++) {
    pcm.writeInt16LE(Math.round(10000 * Math.sin(2 * Math.PI * hz * i / rate)), i * 2);
  }
  return pcm;
}

// Measure amplitude at the expected pitch, independent of Opus delay and phase.
function heard(pcm, rate, hz) {
  const step = 2 * Math.PI * hz / rate;
  let re = 0, im = 0;
  for (let i = 0; i < pcm.length / 2; i++) {
    const sample = pcm.readInt16LE(i * 2);
    re += sample * Math.cos(step * i);
    im += sample * Math.sin(step * i);
  }
  return 2 * Math.hypot(re, im) > 2000 * (pcm.length / 2);
}

async function roundtrip() {
  const peer = new RTCPeerConnection({
    iceServers: [], iceUseDefaultStunServer: false, iceUseTcp: false,
    iceInterfaceAddresses: { udp4: '127.0.0.1' }, iceUseIpv6: false,
    codecs: { audio: [useOPUS({ payloadType: 111 })] },
  });
  const source = new MediaStreamTrack({ kind: 'audio' });
  const opus = new OpusScript(48000, 1, OpusScript.Application.AUDIO);
  const mic = tone(24000, 500), speaker = tone(48000, 900);
  const connected = Promise.withResolvers();
  let up = 0, down = 0, pairs = 0, failed = false;
  peer.addTrack(source);
  peer.ontrack = ({ track }) => {
    track.onReceiveRtp.subscribe(({ payload }) => {
      if (heard(opus.decode(payload), 48000, 500)) up++;
    });
  };
  const media = createMedia({
    loopback: true,
    onConnected: connected.resolve,
    onFailure() { failed = true; connected.resolve(); },
    onAudio(pcm) { if (heard(pcm, 24000, 900)) down++; },
  });
  try {
    await peer.setRemoteDescription({ type: 'offer', sdp: await media.offer() });
    await peer.setLocalDescription(await peer.createAnswer());
    await media.answer(peer.localDescription.sdp);
    await connected.promise;

    // Require repeated progress on both legs, not delivery within any one tick.
    let lastUp = 0, lastDown = 0;
    for (let i = 0; i < 150 && pairs < 10 && !failed; i++) {
      assert(media.push(mic));
      const header = new RtpHeader({ payloadType: 111, sequenceNumber: i, timestamp: i * 960, marker: !i });
      source.writeRtp(new RtpPacket(header, opus.encode(speaker, 960)));
      await sleep(20);
      if (up > lastUp && down > lastDown) {
        pairs++;
        lastUp = up;
        lastDown = down;
      }
    }
  } finally {
    source.stop();
    await Promise.all([media.close(), peer.close()]);
    opus.delete();
  }
  assert.equal(peer.connectionState, 'closed');
  assert(!failed);
  return { up, down, pairs };
}

if (process.argv[2] === '--loopback') {
  const result = await roundtrip();
  process.once('beforeExit', () => process.send(result));
} else {
  test('loopback Opus carries both tones concurrently and exits cleanly', { timeout: 30000 }, async () => {
    // A timeout on the media calls alone misses leaked sockets and aborts at Node exit.
    const child = fork(import.meta.filename, ['--loopback'], { stdio: 'ignore', timeout: 25000 });
    let result;
    child.on('message', data => { result = data; });
    const [code, signal] = await once(child, 'close');
    assert.equal(code, 0, `loopback exited with ${signal ?? code}`);
    assert(result, 'loopback exited before the event loop drained');
    assert.equal(result.pairs, 10, `audible frames: ${result.up} microphone, ${result.down} playback`);
  });
}
