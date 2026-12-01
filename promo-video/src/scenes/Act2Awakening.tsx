import React from 'react';
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from 'remotion';
import { CyberBackground, FONT_MONO, FONT_SANS, getBeatPulse } from '../components/CyberBackground';
import { FlashBang, getShakeTransform, ShockwaveRing, SlamIn } from '../components/Effects';
import { GatewayLogo } from '../components/GatewayLogo';

const TECH_PILLS = [
  { label: 'JAVA 21', sub: 'VIRTUAL-READY', color: '#38BDF8' },
  { label: 'SPRING WEBFLUX', sub: '响应式全链路', color: '#818CF8' },
  { label: '4 大 AI 协议', sub: '自由跨协议互转', color: '#22D3EE' },
  { label: '0 阻塞高并发', sub: 'PRODUCTION READY', color: '#A855F7' },
];

export const Act2Awakening: React.FC = () => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const beat = getBeatPulse(frame);

  // Massive camera punch on drop (frames 0..12)
  const dropShake = frame < 14;
  const logoSpring = spring({
    frame: frame - 3,
    fps,
    config: { damping: 11, stiffness: 180, mass: 0.85 },
  });
  const logoScale = interpolate(logoSpring, [0, 1], [3.2, 1]);

  // Subtle heroic slow zoom-in across the whole act
  const cameraZoom = interpolate(frame, [0, 150], [1.0, 1.06]);

  return (
    <AbsoluteFill
      style={{
        transform: `${getShakeTransform(frame, dropShake, 14)} scale(${cameraZoom})`,
      }}
    >
      <CyberBackground mode="hero" warpSpeed={2.2} />

      {/* Multi-layered Shockwaves on Drop */}
      <ShockwaveRing triggerFrame={0} color="#38BDF8" maxScale={5.2} duration={32} />
      <ShockwaveRing triggerFrame={6} color="#A855F7" maxScale={4.5} duration={28} />
      <ShockwaveRing triggerFrame={60} color="#38BDF8" maxScale={3.8} duration={24} />

      {/* Center Hero Lockup */}
      <AbsoluteFill
        style={{
          alignItems: 'center',
          justifyContent: 'center',
          flexDirection: 'column',
          gap: 24,
        }}
      >
        {/* Top Kicker */}
        <SlamIn delay={14} fromScale={1.5}>
          <div
            style={{
              fontFamily: FONT_MONO,
              fontSize: 22,
              fontWeight: 700,
              letterSpacing: 10,
              color: '#7DD3FC',
              textTransform: 'uppercase',
              textShadow: '0 0 24px rgba(56,189,248,0.8)',
            }}
          >
            INTRODUCING THE ULTIMATE AI INFRASTRUCTURE
          </div>
        </SlamIn>

        {/* Reactor Core Logo */}
        <div
          style={{
            transform: `scale(${logoScale})`,
            marginTop: 8,
            marginBottom: 8,
          }}
        >
          <GatewayLogo size={220} showRings />
        </div>

        {/* Giant Chrome Gradient Title */}
        <SlamIn delay={10} fromScale={2.4}>
          <div
            style={{
              fontFamily: FONT_SANS,
              fontSize: 142,
              fontWeight: 900,
              lineHeight: 1.0,
              letterSpacing: 8,
              background:
                'linear-gradient(180deg, #FFFFFF 0%, #BAE6FD 48%, #38BDF8 78%, #818CF8 100%)',
              WebkitBackgroundClip: 'text',
              WebkitTextFillColor: 'transparent',
              filter: `drop-shadow(0 0 ${24 + beat * 20}px rgba(56, 189, 248, 0.85))`,
            }}
          >
            AI GATEWAY
          </div>
        </SlamIn>

        {/* Exaggerated Chinese Subtitle */}
        <SlamIn delay={26} fromScale={1.7}>
          <div
            style={{
              fontFamily: FONT_SANS,
              fontSize: 48,
              fontWeight: 800,
              color: '#F8FAFC',
              letterSpacing: 10,
              textShadow: '0 0 32px rgba(37, 99, 235, 0.9)',
            }}
          >
            终 结 大 模 型 碎 片 化 时 代 · 万 模 归 宗
          </div>
        </SlamIn>

        {/* 4 Glowing Tech Pills slamming on sequential half-beats */}
        <div
          style={{
            display: 'flex',
            gap: 24,
            marginTop: 26,
          }}
        >
          {TECH_PILLS.map((pill, idx) => {
            const delay = 44 + idx * 8;
            const spr = spring({
              frame: frame - delay,
              fps,
              config: { damping: 13, stiffness: 240 },
            });
            const ty = interpolate(spr, [0, 1], [60, 0]);
            const op = interpolate(frame - delay, [0, 6], [0, 1], {
              extrapolateLeft: 'clamp',
              extrapolateRight: 'clamp',
            });
            return (
              <div
                key={idx}
                style={{
                  transform: `translateY(${ty}px)`,
                  opacity: op,
                  padding: '16px 30px',
                  borderRadius: 14,
                  background: 'rgba(15, 23, 42, 0.78)',
                  border: `1.5px solid ${pill.color}`,
                  boxShadow: `0 0 28px ${pill.color}44, inset 0 0 18px ${pill.color}22`,
                  textAlign: 'center',
                  minWidth: 270,
                }}
              >
                <div
                  style={{
                    fontFamily: FONT_MONO,
                    fontSize: 26,
                    fontWeight: 900,
                    color: '#FFFFFF',
                    letterSpacing: 2,
                  }}
                >
                  {pill.label}
                </div>
                <div
                  style={{
                    fontFamily: FONT_SANS,
                    fontSize: 17,
                    fontWeight: 600,
                    color: pill.color,
                    marginTop: 4,
                    letterSpacing: 2,
                  }}
                >
                  {pill.sub}
                </div>
              </div>
            );
          })}
        </div>
      </AbsoluteFill>

      {/* Initial White Flash Bang from Chaos Transition */}
      <FlashBang triggerFrame={0} color="#E0F2FE" duration={16} peakOpacity={0.96} />
    </AbsoluteFill>
  );
};
