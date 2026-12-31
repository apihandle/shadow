/** Idempotent seed: real model catalog (same verified entries as the
 *  Android ModelRegistry), baseline safety rules, flags, first signing
 *  key, and the bootstrap SUPER_ADMIN from SEED_ADMIN_* env vars.
 *  Safe to run repeatedly — everything is an upsert / existence check. */
import { PrismaClient } from "@prisma/client";
import { hash } from "@node-rs/argon2";
import { createCipheriv, createHash, generateKeyPairSync, randomBytes } from "node:crypto";

const db = new PrismaClient();

function encrypt(plaintext: string, secret: string): string {
  const key = createHash("sha256").update(secret).digest();
  const iv = randomBytes(12);
  const cipher = createCipheriv("aes-256-gcm", key, iv);
  const ct = Buffer.concat([cipher.update(plaintext, "utf8"), cipher.final()]);
  return ["v1", iv.toString("base64url"), cipher.getAuthTag().toString("base64url"),
    ct.toString("base64url")].join(".");
}

const MODELS = [
  {
    slug: "qwen2.5-1.5b-instruct-q4_k_m", type: "LLM_GGUF" as const,
    name: "Qwen2.5 1.5B Instruct", quantization: "Q4_K_M", languageCode: null,
    downloadUrl: "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf",
    fileName: "qwen2.5-1.5b-instruct-q4_k_m.gguf", sizeBytes: 1117320736n,
    sha256: "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e",
    minRamGb: 3, recommendedProfile: "ECO" as const, isFeatured: true,
  },
  {
    slug: "qwen2.5-3b-instruct-q4_k_m", type: "LLM_GGUF" as const,
    name: "Qwen2.5 3B Instruct", quantization: "Q4_K_M", languageCode: null,
    downloadUrl: "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/qwen2.5-3b-instruct-q4_k_m.gguf",
    fileName: "qwen2.5-3b-instruct-q4_k_m.gguf", sizeBytes: 2104932768n,
    sha256: "626b4a6678b86442240e33df819e00132d3ba7dddfe1cdc4fbb18e0a9615c62d",
    minRamGb: 6, recommendedProfile: "BALANCED" as const, isFeatured: true,
  },
  {
    slug: "llama-3.2-3b-instruct-q4_k_m", type: "LLM_GGUF" as const,
    name: "Llama 3.2 3B Instruct", quantization: "Q4_K_M", languageCode: null,
    downloadUrl: "https://huggingface.co/bartowski/Llama-3.2-3B-Instruct-GGUF/resolve/main/Llama-3.2-3B-Instruct-Q4_K_M.gguf",
    fileName: "Llama-3.2-3B-Instruct-Q4_K_M.gguf", sizeBytes: 2019377696n,
    sha256: "6c1a2b41161032677be168d354123594c0e6e67d2b9227c84f296ad037c728ff",
    minRamGb: 6, recommendedProfile: "PERFORMANCE" as const, isFeatured: false,
  },
  {
    slug: "vosk-en-in", type: "VOICE_VOSK" as const,
    name: "Vosk Indian English (small 0.4)", quantization: null, languageCode: "en-IN",
    downloadUrl: "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip",
    fileName: "vosk-model-small-en-in-0.4.zip", sizeBytes: 37573330n,
    sha256: "20663dcac4d5cb783a579c54d98339344a688e4ec6e1b4a4b059fd1235454cc7",
    minRamGb: 2, recommendedProfile: "ECO" as const, isFeatured: true,
  },
  {
    slug: "vosk-en-us", type: "VOICE_VOSK" as const,
    name: "Vosk US English (small 0.15)", quantization: null, languageCode: "en-US",
    downloadUrl: "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip",
    fileName: "vosk-model-small-en-us-0.15.zip", sizeBytes: 41205931n,
    sha256: "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498",
    minRamGb: 2, recommendedProfile: "ECO" as const, isFeatured: false,
  },
  {
    slug: "vosk-hi", type: "VOICE_VOSK" as const,
    name: "Vosk Hindi (small 0.22)", quantization: null, languageCode: "hi",
    downloadUrl: "https://alphacephei.com/vosk/models/vosk-model-small-hi-0.22.zip",
    fileName: "vosk-model-small-hi-0.22.zip", sizeBytes: 44458845n,
    sha256: "7c50a10866889f0ac21d912c20537a055a597ed09fc1d3e5bcd798f9f0017e48",
    minRamGb: 2, recommendedProfile: "ECO" as const, isFeatured: false,
  },
];

const SAFETY_RULES = [
  { name: "password-entry", category: "CREDENTIAL" as const, riskLevel: "BLOCKED" as const, matchType: "KEYWORD" as const, pattern: "password", priority: 100 },
  { name: "otp-entry", category: "CREDENTIAL" as const, riskLevel: "BLOCKED" as const, matchType: "KEYWORD" as const, pattern: "otp", priority: 100 },
  { name: "factory-reset", category: "DESTRUCTIVE" as const, riskLevel: "BLOCKED" as const, matchType: "KEYWORD" as const, pattern: "factory reset", priority: 100 },
  { name: "payment-confirm", category: "PAYMENT" as const, riskLevel: "CONFIRM_REQUIRED" as const, matchType: "KEYWORD" as const, pattern: "pay", priority: 50 },
  { name: "upi-confirm", category: "PAYMENT" as const, riskLevel: "CONFIRM_REQUIRED" as const, matchType: "KEYWORD" as const, pattern: "upi", priority: 50 },
  { name: "delete-confirm", category: "DESTRUCTIVE" as const, riskLevel: "CONFIRM_REQUIRED" as const, matchType: "KEYWORD" as const, pattern: "delete", priority: 50 },
  { name: "uninstall-confirm", category: "DESTRUCTIVE" as const, riskLevel: "CONFIRM_REQUIRED" as const, matchType: "KEYWORD" as const, pattern: "uninstall", priority: 50 },
];

async function main() {
  for (const m of MODELS) {
    await db.modelCatalogItem.upsert({
      where: { slug: m.slug }, update: { ...m }, create: { ...m, mirrorUrls: [] },
    });
  }
  for (const r of SAFETY_RULES) {
    const existing = await db.safetyRule.findFirst({ where: { name: r.name } });
    if (!existing) await db.safetyRule.create({ data: r });
  }
  await db.featureFlag.upsert({
    where: { key: "maintenance_mode" },
    update: {},
    create: { key: "maintenance_mode", description: "Emergency read-only maintenance mode", isEnabled: false },
  });
  await db.featureFlag.upsert({
    where: { key: "telemetry_opt_in" },
    update: {},
    create: { key: "telemetry_opt_in", description: "Anonymous opt-in telemetry ingest", isEnabled: true },
  });

  // Seed a signing key ONLY when none exists at all. If every key was
  // revoked/rotated, silently minting a fresh ACTIVE root on deploy
  // would resurrect trust Android never pinned.
  const anyKey = await db.signingKey.findFirst();
  if (!anyKey) {
    const secret = process.env.KEYSTORE_MASTER_SECRET;
    if (!secret) throw new Error("KEYSTORE_MASTER_SECRET required to seed signing key");
    const { publicKey, privateKey } = generateKeyPairSync("ed25519");
    const jwk = publicKey.export({ format: "jwk" }) as { x: string };
    const raw = Buffer.from(jwk.x, "base64url");
    await db.signingKey.create({
      data: {
        kid: `shadow-${createHash("sha256").update(raw).digest("hex").slice(0, 16)}`,
        publicKeyBase64: raw.toString("base64"),
        privateKeyEncrypted: encrypt(
          privateKey.export({ format: "pem", type: "pkcs8" }).toString(), secret,
        ),
        status: "ACTIVE",
      },
    });
    console.log("seeded ACTIVE signing key");
  }

  const email = process.env.SEED_ADMIN_EMAIL;
  const password = process.env.SEED_ADMIN_PASSWORD;
  if (email && password) {
    // Bootstrap ONLY if absent. This seed runs on every deploy; it must
    // never resurrect, re-promote, reactivate or reset the password of
    // an existing admin (demotion/deactivation/rotation must stick).
    const existing = await db.adminUser.findFirst({
      where: { email: { equals: email, mode: "insensitive" } },
    });
    if (existing) {
      console.log("bootstrap admin already exists — leaving role/active/password untouched");
    } else {
      await db.adminUser.create({
        data: {
          email: email.toLowerCase(), role: "SUPER_ADMIN",
          passwordHash: await hash(password, { memoryCost: 19456, timeCost: 2, parallelism: 1 }),
        },
      });
      console.log(`seeded SUPER_ADMIN ${email.toLowerCase()}`);
    }
  } else {
    console.log("SEED_ADMIN_EMAIL/PASSWORD not set — skipping admin seed");
  }
  console.log("seed complete");
}

main().finally(() => db.$disconnect());
