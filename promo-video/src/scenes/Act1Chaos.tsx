import React from 'react';
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from 'remotion';
import { CyberBackground, FONT_MONO, FONT_SANS } from '../components/CyberBackground';
import { getShakeTransform, GlitchText, SlamIn } from '../components/Effects';

const ERROR_CARDS = [
  {
    appear: 10,
    x: 80,
    y: 125,
    rot: -3.5,
    code: 'HTTP 429',
    title: 'RATE_LIMIT_EXCEEDED',
    detail: 'OpenAI upstream throttled · 342 reqs dropped',
  },
  {
    appear: 24,
    x: 1320,
    y: 130,
    rot: 3.2,
    code: 'FATAL',
    title: 'PROTOCOL MISMATCH',
    detail: 'SSE [DONE] != Anthropic != Gemini NDJSON',
  },
  {
    appear: 38,
    x: 85,
    y: 735,
    rot: 2.4,
    code: 'HTTP 502',
    title: 'UPSTREAM PROVIDER DEAD',
    detail: 'Single point of failure · No auto-failover!',
  },
  {
    appear: 52,
    x: 1320,
    y: 730,
    rot: -2.8,
    code: 'SECURITY ALERT',
    title: 'API KEY EXPOSED',
    detail: 'Plaintext keys scattered in microservices',
  },
  {
    appear: 68,
    x: 705,
    y: 118,
    rot: -1.2,
    code: 'COST SPIKE',
    title: 'TOKEN BILL +840%',
    detail: 'Zero quota control · No cache visibility',
  },
  {
    appear: 82,
    x: 705,
    y: 765,
    rot: 1.4,
    code: 'SDK HELL',
    title: '4 DIFFERENT AI CLIENTS',
    detail: 'Rewriting parsers every single week...',
  },
];

export const Act1Chaos: React.FC = () => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();

  // Rising chaos shake & blinding white convergence right before 5.0s drop (frame 150)
  const shakeMag = interpolate(frame, [0, 90, 145], [2, 5, 18], {
    extrapolateRight: 'clamp',
  });
  const isShaking = frame > 12 && (frame % 12 < 4 || frame > 105);

  // Kinetic main headline phases
  const phase = frame < 48 ? 0 : frame < 96 ? 1 : 2;
  const whiteConverge = interpolate(frame, [126, 149], [0, 1], {
    extrapolateLeft: 'clamp',
    extrapolateRight: 'clamp',
  });

  const strobe = frame > 110 && frame % 4 < 2 ? 0.22 : 0;

  return (
    <AbsoluteFill style={{ transform: getShakeTransform(frame, isShaking, shakeMag) }}>
      <CyberBackground mode="chaos" warpSpeed={1 + frame * 0.025} />

      {/* Red Alert Top/Bottom Hazard Bars */}
      <div
        style={{
          position: 'absolute',
          top: 38,
          left: 0,
          right: 0,
          display: 'flex',
          justifyContent: 'center',
          opacity: 0.85,
        }}
      >
        <div
          style={{
            fontFamily: FONT_MONO,
            fontSize: 20,
            fontWeight: 700,
            letterSpacing: 6,
            color: '#FCA5A5',
            padding: '8px 28px',
            border: '1px solid rgba(239,68,68,0.65)',
            background: 'rgba(127,29,29,0.45)',
            borderRadius: 6,
          }}
        >
          ⚠ SYSTEM CRITICAL · MULTI-MODEL CHAOS DETECTED ⚠
        </div>
      </div>

      {/* Slamming Error Popups */}
      {ERROR_CARDS.map((card, i) => {
        if (frame < card.appear) return null;
        const spr = spring({
          frame: frame - card.appear,
          fps,
          config: { damping: 12, stiffness: 280, mass: 0.6 },
        });
        const scale = interpolate(spr, [0, 1], [1.7, 1]);
        const jitter = frame > 105 ? Math.sin(frame * 1.9 + i) * 6 : 0;

        return (
          <div
            key={i}
            style={{
              position: 'absolute',
              left: card.x + jitter,
              top: card.y,
              width: 505,
              padding: '18px 24px',
              background: 'rgba(24, 6, 10, 0.88)',
              border: '2px solid rgba(239, 68, 68, 0.8)',
              borderRadius: 12,
              boxShadow:
                '0 0 36px rgba(239, 68, 68, 0.35), inset 0 0 18px rgba(239, 68, 68, 0.16)',
              transform: `rotate(${card.rot}deg) scale(${scale})`,
              fontFamily: FONT_MONO,
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', gap: 12, marginBottom: 6 }}>
              <span
                style={{
                  background: '#DC2626',
                  color: '#FFF',
                  fontSize: 15,
                  fontWeight: 800,
                  padding: '3px 10px',
                  borderRadius: 4,
                  letterSpacing: 1,
                }}
              >
                {card.code}
              </span>
              <span style={{ color: '#FCA5A5', fontSize: 19, fontWeight: 800 }}>{card.title}</span>
            </div>
            <div style={{ color: '#FECACA', fontSize: 15, opacity: 0.85 }}>{card.detail}</div>
          </div>
        );
      })}

      {/* Center Giant Dramatic Headlines */}
      <AbsoluteFill
        style={{
          alignItems: 'center',
          justifyContent: 'center',
          textAlign: 'center',
          padding: '0 120px',
        }}
      >
        {phase === 0 && (
          <SlamIn delay={2} fromScale={2.3}>
            <GlitchText intensity={1.1}>
              <div
                style={{
                  fontFamily: FONT_SANS,
                  fontSize: 108,
                  fontWeight: 900,
                  color: '#FFFFFF',
                  textShadow: '0 0 40px rgba(239, 68, 68, 0.9), 0 8px 30px rgba(0,0,0,0.9)',
                  letterSpacing: 2,
                }}
              >
                还在手写 <span style={{ color: '#EF4444' }}>4 套</span> AI SDK？
              </div>
            </GlitchText>
          </SlamIn>
        )}

        {phase === 1 && (
          <SlamIn delay={48} fromScale={2.3}>
            <GlitchText intensity={1.3}>
              <div
                style={{
                  fontFamily: FONT_SANS,
                  fontSize: 106,
                  fontWeight: 900,
                  color: '#FFFFFF',
                  textShadow: '0 0 45px rgba(239, 68, 68, 0.95), 0 8px 30px rgba(0,0,0,0.9)',
                }}
              >
                上游一挂，<span style={{ color: '#F97316' }}>全线崩溃</span>？
              </div>
            </GlitchText>
          </SlamIn>
        )}

        {phase === 2 && (
          <SlamIn delay={96} fromScale={2.5}>
            <GlitchText intensity={1.8}>
              <div
                style={{
                  fontFamily: FONT_SANS,
                  fontSize: 88,
                  fontWeight: 900,
                  color: '#FFFFFF',
                  textShadow: '0 0 55px rgba(239, 68, 68, 1)',
                  lineHeight: 1.25,
                }}
              >
                <div>协议割裂 · 密钥裸奔 · 成本失控</div>
                <div
                  style={{
                    fontSize: 54,
                    color: '#38BDF8',
                    marginTop: 18,
                    letterSpacing: 8,
                    textShadow: '0 0 36px rgba(56, 189, 248, 0.95)',
                  }}
                >
                  够 了 ！ 是 时 候 终 结 混 沌
                </div>
              </div>
            </GlitchText>
          </SlamIn>
        )}
      </AbsoluteFill>

      {/* Red strobe */}
      <AbsoluteFill
        style={{
          background: 'rgba(239, 68, 68, 1)',
          opacity: strobe,
          pointerEvents: 'none',
        }}
      />

      {/* Converging Blinding White Energy Core before the 5.0s Drop */}
      {whiteConverge > 0 && (
        <AbsoluteFill
          style={{
            background: `radial-gradient(circle at 50% 50%, rgba(255,255,255,${whiteConverge}) 0%, rgba(56,189,248,${whiteConverge * 0.9}) ${whiteConverge * 90}%, rgba(255,255,255,${whiteConverge * 0.95}) 100%)`,
            pointerEvents: 'none',
          }}
        />
      )}
    </AbsoluteFill>
  );
};
