import React from 'react';
import { useCurrentFrame } from 'remotion';
import { getBeatPulse } from './CyberBackground';

export const GatewayLogo: React.FC<{
  size?: number;
  showRings?: boolean;
}> = ({ size = 210, showRings = true }) => {
  const frame = useCurrentFrame();
  const beat = getBeatPulse(frame);

  return (
    <div
      style={{
        position: 'relative',
        width: size,
        height: size,
        display: 'flex',
        alignItems: 'center',
        justifyContent: 'center',
      }}
    >
      {/* Ambient reactor aura */}
      <div
        style={{
          position: 'absolute',
          width: size * 1.9,
          height: size * 1.9,
          borderRadius: '50%',
          background:
            'radial-gradient(circle, rgba(56,189,248,0.45) 0%, rgba(37,99,235,0.22) 40%, transparent 72%)',
          transform: `scale(${1 + beat * 0.16})`,
        }}
      />

      {/* Orbital Energy Rings */}
      {showRings && (
        <svg
          width={size * 1.85}
          height={size * 1.85}
          viewBox="0 0 360 360"
          style={{
            position: 'absolute',
            pointerEvents: 'none',
          }}
        >
          <defs>
            <linearGradient id="ringGrad1" x1="0%" y1="0%" x2="100%" y2="100%">
              <stop offset="0%" stopColor="#38BDF8" />
              <stop offset="50%" stopColor="#3B82F6" />
              <stop offset="100%" stopColor="#A855F7" />
            </linearGradient>
          </defs>
          <g transform={`rotate(${frame * 1.8} 180 180)`}>
            <circle
              cx="180"
              cy="180"
              r="158"
              fill="none"
              stroke="url(#ringGrad1)"
              strokeWidth="2.5"
              strokeDasharray="65 24 18 24"
              opacity="0.75"
            />
          </g>
          <g transform={`rotate(${-frame * 2.6} 180 180)`}>
            <circle
              cx="180"
              cy="180"
              r="136"
              fill="none"
              stroke="#38BDF8"
              strokeWidth="2"
              strokeDasharray="16 14"
              opacity="0.55"
            />
          </g>
          <g transform={`rotate(${frame * 3.4} 180 180)`}>
            <circle cx="180" cy="22" r="5" fill="#38BDF8" />
            <circle cx="180" cy="338" r="4" fill="#A855F7" />
          </g>
        </svg>
      )}

      {/* Main Hexagonal AI Gateway Emblem */}
      <svg
        width={size}
        height={size}
        viewBox="0 0 200 200"
        style={{
          filter: 'drop-shadow(0 0 28px rgba(56, 189, 248, 0.75))',
          transform: `scale(${1 + beat * 0.04})`,
        }}
      >
        <defs>
          <linearGradient id="hexFill" x1="0%" y1="0%" x2="100%" y2="100%">
            <stop offset="0%" stopColor="#1D4ED8" />
            <stop offset="50%" stopColor="#2563EB" />
            <stop offset="100%" stopColor="#06B6D4" />
          </linearGradient>
          <linearGradient id="hexStroke" x1="0%" y1="0%" x2="100%" y2="100%">
            <stop offset="0%" stopColor="#BAE6FD" />
            <stop offset="50%" stopColor="#38BDF8" />
            <stop offset="100%" stopColor="#C084FC" />
          </linearGradient>
          <linearGradient id="gateCore" x1="0%" y1="0%" x2="0%" y2="100%">
            <stop offset="0%" stopColor="#FFFFFF" />
            <stop offset="100%" stopColor="#7DD3FC" />
          </linearGradient>
        </defs>

        {/* Outer Hex Shell */}
        <polygon
          points="100,10 182,55 182,145 100,190 18,145 18,55"
          fill="rgba(15, 23, 42, 0.88)"
          stroke="url(#hexStroke)"
          strokeWidth="5"
        />
        {/* Inner Glowing Hex */}
        <polygon
          points="100,24 169,62 169,138 100,176 31,138 31,62"
          fill="url(#hexFill)"
          opacity="0.95"
        />
        {/* Gateway Portal + Routing Arrows Motif */}
        <path
          d="M 65 142 L 65 78 C 65 56 135 56 135 78 L 135 142 L 116 142 L 116 84 C 116 74 84 74 84 84 L 84 142 Z"
          fill="url(#gateCore)"
        />
        {/* Central Energy Beam / Spark */}
        <rect x="94" y="96" width="12" height="46" rx="6" fill="#0F172A" opacity="0.65" />
        <polygon points="100,82 110,102 100,97 90,102" fill="#FFFFFF" />
        {/* 4 corner protocol nodes */}
        <circle cx="52" cy="70" r="4.5" fill="#E0F2FE" />
        <circle cx="148" cy="70" r="4.5" fill="#E0F2FE" />
        <circle cx="52" cy="130" r="4.5" fill="#38BDF8" />
        <circle cx="148" cy="130" r="4.5" fill="#38BDF8" />
      </svg>
    </div>
  );
};
