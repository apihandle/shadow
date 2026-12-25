"use client";
import dynamic from "next/dynamic";
import { useEffect, useRef, useState } from "react";
import {
  motion, useMotionValue, useReducedMotion, useScroll, useSpring, useTransform,
} from "framer-motion";

const Phone3D = dynamic(() => import("./Phone3D"), { ssr: false, loading: () => null });

function webglOk(): boolean {
  try {
    const c = document.createElement("canvas");
    return Boolean(c.getContext("webgl2") ?? c.getContext("webgl"));
  } catch { return false; }
}

/** Lightweight 2D canvas waveform for the CSS fallback phone. */
function FallbackWaveform() {
  const ref = useRef<HTMLCanvasElement>(null);
  useEffect(() => {
    const canvas = ref.current;
    const ctx = canvas?.getContext("2d");
    if (!canvas || !ctx) return;
    let raf = 0;
    const draw = (ms: number) => {
      const t = ms / 1000, W = canvas.width, H = canvas.height, cy = H / 2;
      ctx.clearRect(0, 0, W, H);
      for (let i = 0; i < 36; i++) {
        const p = i / 35, env = Math.sin(p * Math.PI) ** 1.2;
        const h = 8 + env * 92 * Math.abs(Math.sin(t * 2.6 + i * 0.55));
        ctx.fillStyle = "rgba(228,228,231,.85)";
        ctx.beginPath();
        ctx.roundRect(8 + p * (W - 16) - 2, cy - h / 2, 4, h, 2);
        ctx.fill();
      }
      raf = requestAnimationFrame(draw);
    };
    raf = requestAnimationFrame(draw);
    return () => cancelAnimationFrame(raf);
  }, []);
  return <canvas ref={ref} width={200} height={150} aria-hidden />;
}

const chipIcon = {
  chip: (
    <svg width="26" height="26" viewBox="0 0 24 24" fill="none" aria-hidden>
      <defs><linearGradient id="cg" x1="0" y1="0" x2="1" y2="1">
        <stop offset="0" stopColor="#fafafa" /><stop offset="1" stopColor="#71717a" />
      </linearGradient></defs>
      <rect x="7" y="7" width="10" height="10" rx="2" stroke="url(#cg)" strokeWidth="1.6" />
      <rect x="10.2" y="10.2" width="3.6" height="3.6" rx="1" fill="url(#cg)" />
      <path d="M9 7V3.5M12 7V3.5M15 7V3.5M9 20.5V17M12 20.5V17M15 20.5V17M7 9H3.5M7 12H3.5M7 15H3.5M20.5 9H17M20.5 12H17M20.5 15H17"
        stroke="url(#cg)" strokeWidth="1.6" strokeLinecap="round" />
    </svg>
  ),
  shield: (
    <svg width="24" height="24" viewBox="0 0 24 24" fill="none" aria-hidden>
      <defs><linearGradient id="sg" x1="0" y1="0" x2="1" y2="1">
        <stop offset="0" stopColor="#fafafa" /><stop offset="1" stopColor="#71717a" />
      </linearGradient></defs>
      <path d="M12 3l7 2.6v5.2c0 4.6-3 8-7 10.2-4-2.2-7-5.6-7-10.2V5.6L12 3z"
        stroke="url(#sg)" strokeWidth="1.6" strokeLinejoin="round" />
      <path d="M9 11.6l2.1 2.1L15.4 9.4" stroke="url(#sg)" strokeWidth="1.8"
        strokeLinecap="round" strokeLinejoin="round" />
    </svg>
  ),
};

export default function HeroStage() {
  const reduce = useReducedMotion();
  const [use3d, setUse3d] = useState(false);
  const stageRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const nav = navigator as Navigator & { deviceMemory?: number };
    const lowEnd =
      (nav.hardwareConcurrency ?? 8) <= 2 || (nav.deviceMemory ?? 8) <= 2;
    const smallScreen = window.matchMedia("(max-width: 640px)").matches;
    setUse3d(!reduce && !lowEnd && !smallScreen && webglOk());
  }, [reduce]);

  // mouse parallax for chips (spring-damped)
  const mx = useMotionValue(0), my = useMotionValue(0);
  const sx = useSpring(mx, { stiffness: 55, damping: 16, mass: 0.6 });
  const sy = useSpring(my, { stiffness: 55, damping: 16, mass: 0.6 });
  const chip1X = useTransform(sx, (v) => v * -22);
  const chip1Y = useTransform(sy, (v) => v * -16);
  const chip2X = useTransform(sx, (v) => v * 26);
  const chip2Y = useTransform(sy, (v) => v * 18);

  // scroll parallax
  const { scrollY } = useScroll();
  const scrollChip1 = useTransform(scrollY, [0, 700], [0, -46]);
  const scrollChip2 = useTransform(scrollY, [0, 700], [0, 38]);
  const y1 = useTransform([chip1Y, scrollChip1], ([a, b]) => (a as number) + (b as number));
  const y2 = useTransform([chip2Y, scrollChip2], ([a, b]) => (a as number) + (b as number));

  function onMove(e: React.MouseEvent) {
    if (reduce) return;
    const r = stageRef.current?.getBoundingClientRect();
    if (!r) return;
    mx.set(((e.clientX - r.left) / r.width - 0.5) * 2);
    my.set(((e.clientY - r.top) / r.height - 0.5) * 2);
  }

  return (
    <div className="hero-stage" ref={stageRef} onMouseMove={onMove} aria-hidden={false}>
      <div className="stage-glow" aria-hidden />
      {use3d ? (
        <Phone3D />
      ) : (
        <div className="fallback-phone" aria-hidden>
          <div className="fallback-screen">
            <span className="app-name">Shadow · Offline AI Agent</span>
            <FallbackWaveform />
            <span className="listening">Listening locally</span>
            <div className="voice-orb" />
          </div>
        </div>
      )}
      <motion.div className="chip chip-llama" style={{ x: chip1X, y: y1 }}>
        {chipIcon.chip} llama.cpp · Local
      </motion.div>
      <motion.div className="chip chip-ed" style={{ x: chip2X, y: y2 }}>
        <span className="dot" /> Ed25519 Verified {chipIcon.shield}
      </motion.div>
    </div>
  );
}
