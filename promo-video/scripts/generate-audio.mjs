import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const OUT_PATH = path.resolve(__dirname, '../public/soundtrack.wav');

const SAMPLE_RATE = 44100;
const DURATION_SEC = 36;
const NUM_SAMPLES = SAMPLE_RATE * DURATION_SEC;

const left = new Float32Array(NUM_SAMPLES);
const right = new Float32Array(NUM_SAMPLES);

// Deterministic PRNG for clean repeatable synthesis
let seed = 133742;
function rand() {
  seed = (seed * 1664525 + 1013904223) >>> 0;
  return (seed / 0xffffffff) * 2 - 1;
}

function clamp(v, lo, hi) {
  return v < lo ? lo : v > hi ? hi : v;
}

function mixSample(idx, l, r) {
  if (idx < 0 || idx >= NUM_SAMPLES) return;
  left[idx] += l;
  right[idx] += r;
}

function addStereo(idx, mono, pan = 0) {
  // pan in [-1, 1]
  const p = (pan + 1) * 0.5;
  const gL = Math.cos(p * Math.PI * 0.5);
  const gR = Math.sin(p * Math.PI * 0.5);
  mixSample(idx, mono * gL, mono * gR);
}

// Band-limited warm saw via additive harmonics (avoids aliasing harshness)
function warmSaw(phase, harmonics = 7, brightness = 1.0) {
  let sum = 0;
  for (let k = 1; k <= harmonics; k++) {
    const rolloff = Math.pow(1 / k, 0.85 + (1 - brightness) * 1.4);
    sum += Math.sin(phase * k) * rolloff;
  }
  return sum * 0.55;
}

// 1. Massive Cinematic Sub-Boom + Braaam
function addSubBoom(tStart, duration = 1.8, amp = 0.85, braaamFreq = 73.42) {
  const startIdx = Math.floor(tStart * SAMPLE_RATE);
  const len = Math.floor(duration * SAMPLE_RATE);
  let phaseSub = 0;
  let phaseB1 = 0;
  let phaseB2 = 0;
  for (let i = 0; i < len; i++) {
    const t = i / SAMPLE_RATE;
    const norm = t / duration;
    const env = Math.min(1, t / 0.012) * Math.exp(-norm * 3.8);
    // Pitch drop from 105Hz -> 34Hz
    const subFreq = 34 + 71 * Math.exp(-t * 9.5);
    phaseSub += (2 * Math.PI * subFreq) / SAMPLE_RATE;
    const sub = Math.sin(phaseSub) * 0.9;

    // Slight detuned cinematic brass harmonics
    phaseB1 += (2 * Math.PI * braaamFreq) / SAMPLE_RATE;
    phaseB2 += (2 * Math.PI * (braaamFreq * 1.007)) / SAMPLE_RATE;
    const brEnv = Math.min(1, t / 0.04) * Math.exp(-norm * 4.5);
    const bright = Math.max(0.15, 1 - norm * 1.3);
    const bL = warmSaw(phaseB1, 6, bright) * 0.34 * brEnv;
    const bR = warmSaw(phaseB2, 6, bright) * 0.34 * brEnv;

    // Initial punch noise
    const punch = t < 0.04 ? rand() * (1 - t / 0.04) * 0.3 : 0;

    mixSample(startIdx + i, (sub * env + bL + punch) * amp, (sub * env + bR + punch) * amp);
  }
}

// 2. Punchy Electronic Kick
function addKick(tStart, amp = 0.72) {
  const startIdx = Math.floor(tStart * SAMPLE_RATE);
  const duration = 0.32;
  const len = Math.floor(duration * SAMPLE_RATE);
  let phase = 0;
  for (let i = 0; i < len; i++) {
    const t = i / SAMPLE_RATE;
    const freq = 46 + 135 * Math.exp(-t * 36);
    phase += (2 * Math.PI * freq) / SAMPLE_RATE;
    const env = Math.min(1, t / 0.003) * Math.exp(-t * 11.5);
    const click = t < 0.008 ? Math.sin(2 * Math.PI * 1800 * t) * (1 - t / 0.008) * 0.25 : 0;
    const s = (Math.sin(phase) * env + click) * amp;
    mixSample(startIdx + i, s, s);
  }
}

// 3. Punchy Cyberpunk Snare
function addSnare(tStart, amp = 0.45) {
  const startIdx = Math.floor(tStart * SAMPLE_RATE);
  const duration = 0.22;
  const len = Math.floor(duration * SAMPLE_RATE);
  let lp = 0;
  for (let i = 0; i < len; i++) {
    const t = i / SAMPLE_RATE;
    const body = Math.sin(2 * Math.PI * (190 - 50 * t) * t) * Math.exp(-t * 24) * 0.5;
    const rawN = rand();
    lp = lp * 0.45 + rawN * 0.55;
    const hp = rawN - lp * 0.4;
    const noise = hp * Math.exp(-t * 16) * 0.65;
    const s = (body + noise) * amp;
    mixSample(startIdx + i, s * 0.98, s * 1.02);
  }
}

// 4. Crisp Hi-Hat
function addHiHat(tStart, amp = 0.16, open = false) {
  const startIdx = Math.floor(tStart * SAMPLE_RATE);
  const duration = open ? 0.16 : 0.055;
  const len = Math.floor(duration * SAMPLE_RATE);
  let prev = 0;
  for (let i = 0; i < len; i++) {
    const t = i / SAMPLE_RATE;
    const n = rand();
    const hp = n - prev * 0.85;
    prev = n;
    const env = Math.exp(-t * (open ? 18 : 65));
    const s = hp * env * amp;
    addStereo(startIdx + i, s, open ? 0.25 : -0.2);
  }
}

// 5. Driving 16th-note Synthwave Bass
function addBassNote(tStart, duration, freq, amp = 0.36) {
  const startIdx = Math.floor(tStart * SAMPLE_RATE);
  const len = Math.floor(duration * SAMPLE_RATE);
  let p1 = 0;
  let p2 = 0;
  for (let i = 0; i < len; i++) {
    const t = i / SAMPLE_RATE;
    const norm = t / duration;
    const env = Math.min(1, t / 0.006) * Math.exp(-norm * 3.0) * (1 - Math.pow(norm, 6));
    const bright = Math.max(0.1, 0.95 * Math.exp(-norm * 4.0));
    p1 += (2 * Math.PI * freq) / SAMPLE_RATE;
    p2 += (2 * Math.PI * (freq * 0.5)) / SAMPLE_RATE;
    const saw = warmSaw(p1, 6, bright);
    const sub = Math.sin(p2) * 0.55;
    const s = (saw * 0.7 + sub) * env * amp;
    mixSample(startIdx + i, s, s);
  }
}

// 6. Glowing Stereo Arpeggio Pluck
function addArpNote(tStart, duration, freq, amp = 0.22, pan = 0) {
  const startIdx = Math.floor(tStart * SAMPLE_RATE);
  const len = Math.floor(duration * SAMPLE_RATE);
  let p1 = 0;
  let p2 = 0;
  for (let i = 0; i < len; i++) {
    const t = i / SAMPLE_RATE;
    const norm = t / duration;
    const env = Math.min(1, t / 0.005) * Math.exp(-norm * 4.5);
    const bright = Math.max(0.15, 1.0 - norm * 0.85);
    p1 += (2 * Math.PI * freq) / SAMPLE_RATE;
    p2 += (2 * Math.PI * (freq * 1.004)) / SAMPLE_RATE;
    const s = (warmSaw(p1, 5, bright) + Math.sin(p2 * 2) * 0.25) * env * amp;
    addStereo(startIdx + i, s, pan);
  }
}

// 7. Lush Wide Cinema Pad Chord
function addPadChord(tStart, duration, freqs, amp = 0.2) {
  const startIdx = Math.floor(tStart * SAMPLE_RATE);
  const len = Math.floor(duration * SAMPLE_RATE);
  const phasesL = freqs.map(() => 0);
  const phasesR = freqs.map(() => 0);
  for (let i = 0; i < len; i++) {
    const t = i / SAMPLE_RATE;
    const attack = Math.min(1, t / 0.35);
    const release = Math.min(1, (duration - t) / 0.45);
    const env = attack * Math.max(0, release);
    let l = 0;
    let r = 0;
    for (let f = 0; f < freqs.length; f++) {
      phasesL[f] += (2 * Math.PI * freqs[f] * 0.997) / SAMPLE_RATE;
      phasesR[f] += (2 * Math.PI * freqs[f] * 1.003) / SAMPLE_RATE;
      l += warmSaw(phasesL[f], 4, 0.35);
      r += warmSaw(phasesR[f], 4, 0.35);
    }
    const scale = (amp / freqs.length) * env;
    mixSample(startIdx + i, l * scale, r * scale);
  }
}

// 8. Tension Riser / Whoosh
function addRiser(tStart, tEnd, amp = 0.45, startFreq = 110, endFreq = 880) {
  const startIdx = Math.floor(tStart * SAMPLE_RATE);
  const duration = tEnd - tStart;
  const len = Math.floor(duration * SAMPLE_RATE);
  let phase = 0;
  let lp = 0;
  for (let i = 0; i < len; i++) {
    const t = i / SAMPLE_RATE;
    const norm = t / duration;
    const curve = norm * norm;
    const env = curve * (norm > 0.96 ? (1 - norm) / 0.04 : 1);
    const freq = startFreq * Math.pow(endFreq / startFreq, curve);
    phase += (2 * Math.PI * freq) / SAMPLE_RATE;
    const tone = warmSaw(phase, 5, 0.3 + 0.7 * curve) * 0.5;

    // Sweeping filtered noise
    const n = rand();
    const alpha = 0.04 + 0.55 * curve;
    lp = lp + alpha * (n - lp);
    const whoosh = (n - lp * 0.5) * 0.55;

    const pan = Math.sin(norm * Math.PI * 3) * 0.35;
    addStereo(startIdx + i, (tone + whoosh) * env * amp, pan);
  }
}

// 9. Short Transition Whoosh
function addWhoosh(tCenter, halfDur = 0.32, amp = 0.32) {
  const startIdx = Math.floor((tCenter - halfDur) * SAMPLE_RATE);
  const total = halfDur * 2;
  const len = Math.floor(total * SAMPLE_RATE);
  let lp = 0;
  for (let i = 0; i < len; i++) {
    const norm = i / len; // 0..1
    const env = Math.sin(norm * Math.PI);
    const n = rand();
    const alpha = 0.08 + 0.5 * env;
    lp += alpha * (n - lp);
    const s = (n - lp * 0.4) * env * env * amp;
    addStereo(startIdx + i, s, (norm - 0.5) * 1.4);
  }
}

// 10. Digital Glitch / Error / Laser Zap
function addGlitch(tStart, duration = 0.14, freq = 620, amp = 0.32, sweep = -260) {
  const startIdx = Math.floor(tStart * SAMPLE_RATE);
  const len = Math.floor(duration * SAMPLE_RATE);
  let phase = 0;
  for (let i = 0; i < len; i++) {
    const t = i / SAMPLE_RATE;
    const norm = t / duration;
    const f = Math.max(80, freq + sweep * norm);
    phase += (2 * Math.PI * f) / SAMPLE_RATE;
    const sq = Math.sign(Math.sin(phase)) * 0.6 + Math.sin(phase * 1.5) * 0.4;
    const env = Math.min(1, t / 0.004) * Math.exp(-norm * 3.5);
    const stutter = Math.floor(t * 60) % 2 === 0 ? 1 : 0.45;
    addStereo(startIdx + i, sq * env * stutter * amp, (norm - 0.5) * 0.8);
  }
}

// Musical notes (Hz)
const N = {
  D1: 36.71, F1: 43.65, G1: 49.0, A1: 55.0, Bb1: 58.27, C2: 65.41,
  D2: 73.42, E2: 82.41, F2: 87.31, G2: 98.0, A2: 110.0, Bb2: 116.54, C3: 130.81,
  D3: 146.83, E3: 164.81, F3: 174.61, G3: 196.0, A3: 220.0, Bb3: 233.08, C4: 261.63,
  D4: 293.66, E4: 329.63, F4: 349.23, G4: 392.0, A4: 440.0, Bb4: 466.16, C5: 523.25,
  D5: 587.33, E5: 659.25, F5: 698.46, A5: 880.0,
};

console.log('Synthesizing 36-second 120 BPM Cyberpunk Trailer Soundtrack...');

// ============================================================
// ACT 1: THE CHAOS (0.0s - 5.0s)
// ============================================================
// Ominous low drone
addPadChord(0.0, 4.9, [N.D2, N.A2, N.F3], 0.24);
// Heartbeat kicks & error glitches synced to popup slams
addSubBoom(0.0, 1.4, 0.55, N.D2);
const chaosGlitches = [0.4, 0.85, 1.3, 1.75, 2.2, 2.65, 3.1, 3.5];
chaosGlitches.forEach((t, idx) => {
  addGlitch(t, 0.12, 480 + (idx % 3) * 210, 0.28, idx % 2 === 0 ? -240 : 280);
  if (idx % 2 === 0) addKick(t, 0.55);
});
// Rising tension into the HUGE 5.0s drop
addRiser(3.1, 4.94, 0.58, 95, 1200);

// ============================================================
// ACTS 2-6: MAIN DRIVING CYBERPUNK GROOVE (5.0s - 32.0s)
// ============================================================
const BEAT = 0.5; // 120 BPM
const BAR = 2.0;  // 4 beats

// Chord progression across 13.5 bars (from t=5.0s to t=32.0s)
const barChords = [
  // Act 2: Awakening (5s - 10s, 2.5 bars)
  { start: 5.0, dur: 2.0, root: N.D2, pad: [N.D3, N.F3, N.A3, N.D4], arp: [N.D4, N.F4, N.A4, N.D5] },
  { start: 7.0, dur: 2.0, root: N.Bb1, pad: [N.Bb2, N.D3, N.F3, N.Bb3], arp: [N.Bb3, N.D4, N.F4, N.Bb4] },
  { start: 9.0, dur: 1.0, root: N.C2, pad: [N.C3, N.E3, N.G3, N.C4], arp: [N.C4, N.E4, N.G4, N.C5] },
  // Act 3: Protocol Singularity (10s - 16s, 3 bars)
  { start: 10.0, dur: 2.0, root: N.D2, pad: [N.D3, N.A3, N.D4, N.F4], arp: [N.D4, N.A4, N.F4, N.D5] },
  { start: 12.0, dur: 2.0, root: N.F2, pad: [N.F3, N.A3, N.C4, N.F4], arp: [N.F4, N.A4, N.C5, N.F5] },
  { start: 14.0, dur: 2.0, root: N.G2, pad: [N.G3, N.Bb3, N.D4, N.G4], arp: [N.G4, N.Bb4, N.D5, N.A4] },
  // Act 4: Smart Routing & Failover (16s - 22s, 3 bars)
  { start: 16.0, dur: 2.0, root: N.D2, pad: [N.D3, N.F3, N.A3, N.C4], arp: [N.D4, N.F4, N.A4, N.C5] },
  { start: 18.0, dur: 2.0, root: N.Bb1, pad: [N.Bb2, N.F3, N.A3, N.D4], arp: [N.Bb3, N.F4, N.D4, N.A4] },
  { start: 20.0, dur: 2.0, root: N.A1, pad: [N.A2, N.E3, N.A3, N.C4], arp: [N.A3, N.E4, N.A4, N.E5] },
  // Act 5: Fortress Security (22s - 26s, 2 bars)
  { start: 22.0, dur: 2.0, root: N.D2, pad: [N.D3, N.A3, N.D4], arp: [N.D4, N.A3, N.F4, N.D5] },
  { start: 24.0, dur: 2.0, root: N.C2, pad: [N.C3, N.G3, N.C4, N.E4], arp: [N.C4, N.G4, N.E4, N.C5] },
  // Act 6: Command Center Showcase (26s - 32s, 3 bars - Heroic Peak!)
  { start: 26.0, dur: 2.0, root: N.Bb1, pad: [N.Bb2, N.D3, N.F3, N.D4], arp: [N.D4, N.F4, N.Bb4, N.D5] },
  { start: 28.0, dur: 2.0, root: N.C2, pad: [N.C3, N.E3, N.G3, N.E4], arp: [N.E4, N.G4, N.C5, N.E5] },
  { start: 30.0, dur: 2.0, root: N.D2, pad: [N.D3, N.F3, N.A3, N.F4], arp: [N.F4, N.A4, N.D5, N.F5] },
];

for (const seg of barChords) {
  addPadChord(seg.start, seg.dur + 0.2, seg.pad, 0.25);

  const num16ths = Math.round(seg.dur / 0.125);
  for (let s = 0; s < num16ths; s++) {
    const t = seg.start + s * 0.125;
    // Driving 16th-note cyberpunk bass with syncopated octave jumps
    const octave = s % 4 === 2 ? 2 : 1;
    const bassAmp = s % 4 === 0 ? 0.36 : 0.26;
    addBassNote(t, 0.13, seg.root * octave, bassAmp);

    // Stereo shimmering arpeggio
    const arpNote = seg.arp[s % seg.arp.length];
    const pan = Math.sin(s * 0.9) * 0.65;
    addArpNote(t, 0.22, arpNote, 0.17, pan);

    // Drums: 4-on-the-floor kick, snare on 2 & 4, hi-hats on off-beats
    if (s % 4 === 0) {
      addKick(t, 0.72);
    }
    if (s % 8 === 4) {
      addSnare(t, 0.44);
    }
    if (s % 2 === 1) {
      addHiHat(t, s % 4 === 3 ? 0.17 : 0.11, s % 8 === 6);
    }
  }
}

// Heroic soaring top lead melody during Act 6 (26s - 31.5s)
const heroLead = [
  { t: 26.0, d: 0.75, f: N.D5 },
  { t: 26.75, d: 0.5, f: N.F5 },
  { t: 27.25, d: 0.75, f: N.E5 },
  { t: 28.0, d: 0.75, f: N.C5 },
  { t: 28.75, d: 0.5, f: N.E5 },
  { t: 29.25, d: 0.75, f: N.G4 * 2 },
  { t: 30.0, d: 1.0, f: N.A5 },
  { t: 31.0, d: 0.85, f: N.D5 * 2 },
];
for (const note of heroLead) {
  addArpNote(note.t, note.d, note.f, 0.22, 0.15);
  addArpNote(note.t, note.d, note.f * 0.5, 0.18, -0.15);
}

// ============================================================
// EXACT SCENE-SYNCED IMPACTS, WHOOSHES & SPECIAL SFX
// ============================================================
// Act 2 Drop (5.0s) - GIGANTIC IMPACT
addSubBoom(5.0, 2.2, 0.95, N.D2);
// Act 3 Protocol Singularity (10.0s) + 4 protocol beam zaps
addSubBoom(10.0, 1.8, 0.82, N.D2);
addWhoosh(9.95, 0.35, 0.36);
addGlitch(10.6, 0.1, 740, 0.2, 420);
addGlitch(11.1, 0.1, 880, 0.2, 460);
addGlitch(11.6, 0.1, 980, 0.2, 500);
addGlitch(12.1, 0.1, 1174, 0.22, 520);

// Act 4 Smart Routing & Failover (16.0s)
addSubBoom(16.0, 1.6, 0.8, N.D2);
addWhoosh(15.95, 0.32, 0.35);
// Circuit breaker alert at 18.0s (frame 540) -> Instant Auto Failover zap at 18.6s (frame 558)
addGlitch(18.0, 0.22, 320, 0.42, -140);
addGlitch(18.22, 0.14, 290, 0.34, -80);
addGlitch(18.6, 0.25, 587, 0.38, 880); // Triumphant rising zap!
addSubBoom(18.65, 1.0, 0.58, N.A2);

// Act 5 Fortress Security (22.0s) + 3 shield-lock slams
addSubBoom(22.0, 1.5, 0.82, N.D2);
addWhoosh(21.95, 0.3, 0.35);
addGlitch(22.5, 0.12, 440, 0.26, 220);
addGlitch(23.25, 0.12, 523, 0.26, 260);
addGlitch(24.0, 0.12, 659, 0.28, 320);

// Act 6 Command Center Showcase (26.0s) + 3D screen sweep whooshes
addSubBoom(26.0, 1.7, 0.86, N.Bb1 * 2);
addWhoosh(26.0, 0.35, 0.38);
addWhoosh(27.5, 0.28, 0.32);
addWhoosh(29.0, 0.28, 0.32);
addWhoosh(30.5, 0.28, 0.32);
// Big riser into Act 7 Finale
addRiser(30.6, 31.95, 0.56, 146, 1400);

// ============================================================
// ACT 7: THE FINALE (32.0s - 36.0s)
// ============================================================
// 4 rapid-fire metric slam hits on every beat (32.0, 32.5, 33.0, 33.5)
[32.0, 32.5, 33.0, 33.5].forEach((t, idx) => {
  addKick(t, 0.85);
  addSnare(t, 0.38);
  addSubBoom(t, 0.55, 0.58, [N.D2, N.F2, N.G2, N.A2][idx]);
});

// FINAL GRAND LOCKUP BOOM at 34.0s (frame 1020)
addSubBoom(34.0, 2.0, 0.98, N.D2);
addPadChord(33.95, 2.05, [N.D3, N.A3, N.D4, N.F4, N.A4], 0.42);
addArpNote(34.0, 1.8, N.D5, 0.3, 0);

// ============================================================
// MASTERING: Soft-saturation limiter + clean fade out
// ============================================================
const pcm = Buffer.alloc(NUM_SAMPLES * 4); // 16-bit stereo = 4 bytes/frame
for (let i = 0; i < NUM_SAMPLES; i++) {
  const t = i / SAMPLE_RATE;
  let fade = 1.0;
  if (t > DURATION_SEC - 0.8) {
    fade = Math.max(0, (DURATION_SEC - t) / 0.8);
  }
  const l = Math.tanh(left[i] * 1.18) * 0.92 * fade;
  const r = Math.tanh(right[i] * 1.18) * 0.92 * fade;
  const il = clamp(Math.round(l * 32767), -32768, 32767);
  const ir = clamp(Math.round(r * 32767), -32768, 32767);
  pcm.writeInt16LE(il, i * 4);
  pcm.writeInt16LE(ir, i * 4 + 2);
}

// Write WAV header
const header = Buffer.alloc(44);
header.write('RIFF', 0);
header.writeUInt32LE(36 + pcm.length, 4);
header.write('WAVE', 8);
header.write('fmt ', 12);
header.writeUInt32LE(16, 16); // PCM chunk size
header.writeUInt16LE(1, 20);  // PCM format
header.writeUInt16LE(2, 22);  // Stereo
header.writeUInt32LE(SAMPLE_RATE, 24);
header.writeUInt32LE(SAMPLE_RATE * 4, 28); // ByteRate
header.writeUInt16LE(4, 32);  // BlockAlign
header.writeUInt16LE(16, 34); // BitsPerSample
header.write('data', 36);
header.writeUInt32LE(pcm.length, 40);

fs.mkdirSync(path.dirname(OUT_PATH), { recursive: true });
fs.writeFileSync(OUT_PATH, Buffer.concat([header, pcm]));
console.log(`Generated ${OUT_PATH} (${((header.length + pcm.length) / 1024 / 1024).toFixed(2)} MB)`);
