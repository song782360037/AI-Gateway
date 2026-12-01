import React from 'react';
import { AbsoluteFill, interpolate, spring, useCurrentFrame, useVideoConfig } from 'remotion';

export const ShockwaveRing: React.FC<{
  triggerFrame?: number;
  color?: string;
  maxScale?: number;
  duration?: number;
}> = ({ triggerFrame = 0, color = '#38BDF8', maxScale = 4.2, duration = 26 }) => {
  const frame = useCurrentFrame();
  const local = frame - triggerFrame;
  if (local < 0 || local > duration) return null;

  const progress = local / duration;
  const eased = 1 - Math.pow(1 - progress, 3);
  const scale = interpolate(eased, [0, 1], [0.15, maxScale]);
  const opacity = interpolate(progress, [0, 0.15, 1], [0.95, 0.85, 0]);
  const borderWidth = interpolate(progress, [0, 1], [14, 1.5]);

  return (
    <AbsoluteFill
      style={{
        alignItems: 'center',
        justifyContent: 'center',
        pointerEvents: 'none',
      }}
    >
      <div
        style={{
          width: 420,
          height: 420,
          borderRadius: '50%',
          border: `${borderWidth}px solid ${color}`,
          boxShadow: `0 0 60px ${color}, inset 0 0 40px ${color}`,
          transform: `scale(${scale})`,
          opacity,
        }}
      />
    </AbsoluteFill>
  );
};

export const FlashBang: React.FC<{
  triggerFrame?: number;
  color?: string;
  duration?: number;
  peakOpacity?: number;
}> = ({ triggerFrame = 0, color = '#FFFFFF', duration = 14, peakOpacity = 0.92 }) => {
  const frame = useCurrentFrame();
  const local = frame - triggerFrame;
  if (local < 0 || local > duration) return null;

  const opacity = interpolate(local, [0, 2, duration], [peakOpacity, peakOpacity * 0.85, 0], {
    extrapolateLeft: 'clamp',
    extrapolateRight: 'clamp',
  });

  return (
    <AbsoluteFill
      style={{
        backgroundColor: color,
        opacity,
        pointerEvents: 'none',
      }}
    />
  );
};

export const GlitchText: React.FC<{
  children: React.ReactNode;
  intensity?: number;
  style?: React.CSSProperties;
}> = ({ children, intensity = 1, style }) => {
  const frame = useCurrentFrame();
  const jitterX = Math.sin(frame * 19.7) * 5 * intensity;
  const jitterY = Math.cos(frame * 13.3) * 2 * intensity;

  return (
    <div style={{ position: 'relative', display: 'inline-block', ...style }}>
      <div
        style={{
          position: 'absolute',
          inset: 0,
          color: '#EF4444',
          transform: `translate(${-jitterX}px, ${jitterY}px)`,
          opacity: 0.65 * Math.min(1, intensity),
          pointerEvents: 'none',
        }}
      >
        {children}
      </div>
      <div
        style={{
          position: 'absolute',
          inset: 0,
          color: '#06B6D4',
          transform: `translate(${jitterX}px, ${-jitterY}px)`,
          opacity: 0.65 * Math.min(1, intensity),
          pointerEvents: 'none',
        }}
      >
        {children}
      </div>
      <div style={{ position: 'relative' }}>{children}</div>
    </div>
  );
};

export const SlamIn: React.FC<{
  children: React.ReactNode;
  delay?: number;
  fromScale?: number;
  style?: React.CSSProperties;
}> = ({ children, delay = 0, fromScale = 2.1, style }) => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const spr = spring({
    frame: frame - delay,
    fps,
    config: { damping: 14, stiffness: 220, mass: 0.7 },
  });

  const scale = interpolate(spr, [0, 1], [fromScale, 1]);
  const opacity = interpolate(frame - delay, [0, 4], [0, 1], {
    extrapolateLeft: 'clamp',
    extrapolateRight: 'clamp',
  });

  return (
    <div
      style={{
        transform: `scale(${scale})`,
        opacity,
        ...style,
      }}
    >
      {children}
    </div>
  );
};

export const getShakeTransform = (frame: number, active: boolean, magnitude = 10): string => {
  if (!active) return 'none';
  const x = Math.sin(frame * 47.3) * magnitude;
  const y = Math.cos(frame * 39.1) * magnitude;
  const r = Math.sin(frame * 29.7) * (magnitude * 0.08);
  return `translate(${x}px, ${y}px) rotate(${r}deg)`;
};
