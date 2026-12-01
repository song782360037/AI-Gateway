import React from 'react';
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from 'remotion';
import { CyberBackground, FONT_MONO, FONT_SANS, getBeatPulse } from '../components/CyberBackground';
import { FlashBang, ShockwaveRing, SlamIn } from '../components/Effects';

const PROTOCOLS = [
  {
    name: 'OpenAI Chat',
    endpoint: '/v1/chat/completions',
    stream: 'SSE + [DONE]',
    color: '#10B981',
    y: 255,
  },
  {
    name: 'OpenAI Responses',
    endpoint: '/v1/responses',
    stream: 'Named SSE Events',
    color: '#38BDF8',
    y: 410,
  },
  {
    name: 'Anthropic Messages',
    endpoint: '/v1/messages',
    stream: 'Claude Event Stream',
    color: '#F59E0B',
    y: 565,
  },
  {
    name: 'Google Gemini',
    endpoint: '/v1beta/models/:gen',
    stream: 'NDJSON Stream',
    color: '#A855F7',
    y: 720,
  },
];

const OUTPUTS = [
  { label: '任意协议响应输出', sub: 'OpenAI ⇄ Anthropic ⇄ Gemini', color: '#38BDF8', y: 315 },
  { label: '统一流式事件翻译', sub: 'SSE ⇄ Named SSE ⇄ NDJSON', color: '#22D3EE', y: 488 },
  { label: 'Function Calling & Thinking', sub: '工具调用 / 思维链全兼容', color: '#A855F7', y: 660 },
];

export const Act3Protocols: React.FC = () => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const beat = getBeatPulse(frame);

  // Dash offset for high-speed glowing energy beams
  const dashOffset = -frame * 14;

  return (
    <AbsoluteFill>
      <CyberBackground mode="hero" warpSpeed={1.6} />
      <ShockwaveRing triggerFrame={0} color="#38BDF8" maxScale={4.5} duration={26} />

      {/* Top Section Header */}
      <div
        style={{
          position: 'absolute',
          top: 56,
          left: 0,
          right: 0,
          textAlign: 'center',
        }}
      >
        <SlamIn delay={2} fromScale={1.8}>
          <div
            style={{
              fontFamily: FONT_MONO,
              fontSize: 20,
              fontWeight: 700,
              letterSpacing: 8,
              color: '#38BDF8',
              marginBottom: 8,
            }}
          >
            PROTOCOL SINGULARITY · 跨协议降维打击
          </div>
          <div
            style={{
              fontFamily: FONT_SANS,
              fontSize: 70,
              fontWeight: 900,
              color: '#FFFFFF',
              textShadow: '0 0 36px rgba(56, 189, 248, 0.75)',
              letterSpacing: 4,
            }}
          >
            四大协议全兼容 · <span style={{ color: '#38BDF8' }}>实时无损互转</span>
          </div>
        </SlamIn>
      </div>

      {/* Animated SVG Energy Beams */}
      <svg
        width="1920"
        height="1080"
        style={{ position: 'absolute', inset: 0, pointerEvents: 'none' }}
      >
        <defs>
          <filter id="beamGlow" filterUnits="userSpaceOnUse" x="0" y="0" width="1920" height="1080">
            <feGaussianBlur stdDeviation="5" result="blur" />
            <feMerge>
              <feMergeNode in="blur" />
              <feMergeNode in="SourceGraphic" />
            </feMerge>
          </filter>
        </defs>

        {/* Left -> Center Beams */}
        {PROTOCOLS.map((p, idx) => {
          const appear = 14 + idx * 10;
          const progress = interpolate(frame, [appear, appear + 16], [0, 1], {
            extrapolateLeft: 'clamp',
            extrapolateRight: 'clamp',
          });
          if (progress <= 0) return null;
          const d = `M 540 ${p.y} C 700 ${p.y}, 720 488, 820 488`;
          return (
            <g key={idx} opacity={progress}>
              <path d={d} fill="none" stroke={p.color} strokeWidth="6" opacity="0.24" />
              <path
                d={d}
                fill="none"
                stroke={p.color}
                strokeWidth="3.5"
                strokeDasharray="28 18"
                strokeDashoffset={dashOffset}
                filter="url(#beamGlow)"
              />
            </g>
          );
        })}

        {/* Center -> Right Beams */}
        {OUTPUTS.map((o, idx) => {
          const appear = 46 + idx * 10;
          const progress = interpolate(frame, [appear, appear + 16], [0, 1], {
            extrapolateLeft: 'clamp',
            extrapolateRight: 'clamp',
          });
          if (progress <= 0) return null;
          const d = `M 1100 488 C 1200 488, 1230 ${o.y}, 1370 ${o.y}`;
          return (
            <g key={idx} opacity={progress}>
              <path d={d} fill="none" stroke={o.color} strokeWidth="6" opacity="0.24" />
              <path
                d={d}
                fill="none"
                stroke={o.color}
                strokeWidth="3.5"
                strokeDasharray="24 16"
                strokeDashoffset={dashOffset * 1.2}
                filter="url(#beamGlow)"
              />
            </g>
          );
        })}
      </svg>

      {/* Left 4 Protocol Portals */}
      {PROTOCOLS.map((p, idx) => {
        const delay = 10 + idx * 10;
        const spr = spring({
          frame: frame - delay,
          fps,
          config: { damping: 14, stiffness: 220 },
        });
        const tx = interpolate(spr, [0, 1], [-180, 0]);
        const op = interpolate(frame - delay, [0, 6], [0, 1], {
          extrapolateLeft: 'clamp',
          extrapolateRight: 'clamp',
        });
        return (
          <div
            key={idx}
            style={{
              position: 'absolute',
              left: 95,
              top: p.y - 54,
              width: 445,
              padding: '16px 24px',
              borderRadius: 14,
              background: 'rgba(10, 18, 36, 0.88)',
              border: `2px solid ${p.color}`,
              boxShadow: `0 0 28px ${p.color}40, inset 0 0 18px ${p.color}18`,
              transform: `translateX(${tx}px)`,
              opacity: op,
            }}
          >
            <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
              <span
                style={{
                  fontFamily: FONT_SANS,
                  fontSize: 26,
                  fontWeight: 900,
                  color: '#FFFFFF',
                }}
              >
                {p.name}
              </span>
              <span
                style={{
                  fontFamily: FONT_MONO,
                  fontSize: 13,
                  fontWeight: 800,
                  color: p.color,
                  background: `${p.color}22`,
                  padding: '4px 10px',
                  borderRadius: 6,
                }}
              >
                {p.stream}
              </span>
            </div>
            <div
              style={{
                fontFamily: FONT_MONO,
                fontSize: 16,
                color: '#94A3B8',
                marginTop: 6,
              }}
            >
              POST {p.endpoint}
            </div>
          </div>
        );
      })}

      {/* Center Spinning UNIFIED CORE Reactor */}
      <div
        style={{
          position: 'absolute',
          left: 815,
          top: 343,
          width: 290,
          height: 290,
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'center',
        }}
      >
        <div
          style={{
            position: 'absolute',
            inset: -24,
            borderRadius: '50%',
            border: '3px dashed rgba(56, 189, 248, 0.7)',
            transform: `rotate(${frame * 2.2}deg)`,
          }}
        />
        <div
          style={{
            position: 'absolute',
            inset: -6,
            borderRadius: '50%',
            border: '2px solid rgba(168, 85, 247, 0.65)',
            transform: `rotate(${-frame * 3}deg) scale(${1 + beat * 0.06})`,
            boxShadow: '0 0 55px rgba(56, 189, 248, 0.6)',
          }}
        />
        <div
          style={{
            width: 260,
            height: 260,
            borderRadius: '50%',
            background:
              'radial-gradient(circle at 35% 30%, #1D4ED8 0%, #0F172A 68%, #020617 100%)',
            border: '3px solid #38BDF8',
            display: 'flex',
            flexDirection: 'column',
            alignItems: 'center',
            justifyContent: 'center',
            textAlign: 'center',
            boxShadow: '0 0 65px rgba(37, 99, 235, 0.85), inset 0 0 30px rgba(56, 189, 248, 0.45)',
            transform: `scale(${1 + beat * 0.04})`,
          }}
        >
          <div
            style={{
              fontFamily: FONT_MONO,
              fontSize: 16,
              fontWeight: 800,
              color: '#38BDF8',
              letterSpacing: 3,
            }}
          >
            UNIFIED CORE
          </div>
          <div
            style={{
              fontFamily: FONT_SANS,
              fontSize: 32,
              fontWeight: 900,
              color: '#FFFFFF',
              marginTop: 6,
            }}
          >
            统一协议引擎
          </div>
          <div
            style={{
              fontFamily: FONT_MONO,
              fontSize: 13,
              color: '#BAE6FD',
              marginTop: 10,
              lineHeight: 1.5,
            }}
          >
            UnifiedRequest
            <br />⇄ UnifiedStreamEvent
            <br />⇄ UnifiedResponse
          </div>
        </div>
      </div>

      {/* Right Output Capabilities */}
      {OUTPUTS.map((o, idx) => {
        const delay = 50 + idx * 10;
        const spr = spring({
          frame: frame - delay,
          fps,
          config: { damping: 14, stiffness: 220 },
        });
        const tx = interpolate(spr, [0, 1], [180, 0]);
        const op = interpolate(frame - delay, [0, 6], [0, 1], {
          extrapolateLeft: 'clamp',
          extrapolateRight: 'clamp',
        });
        return (
          <div
            key={idx}
            style={{
              position: 'absolute',
              left: 1370,
              top: o.y - 54,
              width: 455,
              padding: '20px 26px',
              borderRadius: 14,
              background: 'rgba(10, 18, 36, 0.88)',
              border: `2px solid ${o.color}`,
              boxShadow: `0 0 32px ${o.color}44`,
              transform: `translateX(${tx}px)`,
              opacity: op,
            }}
          >
            <div
              style={{
                fontFamily: FONT_SANS,
                fontSize: 27,
                fontWeight: 900,
                color: '#FFFFFF',
              }}
            >
              {o.label}
            </div>
            <div
              style={{
                fontFamily: FONT_MONO,
                fontSize: 16,
                color: o.color,
                marginTop: 8,
                fontWeight: 700,
              }}
            >
              {o.sub}
            </div>
          </div>
        );
      })}

      {/* Bottom Standalone SDK Highlight Banner */}
      {frame >= 72 && (
        <div
          style={{
            position: 'absolute',
            left: 120,
            right: 120,
            bottom: 62,
          }}
        >
          <SlamIn delay={72} fromScale={1.35}>
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                padding: '22px 36px',
                borderRadius: 18,
                background:
                  'linear-gradient(90deg, rgba(15,23,42,0.95) 0%, rgba(30,58,138,0.72) 50%, rgba(15,23,42,0.95) 100%)',
                border: '2px solid rgba(56, 189, 248, 0.78)',
                boxShadow: '0 0 45px rgba(56, 189, 248, 0.35)',
              }}
            >
              <div>
                <div style={{ display: 'flex', alignItems: 'center', gap: 14 }}>
                  <span
                    style={{
                      fontFamily: FONT_MONO,
                      fontSize: 26,
                      fontWeight: 900,
                      color: '#38BDF8',
                    }}
                  >
                    ai-gateway-sdk
                  </span>
                  <span
                    style={{
                      fontFamily: FONT_SANS,
                      fontSize: 18,
                      fontWeight: 800,
                      color: '#0F172A',
                      background: '#38BDF8',
                      padding: '4px 14px',
                      borderRadius: 999,
                    }}
                  >
                    零 Spring 依赖 · 独立复用
                  </span>
                </div>
                <div
                  style={{
                    fontFamily: FONT_SANS,
                    fontSize: 22,
                    color: '#E2E8F0',
                    marginTop: 6,
                  }}
                >
                  一行代码实现任意 Java 21+ 项目的跨协议翻译
                </div>
              </div>
              <div
                style={{
                  fontFamily: FONT_MONO,
                  fontSize: 20,
                  color: '#E0F2FE',
                  background: 'rgba(2, 6, 23, 0.85)',
                  padding: '16px 26px',
                  borderRadius: 12,
                  border: '1px solid rgba(56, 189, 248, 0.45)',
                  lineHeight: 1.5,
                }}
              >
                <span style={{ color: '#818CF8' }}>var</span> req = sdk.
                <span style={{ color: '#38BDF8' }}>parse</span>(OPENAI_CHAT, json);
                <br />
                <span style={{ color: '#818CF8' }}>var</span> out = sdk.
                <span style={{ color: '#34D399' }}>encodeResponse</span>(ANTHROPIC, res);
              </div>
            </div>
          </SlamIn>
        </div>
      )}

      <FlashBang triggerFrame={0} color="#38BDF8" duration={10} peakOpacity={0.55} />
    </AbsoluteFill>
  );
};
