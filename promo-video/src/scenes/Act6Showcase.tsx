import React from 'react';
import {
  AbsoluteFill,
  Img,
  interpolate,
  spring,
  staticFile,
  useCurrentFrame,
  useVideoConfig,
} from 'remotion';
import { CyberBackground, FONT_MONO, FONT_SANS } from '../components/CyberBackground';
import { FlashBang, ShockwaveRing } from '../components/Effects';

const SLIDES = [
  {
    file: 'screenshots/dashboard.png',
    tag: '01 / REAL-TIME DASHBOARD',
    title: '上帝视角 · 全景数据仪表盘',
    desc: '请求量 · Token · 费用 · 缓存命中率 · 成功率实时跃动',
    accent: '#38BDF8',
    rotYStart: -18,
    rotYEnd: 6,
  },
  {
    file: 'screenshots/providers.png',
    tag: '02 / PROVIDER ORCHESTRATION',
    title: '多通道接入 · 拖拽排序可视化路由',
    desc: '一键测试连通性 · 动态启停 · 展开维护精确/通配符/正则规则',
    accent: '#818CF8',
    rotYStart: 18,
    rotYEnd: -6,
  },
  {
    file: 'screenshots/trace.png',
    tag: '03 / FULL-CHAIN OBSERVABILITY',
    title: '全链路请求追踪 · 治理细节纤毫毕现',
    desc: '鉴权 · 路由 · 重试 · Failover · 熔断跳过 · 耗时一步定位',
    accent: '#22D3EE',
    rotYStart: -15,
    rotYEnd: 7,
  },
  {
    file: 'screenshots/home.png',
    tag: '04 / OUT-OF-THE-BOX CONSOLE',
    title: 'Vue 3 + Element Plus · Maven 一体化打包',
    desc: '开箱即用的现代化控制台 · 零额外前端部署成本',
    accent: '#A855F7',
    rotYStart: 14,
    rotYEnd: 0,
  },
];

const SLIDE_LEN = 45; // 45 frames = 1.5s per slide (4 slides = 180 frames = 6s)

export const Act6Showcase: React.FC = () => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();

  const slideIndex = Math.min(SLIDES.length - 1, Math.floor(frame / SLIDE_LEN));
  const localFrame = frame - slideIndex * SLIDE_LEN;
  const slide = SLIDES[slideIndex];

  const enterSpr = spring({
    frame: localFrame,
    fps,
    config: { damping: 14, stiffness: 190, mass: 0.8 },
  });

  const rotY = interpolate(localFrame, [0, SLIDE_LEN], [slide.rotYStart, slide.rotYEnd]);
  const rotX = interpolate(enterSpr, [0, 1], [14, 3]);
  const scale = interpolate(enterSpr, [0, 1], [0.76, 1.0]) + (localFrame / SLIDE_LEN) * 0.05;
  const translateY = interpolate(enterSpr, [0, 1], [80, 0]);
  const opacity = interpolate(localFrame, [0, 5, SLIDE_LEN - 4, SLIDE_LEN], [0, 1, 1, 0.85], {
    extrapolateLeft: 'clamp',
    extrapolateRight: 'clamp',
  });

  // Dramatic white-out build right at end (frames 164..180)
  const finaleRise = interpolate(frame, [164, 179], [0, 0.85], {
    extrapolateLeft: 'clamp',
    extrapolateRight: 'clamp',
  });

  return (
    <AbsoluteFill>
      <CyberBackground mode="hero" warpSpeed={2.1} />
      <ShockwaveRing
        triggerFrame={slideIndex * SLIDE_LEN}
        color={slide.accent}
        maxScale={4.0}
        duration={22}
      />

      {/* Top Floating Tag + Title */}
      <div
        style={{
          position: 'absolute',
          top: 44,
          left: 0,
          right: 0,
          textAlign: 'center',
          zIndex: 10,
        }}
      >
        <div
          style={{
            display: 'inline-block',
            fontFamily: FONT_MONO,
            fontSize: 18,
            fontWeight: 900,
            letterSpacing: 5,
            color: slide.accent,
            padding: '5px 20px',
            border: `1.5px solid ${slide.accent}99`,
            borderRadius: 999,
            background: 'rgba(15, 23, 42, 0.82)',
            marginBottom: 10,
          }}
        >
          {slide.tag}
        </div>
        <div
          style={{
            fontFamily: FONT_SANS,
            fontSize: 56,
            fontWeight: 900,
            color: '#FFFFFF',
            textShadow: `0 0 32px ${slide.accent}99`,
            letterSpacing: 3,
          }}
        >
          {slide.title}
        </div>
      </div>

      {/* 3D Perspective Browser Frame with REAL Screenshot */}
      <AbsoluteFill
        style={{
          alignItems: 'center',
          justifyContent: 'center',
          paddingTop: 72,
          perspective: 1500,
        }}
      >
        <div
          style={{
            width: 1460,
            borderRadius: 20,
            overflow: 'hidden',
            background: '#0F172A',
            border: `2.5px solid ${slide.accent}`,
            boxShadow: `0 35px 95px rgba(0, 0, 0, 0.85), 0 0 65px ${slide.accent}66`,
            transform: `translateY(${translateY}px) rotateY(${rotY}deg) rotateX(${rotX}deg) scale(${scale})`,
            opacity,
          }}
        >
          {/* Sleek Browser Chrome Header */}
          <div
            style={{
              height: 40,
              background: 'linear-gradient(90deg, #0F172A 0%, #1E293B 100%)',
              display: 'flex',
              alignItems: 'center',
              padding: '0 18px',
              gap: 10,
              borderBottom: '1px solid rgba(148, 163, 184, 0.25)',
            }}
          >
            <div style={{ width: 12, height: 12, borderRadius: '50%', background: '#EF4444' }} />
            <div style={{ width: 12, height: 12, borderRadius: '50%', background: '#F59E0B' }} />
            <div style={{ width: 12, height: 12, borderRadius: '50%', background: '#10B981' }} />
            <div
              style={{
                marginLeft: 18,
                fontFamily: FONT_MONO,
                fontSize: 14,
                color: '#94A3B8',
                background: 'rgba(2, 6, 23, 0.7)',
                padding: '4px 18px',
                borderRadius: 6,
              }}
            >
              https://ai-gateway.internal:8080/console
            </div>
            <div
              style={{
                marginLeft: 'auto',
                fontFamily: FONT_MONO,
                fontSize: 13,
                color: '#34D399',
                fontWeight: 700,
              }}
            >
              ● LIVE PRODUCTION UI
            </div>
          </div>

          {/* Actual Screenshot */}
          <div style={{ width: '100%', height: 675, background: '#F8FAFC', overflow: 'hidden' }}>
            <Img
              src={staticFile(slide.file)}
              style={{
                width: '100%',
                height: '100%',
                objectFit: 'cover',
                objectPosition: 'top center',
              }}
            />
          </div>
        </div>
      </AbsoluteFill>

      {/* Bottom Floating Description Pill */}
      <div
        style={{
          position: 'absolute',
          bottom: 44,
          left: 0,
          right: 0,
          display: 'flex',
          justifyContent: 'center',
          zIndex: 10,
        }}
      >
        <div
          style={{
            fontFamily: FONT_SANS,
            fontSize: 26,
            fontWeight: 700,
            color: '#F8FAFC',
            background: 'rgba(2, 6, 23, 0.88)',
            border: `1.5px solid ${slide.accent}AA`,
            boxShadow: `0 0 32px ${slide.accent}44`,
            padding: '12px 42px',
            borderRadius: 999,
            letterSpacing: 1.5,
          }}
        >
          {slide.desc}
        </div>
      </div>

      {/* Per-slide crisp flash */}
      <FlashBang
        triggerFrame={slideIndex * SLIDE_LEN}
        color={slide.accent}
        duration={8}
        peakOpacity={0.35}
      />

      {/* Rising glow into Act 7 Finale */}
      {finaleRise > 0 && (
        <AbsoluteFill
          style={{
            background: `radial-gradient(circle, rgba(255,255,255,${finaleRise}) 0%, rgba(56,189,248,${finaleRise * 0.7}) 100%)`,
            pointerEvents: 'none',
          }}
        />
      )}
    </AbsoluteFill>
  );
};
