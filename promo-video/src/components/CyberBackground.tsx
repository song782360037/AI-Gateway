import React from 'react';
import { AbsoluteFill, interpolate, useCurrentFrame } from 'remotion';

export const FONT_SANS =
  '"Microsoft YaHei UI", "Microsoft YaHei", "PingFang SC", "Segoe UI", sans-serif';
export const FONT_MONO =
  '"Cascadia Code", "JetBrains Mono", "Consolas", monospace';

// Beat helper: 120 BPM @ 30fps = 15 frames per beat
export const getBeatPulse = (frame: number): number => {
  const inBeat = frame % 15;
  return Math.exp(-inBeat * 0.35);
};

// Deterministic golden-angle distribution for full 360° hyperspace starfield
const STARS = Array.from({ length: 110 }, (_, i) => {
  const a = ((i * 137.508) % 360) * (Math.PI / 180);
  const r = 0.08 + ((i * 104729) % 1000) / 1000;
  const speed = 0.6 + ((i * 3571) % 100) / 80;
  const size = 1.5 + ((i * 997) % 30) / 10;
  const hue = i % 3 === 0 ? '#38BDF8' : i % 3 === 1 ? '#818CF8' : '#E0F2FE';
  return { a, r, speed, size, hue };
});

export const CyberBackground: React.FC<{
  mode?: 'chaos' | 'hero' | 'security' | 'finale';
  warpSpeed?: number;
}> = ({ mode = 'hero', warpSpeed = 1 }) => {
  const frame = useCurrentFrame();
  const beat = getBeatPulse(frame);

  const isChaos = mode === 'chaos';
  const isSecurity = mode === 'security';
  const isFinale = mode === 'finale';

  const primaryGlow = isChaos
    ? 'rgba(239, 68, 68, 0.34)'
    : isSecurity
      ? 'rgba(16, 185, 129, 0.28)'
      : isFinale
        ? 'rgba(56, 189, 248, 0.38)'
        : 'rgba(37, 99, 235, 0.36)';

  const secondaryGlow = isChaos
    ? 'rgba(249, 115, 22, 0.22)'
    : isSecurity
      ? 'rgba(6, 182, 212, 0.26)'
      : 'rgba(124, 58, 237, 0.30)';

  const gridColor = isChaos
    ? 'rgba(239, 68, 68, 0.22)'
    : isSecurity
      ? 'rgba(16, 185, 129, 0.20)'
      : 'rgba(56, 189, 248, 0.20)';

  const gridScroll = (frame * 4.5 * warpSpeed) % 80;

  return (
    <AbsoluteFill
      style={{
        background: isChaos
          ? 'radial-gradient(circle at 50% 45%, #1f070c 0%, #090306 58%, #020103 100%)'
          : 'radial-gradient(circle at 50% 42%, #0c1a3a 0%, #050a18 55%, #02040a 100%)',
        overflow: 'hidden',
      }}
    >
      {/* Volumetric Aurora Orbs reacting to the 120 BPM beat */}
      <div
        style={{
          position: 'absolute',
          left: `${22 + Math.sin(frame * 0.025) * 10}%`,
          top: `${26 + Math.cos(frame * 0.02) * 8}%`,
          width: 900,
          height: 900,
          borderRadius: '50%',
          background: `radial-gradient(circle, ${primaryGlow} 0%, transparent 68%)`,
          transform: `translate(-50%, -50%) scale(${1 + beat * 0.14})`,
        }}
      />
      <div
        style={{
          position: 'absolute',
          left: `${78 + Math.cos(frame * 0.022) * 10}%`,
          top: `${68 + Math.sin(frame * 0.028) * 8}%`,
          width: 820,
          height: 820,
          borderRadius: '50%',
          background: `radial-gradient(circle, ${secondaryGlow} 0%, transparent 68%)`,
          transform: `translate(-50%, -50%) scale(${1 + beat * 0.12})`,
        }}
      />

      {/* Fast Crisp SVG 3D Perspective Cyber Floor Grid */}
      <svg
        width="1920"
        height="480"
        viewBox="0 0 1920 480"
        style={{
          position: 'absolute',
          left: 0,
          bottom: 0,
          opacity: isChaos ? 0.55 : 0.78,
          pointerEvents: 'none',
        }}
      >
        <defs>
          <linearGradient id="gridFade" x1="0" y1="0" x2="0" y2="1">
            <stop offset="0%" stopColor={isChaos ? '#EF4444' : isSecurity ? '#10B981' : '#38BDF8'} stopOpacity="0" />
            <stop offset="35%" stopColor={isChaos ? '#EF4444' : isSecurity ? '#10B981' : '#38BDF8'} stopOpacity="0.4" />
            <stop offset="100%" stopColor={isChaos ? '#EF4444' : isSecurity ? '#10B981' : '#38BDF8'} stopOpacity="0.15" />
          </linearGradient>
        </defs>
        {/* Perspective vertical rays converging to horizon */}
        {Array.from({ length: 19 }, (_, i) => {
          const offset = (i - 9) * 185;
          const xTop = 960 + offset * 0.22;
          const xBot = 960 + offset * 1.45;
          return (
            <line
              key={`v-${i}`}
              x1={xTop}
              y1={0}
              x2={xBot}
              y2={480}
              stroke="url(#gridFade)"
              strokeWidth="1.5"
            />
          );
        })}
        {/* Moving perspective horizontal lines */}
        {Array.from({ length: 10 }, (_, i) => {
          const t = ((i + (gridScroll / 80)) % 10) / 10;
          const y = Math.pow(t, 2.2) * 480;
          return (
            <line
              key={`h-${i}`}
              x1={0}
              y1={y}
              x2={1920}
              y2={y}
              stroke={gridColor}
              strokeWidth={0.8 + t * 1.4}
              opacity={t * 0.9}
            />
          );
        })}
      </svg>

      {/* Hyperspace Starfield Warp */}
      <svg
        width="1920"
        height="1080"
        style={{ position: 'absolute', inset: 0, opacity: isChaos ? 0.45 : 0.85 }}
      >
        {STARS.map((star, idx) => {
          const cycle = ((star.r + frame * 0.0085 * star.speed * warpSpeed) % 1);
          const dist = Math.pow(cycle, 2.1) * 1150;
          const tailDist = Math.max(0, dist - 18 * warpSpeed * cycle * 2.4);
          const x1 = 960 + Math.cos(star.a) * tailDist;
          const y1 = 540 + Math.sin(star.a) * tailDist;
          const x2 = 960 + Math.cos(star.a) * dist;
          const y2 = 540 + Math.sin(star.a) * dist;
          const opacity = interpolate(cycle, [0, 0.15, 0.85, 1], [0, 0.9, 0.95, 0]);
          const stroke = isChaos ? '#FCA5A5' : star.hue;
          return (
            <line
              key={idx}
              x1={x1}
              y1={y1}
              x2={x2}
              y2={y2}
              stroke={stroke}
              strokeWidth={star.size * (0.4 + cycle * 0.9)}
              strokeLinecap="round"
              opacity={opacity}
            />
          );
        })}
      </svg>

      {/* Subtle Scanlines & Vignette */}
      <AbsoluteFill
        style={{
          backgroundImage:
            'repeating-linear-gradient(0deg, rgba(255,255,255,0.025) 0px, rgba(255,255,255,0.025) 1px, transparent 1px, transparent 4px)',
          pointerEvents: 'none',
        }}
      />
      <AbsoluteFill
        style={{
          background:
            'radial-gradient(ellipse at center, transparent 52%, rgba(0, 0, 0, 0.72) 100%)',
          pointerEvents: 'none',
        }}
      />
    </AbsoluteFill>
  );
};
