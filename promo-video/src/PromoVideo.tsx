import React from 'react';
import {
  AbsoluteFill,
  Audio,
  Sequence,
  staticFile,
  useCurrentFrame,
  useVideoConfig,
} from 'remotion';
import { FONT_MONO } from './components/CyberBackground';
import { Act1Chaos } from './scenes/Act1Chaos';
import { Act2Awakening } from './scenes/Act2Awakening';
import { Act3Protocols } from './scenes/Act3Protocols';
import { Act4Routing } from './scenes/Act4Routing';
import { Act5Security } from './scenes/Act5Security';
import { Act6Showcase } from './scenes/Act6Showcase';
import { Act7Finale } from './scenes/Act7Finale';

const ACT_LABELS = [
  { start: 0, end: 150, name: 'ACT I // CHAOS' },
  { start: 150, end: 300, name: 'ACT II // AWAKENING' },
  { start: 300, end: 480, name: 'ACT III // PROTOCOL SINGULARITY' },
  { start: 480, end: 660, name: 'ACT IV // IMMORTAL ROUTING' },
  { start: 660, end: 780, name: 'ACT V // SECURITY FORTRESS' },
  { start: 780, end: 960, name: 'ACT VI // COMMAND CENTER' },
  { start: 960, end: 1080, name: 'ACT VII // LAUNCH' },
];

export const PromoVideo: React.FC = () => {
  const frame = useCurrentFrame();
  const { durationInFrames, fps } = useVideoConfig();

  const currentAct =
    ACT_LABELS.find((a) => frame >= a.start && frame < a.end)?.name ?? 'AI GATEWAY';
  const progressPct = (frame / (durationInFrames - 1)) * 100;

  const totalSec = frame / fps;
  const secs = Math.floor(totalSec);
  const f = frame % fps;
  const tc = `00:${String(secs).padStart(2, '0')}:${String(f).padStart(2, '0')}`;

  return (
    <AbsoluteFill style={{ backgroundColor: '#02040A' }}>
      {/* Synced 120 BPM Cinematic Cyberpunk Soundtrack */}
      <Audio src={staticFile('soundtrack.wav')} volume={1.0} />

      {/* 7-Act Over-The-Top Promo Storyboard (1080 frames = 36s @ 30fps) */}
      <Sequence from={0} durationInFrames={150}>
        <Act1Chaos />
      </Sequence>
      <Sequence from={150} durationInFrames={150}>
        <Act2Awakening />
      </Sequence>
      <Sequence from={300} durationInFrames={180}>
        <Act3Protocols />
      </Sequence>
      <Sequence from={480} durationInFrames={180}>
        <Act4Routing />
      </Sequence>
      <Sequence from={660} durationInFrames={120}>
        <Act5Security />
      </Sequence>
      <Sequence from={780} durationInFrames={180}>
        <Act6Showcase />
      </Sequence>
      <Sequence from={960} durationInFrames={120}>
        <Act7Finale />
      </Sequence>

      {/* Subtle Cinema HUD Overlay (Top Corners + Bottom Progress Laser) */}
      <div
        style={{
          position: 'absolute',
          top: 16,
          left: 34,
          right: 34,
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          fontFamily: FONT_MONO,
          fontSize: 13,
          fontWeight: 700,
          letterSpacing: 3,
          color: 'rgba(186, 230, 253, 0.58)',
          pointerEvents: 'none',
        }}
      >
        <div>● AI-GATEWAY // OFFICIAL TRAILER</div>
        <div>{currentAct}</div>
        <div>TC {tc}</div>
      </div>

      {/* Bottom Glowing Progress Bar */}
      <div
        style={{
          position: 'absolute',
          left: 0,
          right: 0,
          bottom: 0,
          height: 5,
          background: 'rgba(15, 23, 42, 0.7)',
          pointerEvents: 'none',
        }}
      >
        <div
          style={{
            width: `${progressPct}%`,
            height: '100%',
            background:
              frame < 150
                ? 'linear-gradient(90deg, #EF4444, #F97316)'
                : 'linear-gradient(90deg, #2563EB, #38BDF8, #A855F7)',
            boxShadow: frame < 150 ? '0 0 14px #EF4444' : '0 0 16px #38BDF8',
          }}
        />
      </div>
    </AbsoluteFill>
  );
};
