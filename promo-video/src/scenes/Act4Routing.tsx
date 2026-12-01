import React from 'react';
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from 'remotion';
import { CyberBackground, FONT_MONO, FONT_SANS, getBeatPulse } from '../components/CyberBackground';
import { FlashBang, getShakeTransform, ShockwaveRing, SlamIn } from '../components/Effects';

export const Act4Routing: React.FC = () => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const beat = getBeatPulse(frame);

  // Timeline inside Act 4 (frames 0..180 = 16s..22s):
  // 0..59: Normal flow -> SMART_SCORE routes to Provider-01
  // 60..77 (18.0s): BOOM! Provider-01 hits HTTP 503 -> CIRCUIT BREAKER OPEN!
  // 78..180 (18.6s): INSTANT AUTO-FAILOVER to Provider-02 -> 0ms recovery!
  const isFailure = frame >= 60;
  const isRecovered = frame >= 78;
  const shakeActive = frame >= 60 && frame <= 74;

  const dashOffset = -frame * 18;
  const failoverFlash = frame >= 78 && frame < 88;

  const statusText = !isFailure
    ? 'SMART_SCORE 最优路径路由中...'
    : !isRecovered
      ? '💥 检测到上游 503 · 触发 Provider+Model 级熔断！'
      : '⚡ AUTO FAILOVER 已切换至备用节点 · 业务零感知！';

  const statusColor = !isFailure ? '#38BDF8' : !isRecovered ? '#EF4444' : '#10B981';

  return (
    <AbsoluteFill style={{ transform: getShakeTransform(frame, shakeActive, 13) }}>
      <CyberBackground mode={!isFailure || isRecovered ? 'hero' : 'chaos'} warpSpeed={1.9} />
      <ShockwaveRing triggerFrame={0} color="#38BDF8" maxScale={4.2} duration={24} />
      <ShockwaveRing triggerFrame={60} color="#EF4444" maxScale={3.5} duration={22} />
      <ShockwaveRing triggerFrame={78} color="#10B981" maxScale={4.6} duration={28} />

      {/* Header */}
      <div
        style={{
          position: 'absolute',
          top: 52,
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
            IMMORTAL ROUTING &amp; SELF-HEALING ENGINE
          </div>
          <div
            style={{
              fontFamily: FONT_SANS,
              fontSize: 68,
              fontWeight: 900,
              color: '#FFFFFF',
              textShadow: '0 0 36px rgba(56, 189, 248, 0.75)',
              letterSpacing: 3,
            }}
          >
            智能评分路由 · <span style={{ color: '#10B981' }}>毫秒级熔断自愈</span>
          </div>
        </SlamIn>
      </div>

      {/* Live Status Alert Banner */}
      <div
        style={{
          position: 'absolute',
          top: 215,
          left: 0,
          right: 0,
          display: 'flex',
          justifyContent: 'center',
        }}
      >
        <div
          style={{
            fontFamily: FONT_SANS,
            fontSize: 28,
            fontWeight: 800,
            color: '#FFFFFF',
            background: `${statusColor}28`,
            border: `2px solid ${statusColor}`,
            boxShadow: `0 0 35px ${statusColor}66`,
            padding: '12px 38px',
            borderRadius: 999,
            letterSpacing: 2,
          }}
        >
          {statusText}
        </div>
      </div>

      {/* SVG Tactical Energy Routing Diagram */}
      <svg
        width="1920"
        height="1080"
        style={{ position: 'absolute', inset: 0, pointerEvents: 'none' }}
      >
        <defs>
          <filter id="routeGlow" filterUnits="userSpaceOnUse" x="0" y="0" width="1920" height="1080">
            <feGaussianBlur stdDeviation="5" result="blur" />
            <feMerge>
              <feMergeNode in="blur" />
              <feMergeNode in="SourceGraphic" />
            </feMerge>
          </filter>
        </defs>

        {/* Client -> Smart Router */}
        <path
          d="M 460 540 L 720 540"
          fill="none"
          stroke="#38BDF8"
          strokeWidth="7"
          opacity="0.28"
        />
        <path
          d="M 460 540 L 720 540"
          fill="none"
          stroke="#38BDF8"
          strokeWidth="5"
          strokeDasharray="24 14"
          strokeDashoffset={dashOffset}
          filter="url(#routeGlow)"
        />

        {/* Smart Router -> Provider 01 (Primary) */}
        <path
          d="M 1140 540 C 1240 540, 1260 390, 1370 390"
          fill="none"
          stroke={isFailure ? '#EF4444' : '#38BDF8'}
          strokeWidth={isFailure ? '4' : '6'}
          strokeDasharray={isFailure ? '10 12' : '24 14'}
          strokeDashoffset={isFailure ? 0 : dashOffset}
          opacity={isFailure ? 0.45 : 1}
          filter="url(#routeGlow)"
        />

        {/* Smart Router -> Provider 02 (Failover Backup) */}
        <path
          d="M 1140 540 C 1240 540, 1260 565, 1370 565"
          fill="none"
          stroke={isRecovered ? '#10B981' : '#475569'}
          strokeWidth={isRecovered ? '8' : '3'}
          strokeDasharray={isRecovered ? '26 14' : '8 10'}
          strokeDashoffset={isRecovered ? dashOffset * 1.4 : 0}
          opacity={isRecovered ? 1 : 0.45}
          filter={isRecovered ? 'url(#routeGlow)' : undefined}
        />

        {/* Smart Router -> Provider 03 (Standby) */}
        <path
          d="M 1140 540 C 1240 540, 1260 735, 1370 735"
          fill="none"
          stroke="#64748B"
          strokeWidth="2.5"
          strokeDasharray="8 10"
          opacity="0.4"
        />
      </svg>

      {/* Left: Incoming Request Card */}
      <div
        style={{
          position: 'absolute',
          left: 85,
          top: 430,
          width: 375,
          padding: '24px 26px',
          borderRadius: 16,
          background: 'rgba(15, 23, 42, 0.92)',
          border: '2px solid #38BDF8',
          boxShadow: '0 0 36px rgba(56, 189, 248, 0.35)',
        }}
      >
        <div
          style={{
            fontFamily: FONT_MONO,
            fontSize: 15,
            fontWeight: 800,
            color: '#38BDF8',
            letterSpacing: 2,
          }}
        >
          INCOMING TRAFFIC
        </div>
        <div
          style={{
            fontFamily: FONT_MONO,
            fontSize: 22,
            color: '#F8FAFC',
            marginTop: 12,
            lineHeight: 1.6,
          }}
        >
          model: <span style={{ color: '#FACC15', fontWeight: 800 }}>&quot;auto:coding&quot;</span>
          <br />
          match: <span style={{ color: '#38BDF8' }}>EXACT / GLOB / REGEX</span>
          <br />
          stream: <span style={{ color: '#34D399' }}>true</span>
        </div>
      </div>

      {/* Center: SMART_SCORE Routing Engine */}
      <div
        style={{
          position: 'absolute',
          left: 720,
          top: 395,
          width: 420,
          padding: '28px 30px',
          borderRadius: 20,
          background:
            'linear-gradient(160deg, rgba(30, 58, 138, 0.92) 0%, rgba(15, 23, 42, 0.96) 100%)',
          border: `2.5px solid ${isRecovered ? '#10B981' : isFailure ? '#EF4444' : '#38BDF8'}`,
          boxShadow: `0 0 55px ${isRecovered ? '#10B98166' : isFailure ? '#EF444466' : '#38BDF866'}`,
          transform: `scale(${1 + beat * 0.03})`,
        }}
      >
        <div
          style={{
            fontFamily: FONT_MONO,
            fontSize: 16,
            fontWeight: 800,
            color: '#7DD3FC',
            letterSpacing: 3,
          }}
        >
          ROUTING SNAPSHOT ENGINE
        </div>
        <div
          style={{
            fontFamily: FONT_SANS,
            fontSize: 34,
            fontWeight: 900,
            color: '#FFFFFF',
            marginTop: 6,
          }}
        >
          SMART_SCORE 引擎
        </div>
        <div
          style={{
            display: 'flex',
            flexDirection: 'column',
            gap: 10,
            marginTop: 18,
            fontFamily: FONT_SANS,
            fontSize: 18,
            color: '#E2E8F0',
          }}
        >
          <div>⚡ 原子快照热切换 · 配置秒生效</div>
          <div>🎯 候选模型实时动态评分排序</div>
          <div>🛡️ 失败自动重试 + 熔断隔离跳过</div>
        </div>
      </div>

      {/* Right: 3 Upstream Provider Nodes */}
      {/* Provider 01 */}
      <div
        style={{
          position: 'absolute',
          left: 1370,
          top: 322,
          width: 460,
          padding: '20px 24px',
          borderRadius: 14,
          background: isFailure ? 'rgba(69, 10, 10, 0.92)' : 'rgba(15, 23, 42, 0.9)',
          border: `2px solid ${isFailure ? '#EF4444' : '#38BDF8'}`,
          boxShadow: isFailure
            ? '0 0 42px rgba(239, 68, 68, 0.7)'
            : '0 0 28px rgba(56, 189, 248, 0.35)',
        }}
      >
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <span style={{ fontFamily: FONT_MONO, fontSize: 22, fontWeight: 900, color: '#FFF' }}>
            Provider-01 · Primary
          </span>
          <span
            style={{
              fontFamily: FONT_MONO,
              fontSize: 15,
              fontWeight: 900,
              padding: '4px 12px',
              borderRadius: 6,
              background: isFailure ? '#DC2626' : '#0284C7',
              color: '#FFF',
            }}
          >
            {isFailure ? 'CIRCUIT OPEN 503' : 'SCORE 98 · ACTIVE'}
          </span>
        </div>
        <div
          style={{
            fontFamily: FONT_SANS,
            fontSize: 16,
            color: isFailure ? '#FCA5A5' : '#94A3B8',
            marginTop: 8,
          }}
        >
          {isFailure ? '❌ 上游节点异常，已自动隔离熔断跳过' : 'OpenAI Responses · 优先级 P1'}
        </div>
      </div>

      {/* Provider 02 (Hero Failover Target) */}
      <div
        style={{
          position: 'absolute',
          left: 1370,
          top: 495,
          width: 460,
          padding: '20px 24px',
          borderRadius: 14,
          background: isRecovered ? 'rgba(6, 78, 59, 0.92)' : 'rgba(15, 23, 42, 0.82)',
          border: `2.5px solid ${isRecovered ? '#10B981' : '#475569'}`,
          boxShadow: isRecovered ? '0 0 50px rgba(16, 185, 129, 0.75)' : 'none',
          transform: isRecovered ? `scale(${1.04 + beat * 0.03})` : 'scale(1)',
        }}
      >
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <span style={{ fontFamily: FONT_MONO, fontSize: 22, fontWeight: 900, color: '#FFF' }}>
            Provider-02 · Backup
          </span>
          <span
            style={{
              fontFamily: FONT_MONO,
              fontSize: 15,
              fontWeight: 900,
              padding: '4px 12px',
              borderRadius: 6,
              background: isRecovered ? '#059669' : '#334155',
              color: '#FFF',
            }}
          >
            {isRecovered ? '⚡ FAILOVER 200 OK' : 'SCORE 94 · READY'}
          </span>
        </div>
        <div
          style={{
            fontFamily: FONT_SANS,
            fontSize: 16,
            color: isRecovered ? '#A7F3D0' : '#94A3B8',
            marginTop: 8,
          }}
        >
          {isRecovered
            ? '✅ 无损接管流式响应 · 跨协议翻译自动生效'
            : 'Anthropic Messages · 优先级 P2'}
        </div>
      </div>

      {/* Provider 03 */}
      <div
        style={{
          position: 'absolute',
          left: 1370,
          top: 668,
          width: 460,
          padding: '20px 24px',
          borderRadius: 14,
          background: 'rgba(15, 23, 42, 0.75)',
          border: '1.5px solid #475569',
          opacity: 0.78,
        }}
      >
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <span style={{ fontFamily: FONT_MONO, fontSize: 22, fontWeight: 900, color: '#E2E8F0' }}>
            Provider-03 · Standby
          </span>
          <span
            style={{
              fontFamily: FONT_MONO,
              fontSize: 15,
              fontWeight: 800,
              padding: '4px 12px',
              borderRadius: 6,
              background: '#334155',
              color: '#CBD5E1',
            }}
          >
            SCORE 89 · STANDBY
          </span>
        </div>
        <div style={{ fontFamily: FONT_SANS, fontSize: 16, color: '#94A3B8', marginTop: 8 }}>
          Google Gemini · 优先级 P3
        </div>
      </div>

      {/* Bottom Governance & Async Telemetry Strip */}
      <div
        style={{
          position: 'absolute',
          left: 95,
          right: 95,
          bottom: 58,
          display: 'flex',
          justifyContent: 'space-between',
          gap: 24,
        }}
      >
        {[
          { k: '0 停机热更新', v: 'DB → 运行时快照原子交换', c: '#38BDF8' },
          { k: 'Reactor Sinks', v: '异步批量落库 · 0 阻塞统计', c: '#A855F7' },
          { k: 'Prometheus 监控', v: 'Actuator + 全维度治理指标', c: '#10B981' },
        ].map((item, idx) => {
          const delay = 22 + idx * 10;
          const spr = spring({ frame: frame - delay, fps, config: { damping: 14, stiffness: 220 } });
          return (
            <div
              key={idx}
              style={{
                flex: 1,
                padding: '18px 26px',
                borderRadius: 14,
                background: 'rgba(10, 18, 36, 0.88)',
                border: `1.5px solid ${item.c}99`,
                boxShadow: `0 0 24px ${item.c}30`,
                transform: `translateY(${interpolate(spr, [0, 1], [50, 0])}px)`,
                opacity: interpolate(frame - delay, [0, 6], [0, 1], {
                  extrapolateLeft: 'clamp',
                  extrapolateRight: 'clamp',
                }),
              }}
            >
              <div style={{ fontFamily: FONT_SANS, fontSize: 24, fontWeight: 900, color: item.c }}>
                {item.k}
              </div>
              <div style={{ fontFamily: FONT_SANS, fontSize: 18, color: '#E2E8F0', marginTop: 4 }}>
                {item.v}
              </div>
            </div>
          );
        })}
      </div>

      <FlashBang triggerFrame={0} color="#38BDF8" duration={10} peakOpacity={0.5} />
      <FlashBang triggerFrame={60} color="#EF4444" duration={10} peakOpacity={0.48} />
      {failoverFlash && (
        <FlashBang triggerFrame={78} color="#10B981" duration={10} peakOpacity={0.52} />
      )}
    </AbsoluteFill>
  );
};
