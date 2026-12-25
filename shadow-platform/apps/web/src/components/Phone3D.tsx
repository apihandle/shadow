"use client";
import { useMemo, useRef } from "react";
import { Canvas, useFrame } from "@react-three/fiber";
import { RoundedBox } from "@react-three/drei";
import * as THREE from "three";

/** Animated silver waveform drawn to a canvas texture (phone screen). */
function useWaveformTexture() {
  return useMemo(() => {
    const canvas = document.createElement("canvas");
    canvas.width = 512; canvas.height = 1024;
    const texture = new THREE.CanvasTexture(canvas);
    texture.colorSpace = THREE.SRGBColorSpace;
    texture.anisotropy = 4;
    return { canvas, texture };
  }, []);
}

function drawScreen(canvas: HTMLCanvasElement, t: number) {
  const ctx = canvas.getContext("2d");
  if (!ctx) return;
  const W = canvas.width, H = canvas.height;
  const bg = ctx.createRadialGradient(W / 2, 0, 40, W / 2, H * 0.55, H * 0.85);
  bg.addColorStop(0, "#1d1d21"); bg.addColorStop(0.55, "#0a0a0c"); bg.addColorStop(1, "#050507");
  ctx.fillStyle = bg; ctx.fillRect(0, 0, W, H);

  ctx.fillStyle = "#a1a1aa"; ctx.font = "500 25px Inter, sans-serif";
  ctx.textAlign = "center";
  ctx.fillText("Shadow · Offline AI Agent", W / 2, 92);
  ctx.fillStyle = "#52525b"; ctx.font = "italic 23px Inter, sans-serif";
  ctx.fillText("Listening locally", W / 2, H - 218);

  // layered silver waveform: bars + flowing sine ribbons
  const cy = H * 0.46;
  for (let layer = 0; layer < 3; layer++) {
    ctx.beginPath();
    for (let x = 30; x <= W - 30; x += 4) {
      const p = (x - 30) / (W - 60);
      const env = Math.sin(p * Math.PI) ** 1.4;
      const y = cy + Math.sin(p * 22 - t * (2.2 + layer * 0.7) + layer * 1.7) *
        88 * env * (0.55 + 0.45 * Math.sin(t * 1.3 + layer));
      if (x === 30) ctx.moveTo(x, y); else ctx.lineTo(x, y);
    }
    ctx.strokeStyle = `rgba(228,228,231,${0.5 - layer * 0.14})`;
    ctx.lineWidth = 2.4 - layer * 0.5;
    ctx.stroke();
  }
  const bars = 44;
  for (let i = 0; i < bars; i++) {
    const p = i / (bars - 1);
    const env = Math.sin(p * Math.PI) ** 1.2;
    const h = 14 + env * 150 * Math.abs(Math.sin(t * 2.6 + i * 0.55)) *
      (0.6 + 0.4 * Math.sin(t * 0.9 + i * 0.2));
    const x = 52 + p * (W - 104);
    const grad = ctx.createLinearGradient(0, cy - h / 2, 0, cy + h / 2);
    grad.addColorStop(0, "rgba(250,250,250,.95)");
    grad.addColorStop(0.5, "rgba(161,161,170,.75)");
    grad.addColorStop(1, "rgba(250,250,250,.15)");
    ctx.fillStyle = grad;
    ctx.beginPath();
    ctx.roundRect(x - 3, cy - h / 2, 6, h, 3);
    ctx.fill();
  }

  // voice orb
  const orbY = H - 128;
  const orb = ctx.createRadialGradient(W / 2 - 14, orbY - 16, 4, W / 2, orbY, 46);
  orb.addColorStop(0, "#fafafa"); orb.addColorStop(0.45, "#71717a"); orb.addColorStop(1, "#18181b");
  ctx.beginPath(); ctx.arc(W / 2, orbY, 40, 0, Math.PI * 2);
  ctx.fillStyle = orb; ctx.fill();
  ctx.strokeStyle = "rgba(255,255,255,.28)"; ctx.lineWidth = 1.5; ctx.stroke();
  ctx.beginPath(); ctx.arc(W / 2, orbY, 56 + Math.sin(t * 2.4) * 4, 0, Math.PI * 2);
  ctx.strokeStyle = "rgba(255,255,255,.10)"; ctx.stroke();
}

function Phone() {
  const group = useRef<THREE.Group>(null);
  const { canvas, texture } = useWaveformTexture();
  const target = useRef({ x: 0, y: 0 });

  useFrame((state, delta) => {
    const g = group.current;
    if (!g) return;
    const t = state.clock.elapsedTime;
    drawScreen(canvas, t);
    texture.needsUpdate = true;
    // cursor tracking with damped spring (frame-rate independent lerp)
    target.current.x = state.pointer.y * -0.22;
    target.current.y = state.pointer.x * 0.38;
    const k = 1 - Math.exp(-4.2 * delta);
    g.rotation.x += (0.06 + target.current.x - g.rotation.x) * k;
    g.rotation.y += (-0.42 + target.current.y - g.rotation.y) * k;
    g.rotation.z = -0.1 + Math.sin(t * 0.5) * 0.012;
    g.position.y = Math.sin(t * 0.9) * 0.07;
  });

  return (
    <group ref={group} rotation={[0.06, -0.42, -0.1]}>
      {/* matte titanium body */}
      <RoundedBox args={[2.35, 4.85, 0.24]} radius={0.3} smoothness={6}>
        <meshStandardMaterial color="#8b8b91" metalness={0.92} roughness={0.34} />
      </RoundedBox>
      {/* dark glass front bezel */}
      <RoundedBox args={[2.22, 4.72, 0.05]} radius={0.26} smoothness={6} position={[0, 0, 0.11]}>
        <meshStandardMaterial color="#0a0a0c" metalness={0.4} roughness={0.22} />
      </RoundedBox>
      {/* live waveform screen */}
      <mesh position={[0, 0, 0.145]}>
        <planeGeometry args={[2.08, 4.52]} />
        <meshBasicMaterial map={texture} toneMapped={false} />
      </mesh>
      {/* side buttons */}
      <mesh position={[1.19, 0.85, 0]}>
        <boxGeometry args={[0.045, 0.62, 0.1]} />
        <meshStandardMaterial color="#a1a1aa" metalness={0.95} roughness={0.28} />
      </mesh>
      <mesh position={[1.19, 0.05, 0]}>
        <boxGeometry args={[0.045, 0.4, 0.1]} />
        <meshStandardMaterial color="#a1a1aa" metalness={0.95} roughness={0.28} />
      </mesh>
      {/* camera pill */}
      <mesh position={[0, 2.18, 0.15]}>
        <circleGeometry args={[0.055, 24]} />
        <meshStandardMaterial color="#27272a" metalness={0.7} roughness={0.25} />
      </mesh>
    </group>
  );
}

export default function Phone3D() {
  return (
    <Canvas
      dpr={[1, 1.75]}
      camera={{ position: [0, 0.15, 8.4], fov: 38 }}
      gl={{ antialias: true, alpha: true, powerPreference: "high-performance" }}
      style={{ position: "absolute", inset: 0 }}
      aria-hidden
    >
      <ambientLight intensity={0.55} />
      <directionalLight position={[5, 6, 6]} intensity={2.4} color="#ffffff" />
      <directionalLight position={[-6, 2, -3]} intensity={1.5} color="#d4d4d8" />
      <pointLight position={[-4, -3, 4]} intensity={14} color="#e4e4e7" />
      <pointLight position={[4.5, 1, -2]} intensity={10} color="#a1a1aa" />
      <Phone />
    </Canvas>
  );
}
