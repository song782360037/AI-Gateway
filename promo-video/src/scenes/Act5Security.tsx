import React from 'react';
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from 'remotion';
import { CyberBackground, FONT_MONO, FONT_SANS, getBeatPulse } from '../components/CyberBackground';
import { FlashBang, ShockwaveRing, SlamIn } from '../components/Effects';

const SHIELDS = [
  {
    delay: 14,
    badge: 'LAYER 1 · API GATE',
    title: 'API Key 铁壁鉴权',
    color: '#10B981',
    icon: '🔑',
    items: [
      'ak- 前缀密钥 · SHA-256 哈希落库',
      '兼容 Bearer & X-Api-Key 双格式',
      'RPM / 小时 / 每日 / 累计四维限流',
    ],
  },
  {
    delay: 36,
    badge: 'CRYPTO VAULT',
    title: 'AES-256-GCM 密文金库',
    color: '#38BDF8',
    icon: '🔐',
    items: [
      '上游 Provider 密钥全密文加密存储',
      '新生成 Key 仅一次性明文展示',
      '彻底杜绝密钥硬编码与明文泄漏',
    ],
  },
  {
    delay: 58,
    badge: 'LAYER 2 · ADMIN SHIELD',
    title: '企业级后台防线',
    color: '#A855F7',
    icon: '🛡️',
    items: [
      'HttpOnly Cookie + 数据库会话哈希',
      '全量写操作 CSRF Cookie/Header 校验',
      '敏感操作自动吊销其他活跃会话',
    ],
  },
];

export const Act5Security: React.FC = () => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const beat = getBeatPulse(frame);

  // Laser scan line sweeping vertically
  const scanY = ((frame * 14) % 1080);

  return (
    <AbsoluteFill>
      <CyberBackground mode="security" warpSpeed={1.5} />
      <ShockwaveRing triggerFrame={0} color="#10B981" maxScale={4.5} duration={24} />

      {/* Giant Rotating Holographic Hex Shield Watermark */}
      <AbsoluteFill
        style={{
          alignItems: 'center',
          justifyContent: 'center',
          pointerEvents: 'none',
          opacity: 0.24,
        }}
      >
        <svg width="780" height="780" viewBox="0 0 400 400">
          <g transform={`rotate(${frame * 1.1} 200 200)`}>
            <polygon
              points="200,15 360,108 360,292 200,385 40,292 40,108"
              fill="none"
              stroke="#10B981"
              strokeWidth="3"
              strokeDasharray="24 12"
            />
          </g>
          <g transform={`rotate(${-frame * 1.7} 200 200)`}>
            <circle
              cx="200"
              cy="200"
              r="142"
              fill="none"
              stroke="#38BDF8"
              strokeWidth="2.5"
              strokeDasharray="48 18 10 18"
            />
          </g>
          <g transform={`scale(${1 + beat * 0.04})`} style={{ transformOrigin: '200px 200px' }}>
            <path
              d="M200 72 L290 112 L290 198 C290 264 250 306 200 330 C150 306 110 264 110 198 L110 112 Z"
              fill="rgba(16, 185, 129, 0.14)"
              stroke="#34D399"
              strokeWidth="4"
            />
          </g>
        </svg>
      </AbsoluteFill>

      {/* Horizontal Security Scan Laser */}
      <div
        style={{
          position: 'absolute',
          left: 0,
          right: 0,
          top: scanY,
          height: 4,
          background:
            'linear-gradient(90deg, transparent 0%, #10B981 30%, #A7F3D0 50%, #10B981 70%, transparent 100%)',
          boxShadow: '0 0 28px #10B981',
          opacity: 0.65,
          pointerEvents: 'none',
        }}
      />

      {/* Section Title */}
      <div
        style={{
          position: 'absolute',
          top: 64,
          left: 0,
          right: 0,
          textAlign: 'center',
        }}
      >
        <SlamIn delay={2} fromScale={1.9}>
          <div
            style={{
              fontFamily: FONT_MONO,
              fontSize: 20,
              fontWeight: 800,
              letterSpacing: 8,
              color: '#34D399',
              marginBottom: 10,
            }}
          >
            MILITARY-GRADE SECURITY FORTRESS
          </div>
          <div
            style={{
              fontFamily: FONT_SANS,
              fontSize: 74,
              fontWeight: 900,
              color: '#FFFFFF',
              textShadow: '0 0 38px rgba(16, 185, 129, 0.85)',
              letterSpacing: 4,
            }}
          >
            军工级双层堡垒 · <span style={{ color: '#34D399' }}>滴水不漏</span>
          </div>
        </SlamIn>
      </div>

      {/* 3 Armored Security Cards */}
      <div
        style={{
          position: 'absolute',
          left: 90,
          right: 90,
          top: 290,
          display: 'flex',
          gap: 34,
          alignItems: 'stretch',
        }}
      >
        {SHIELDS.map((card, idx) => {
          const spr = spring({
            frame: frame - card.delay,
            fps,
            config: { damping: 12, stiffness: 230, mass: 0.75 },
          });
          const scale = interpolate(spr, [0, 1], [1.65, 1]);
          const ty = interpolate(spr, [0, 1], [90, 0]);
          const op = interpolate(frame - card.delay, [0, 6], [0, 1], {
            extrapolateLeft: 'clamp',
            extrapolateRight: 'clamp',
          });

          return (
            <div
              key={idx}
              style={{
                flex: 1,
                transform: `translateY(${ty}px) scale(${scale})`,
                opacity: op,
                padding: '38px 34px',
                borderRadius: 22,
                background:
                  'linear-gradient(175deg, rgba(15, 23, 42, 0.94) 0%, rgba(2, 6, 23, 0.96) 100%)',
                border: `2.5px solid ${card.color}`,
                boxShadow: `0 0 46px ${card.color}40, inset 0 0 28px ${card.color}18`,
                display: 'flex',
                flexDirection: 'column',
                justifyContent: 'space-between',
                minHeight: 540,
              }}
            >
              <div>
                <div
                  style={{
                    display: 'inline-block',
                    fontFamily: FONT_MONO,
                    fontSize: 16,
                    fontWeight: 900,
                    color: '#020617',
                    background: card.color,
                    padding: '6px 16px',
                    borderRadius: 8,
                    letterSpacing: 2,
                  }}
                >
                  {card.badge}
                </div>
                <div
                  style={{
                    fontSize: 54,
                    marginTop: 22,
                    marginBottom: 12,
                  }}
                >
                  {card.icon}
                </div>
                <div
                  style={{
                    fontFamily: FONT_SANS,
                    fontSize: 38,
                    fontWeight: 900,
                    color: '#FFFFFF',
                    lineHeight: 1.2,
                  }}
                >
                  {card.title}
                </div>
                <div
                  style={{
                    height: 3,
                    width: 86,
                    background: card.color,
                    marginTop: 20,
                    marginBottom: 24,
                    borderRadius: 2,
                    boxShadow: `0 0 14px ${card.color}`,
                  }}
                />
                <div style={{ display: 'flex', flexDirection: 'column', gap: 18 }}>
                  {card.items.map((line, j) => (
                    <div
                      key={j}
                      style={{
                        fontFamily: FONT_SANS,
                        fontSize: 22,
                        color: '#E2E8F0',
                        lineHeight: 1.45,
                        display: 'flex',
                        alignItems: 'flex-start',
                        gap: 12,
                      }}
                    >
                      <span style={{ color: card.color, fontWeight: 900 }}>▸</span>
                      <span>{line}</span>
                    </div>
                  ))}
                </div>
              </div>

              <div
                style={{
                  fontFamily: FONT_MONO,
                  fontSize: 15,
                  color: card.color,
                  letterSpacing: 3,
                  borderTop: `1px solid ${card.color}40`,
                  paddingTop: 16,
                  fontWeight: 700,
                }}
              >
                STATUS: VERIFIED &amp; LOCKED ✓
              </div>
            </div>
          );
        })}
      </div>

      <FlashBang triggerFrame={0} color="#10B981" duration={10} peakOpacity={0.5} />
    </AbsoluteFill>
  );
};
