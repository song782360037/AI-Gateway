import React from 'react';
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from 'remotion';
import { CyberBackground, FONT_MONO, FONT_SANS, getBeatPulse } from '../components/CyberBackground';
import { FlashBang, getShakeTransform, ShockwaveRing, SlamIn } from '../components/Effects';
import { GatewayLogo } from '../components/GatewayLogo';

const HYPE_CARDS = [
  {
    big: '4 大协议',
    sub: 'OpenAI Chat · Responses · Anthropic · Gemini',
    color: '#38BDF8',
  },
  {
    big: '0 依赖 SDK',
    sub: 'ai-gateway-sdk · 独立嵌入任意 Java 21+ 项目',
    color: '#A855F7',
  },
  {
    big: '100% 响应式',
    sub: 'Spring Boot WebFlux + Reactor Sinks 零阻塞全链路',
    color: '#10B981',
  },
  {
    big: '$ docker compose up -d',
    sub: '一条命令 · 全栈一键部署 · 立即起飞',
    color: '#FACC15',
    isCode: true,
  },
];

export const Act7Finale: React.FC = () => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const beat = getBeatPulse(frame);

  // Frames 0..59: Rapid-fire 4-beat hype slams (15 frames per beat, synced to audio!)
  const isMontage = frame < 60;
  const cardIndex = Math.min(3, Math.floor(frame / 15));
  const localBeatFrame = frame % 15;

  // Frames 60..120 (34s..36s): Grand Final Lockup!
  const finalFrame = frame - 60;
  const finalShake = finalFrame >= 0 && finalFrame < 12;
  const finalFadeOut = interpolate(frame, [106, 120], [0, 1], {
    extrapolateLeft: 'clamp',
    extrapolateRight: 'clamp',
  });

  if (isMontage) {
    const card = HYPE_CARDS[cardIndex];
    const spr = spring({
      frame: localBeatFrame,
      fps,
      config: { damping: 12, stiffness: 300, mass: 0.6 },
    });
    const scale = interpolate(spr, [0, 1], [2.2, 1]);

    return (
      <AbsoluteFill style={{ transform: getShakeTransform(frame, localBeatFrame < 5, 11) }}>
        <CyberBackground mode="finale" warpSpeed={3.2} />
        <ShockwaveRing
          triggerFrame={cardIndex * 15}
          color={card.color}
          maxScale={4.6}
          duration={15}
        />

        <AbsoluteFill
          style={{
            alignItems: 'center',
            justifyContent: 'center',
            flexDirection: 'column',
            textAlign: 'center',
            padding: '0 100px',
          }}
        >
          <div
            style={{
              transform: `scale(${scale})`,
              fontFamily: card.isCode ? FONT_MONO : FONT_SANS,
              fontSize: card.isCode ? 94 : 158,
              fontWeight: 900,
              color: card.color,
              textShadow: `0 0 60px ${card.color}, 0 0 120px ${card.color}88`,
              letterSpacing: card.isCode ? 2 : 6,
              padding: card.isCode ? '22px 54px' : 0,
              background: card.isCode ? 'rgba(2, 6, 23, 0.88)' : 'transparent',
              border: card.isCode ? `3px solid ${card.color}` : 'none',
              borderRadius: card.isCode ? 20 : 0,
            }}
          >
            {card.big}
          </div>
          <div
            style={{
              fontFamily: FONT_SANS,
              fontSize: 38,
              fontWeight: 800,
              color: '#F8FAFC',
              marginTop: 28,
              letterSpacing: 4,
              textShadow: '0 4px 24px rgba(0,0,0,0.9)',
            }}
          >
            {card.sub}
          </div>
        </AbsoluteFill>

        <FlashBang
          triggerFrame={cardIndex * 15}
          color={card.color}
          duration={7}
          peakOpacity={0.48}
        />
      </AbsoluteFill>
    );
  }

  // Grand Final Lockup (Frames 60..120)
  return (
    <AbsoluteFill style={{ transform: getShakeTransform(frame, finalShake, 14) }}>
      <CyberBackground mode="finale" warpSpeed={1.4} />
      <ShockwaveRing triggerFrame={60} color="#38BDF8" maxScale={5.5} duration={34} />
      <ShockwaveRing triggerFrame={66} color="#A855F7" maxScale={4.8} duration={30} />

      <AbsoluteFill
        style={{
          alignItems: 'center',
          justifyContent: 'center',
          flexDirection: 'column',
          gap: 20,
        }}
      >
        <SlamIn delay={60} fromScale={2.4}>
          <GatewayLogo size={235} showRings />
        </SlamIn>

        <SlamIn delay={64} fromScale={2.0}>
          <div
            style={{
              fontFamily: FONT_SANS,
              fontSize: 148,
              fontWeight: 900,
              lineHeight: 1.0,
              letterSpacing: 10,
              background:
                'linear-gradient(180deg, #FFFFFF 0%, #BAE6FD 45%, #38BDF8 78%, #A855F7 100%)',
              WebkitBackgroundClip: 'text',
              WebkitTextFillColor: 'transparent',
              filter: `drop-shadow(0 0 ${28 + beat * 18}px rgba(56, 189, 248, 0.9))`,
              marginTop: 6,
            }}
          >
            AI GATEWAY
          </div>
        </SlamIn>

        <SlamIn delay={70} fromScale={1.5}>
          <div
            style={{
              fontFamily: FONT_SANS,
              fontSize: 50,
              fontWeight: 900,
              color: '#F8FAFC',
              letterSpacing: 14,
              textShadow: '0 0 36px rgba(56, 189, 248, 0.9)',
            }}
          >
            统 御 万 模 · 极 速 无 界
          </div>
        </SlamIn>

        <SlamIn delay={78} fromScale={1.2}>
          <div
            style={{
              display: 'flex',
              gap: 18,
              marginTop: 22,
              fontFamily: FONT_MONO,
              fontSize: 20,
              fontWeight: 700,
              color: '#BAE6FD',
            }}
          >
            {['Java 21', 'Spring Boot WebFlux', 'Vue 3', 'Docker Ready', 'MIT Open Source'].map(
              (tag, idx) => (
                <span
                  key={idx}
                  style={{
                    padding: '10px 22px',
                    borderRadius: 999,
                    background: 'rgba(15, 23, 42, 0.82)',
                    border: '1.5px solid rgba(56, 189, 248, 0.65)',
                    boxShadow: '0 0 22px rgba(56, 189, 248, 0.25)',
                  }}
                >
                  {tag}
                </span>
              )
            )}
          </div>
        </SlamIn>
      </AbsoluteFill>

      <FlashBang triggerFrame={60} color="#FFFFFF" duration={14} peakOpacity={0.95} />

      {/* Clean Cinema Fade Out at very end */}
      {finalFadeOut > 0 && (
        <AbsoluteFill
          style={{
            backgroundColor: '#02040A',
            opacity: finalFadeOut,
            pointerEvents: 'none',
          }}
        />
      )}
    </AbsoluteFill>
  );
};
