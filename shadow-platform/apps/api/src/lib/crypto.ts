import {
  createCipheriv, createDecipheriv, createHash, generateKeyPairSync,
  randomBytes, sign as cryptoSign, verify as cryptoVerify,
  createPrivateKey, createPublicKey, timingSafeEqual,
} from "node:crypto";
import { env } from "./env";

/** AES-256-GCM encryption for secrets at rest (signing keys, TOTP, webhook URLs).
 *  Format: v1.<iv b64url>.<tag b64url>.<ciphertext b64url> */
function masterKey(secret: string): Buffer {
  return createHash("sha256").update(secret).digest();
}
export function encryptSecret(plaintext: string, secret: string): string {
  const iv = randomBytes(12);
  const cipher = createCipheriv("aes-256-gcm", masterKey(secret), iv);
  const ct = Buffer.concat([cipher.update(plaintext, "utf8"), cipher.final()]);
  return ["v1", iv.toString("base64url"), cipher.getAuthTag().toString("base64url"),
    ct.toString("base64url")].join(".");
}
export function decryptSecret(payload: string, secret: string): string {
  const [v, iv, tag, ct] = payload.split(".");
  if (v !== "v1" || !iv || !tag || !ct) throw new Error("bad secret format");
  const decipher = createDecipheriv("aes-256-gcm", masterKey(secret), Buffer.from(iv, "base64url"));
  decipher.setAuthTag(Buffer.from(tag, "base64url"));
  return Buffer.concat([decipher.update(Buffer.from(ct, "base64url")), decipher.final()]).toString("utf8");
}
export const encryptWithKeystore = (p: string) => encryptSecret(p, env().KEYSTORE_MASTER_SECRET);
export const decryptWithKeystore = (p: string) => decryptSecret(p, env().KEYSTORE_MASTER_SECRET);
export const encryptTotp = (p: string) => encryptSecret(p, env().TOTP_ENCRYPTION_KEY);
export const decryptTotp = (p: string) => decryptSecret(p, env().TOTP_ENCRYPTION_KEY);

// ---------- Ed25519 payload signing ----------
export interface GeneratedSigningKey {
  kid: string;
  publicKeyBase64: string; // raw 32-byte Ed25519 public key, base64
  privateKeyPem: string;
}
export function generateSigningKey(): GeneratedSigningKey {
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  const jwk = publicKey.export({ format: "jwk" }) as { x: string };
  const raw = Buffer.from(jwk.x, "base64url");
  const kid = `shadow-${createHash("sha256").update(raw).digest("hex").slice(0, 16)}`;
  return {
    kid,
    publicKeyBase64: raw.toString("base64"),
    privateKeyPem: privateKey.export({ format: "pem", type: "pkcs8" }).toString(),
  };
}
/** Canonical signed bytes: "<timestamp>.<body>" — Android verifies the same. */
export function signPayload(privateKeyPem: string, timestamp: string, body: string): string {
  const key = createPrivateKey(privateKeyPem);
  return cryptoSign(null, Buffer.from(`${timestamp}.${body}`, "utf8"), key).toString("base64");
}
export function verifyPayload(
  publicKeyBase64: string, timestamp: string, body: string, signatureBase64: string,
): boolean {
  try {
    const raw = Buffer.from(publicKeyBase64, "base64");
    const key = createPublicKey({
      key: { kty: "OKP", crv: "Ed25519", x: raw.toString("base64url") },
      format: "jwk",
    });
    return cryptoVerify(
      null, Buffer.from(`${timestamp}.${body}`, "utf8"), key,
      Buffer.from(signatureBase64, "base64"),
    );
  } catch {
    return false;
  }
}
export function sha256Hex(value: string): string {
  return createHash("sha256").update(value).digest("hex");
}
export function safeEqual(a: string, b: string): boolean {
  const ba = Buffer.from(a); const bb = Buffer.from(b);
  return ba.length === bb.length && timingSafeEqual(ba, bb);
}
export function randomToken(bytes = 32): string {
  return randomBytes(bytes).toString("base64url");
}

// ---------- ETag conditional requests (public sync) ----------
/** Strong ETag for a signed sync body: quoted SHA-256 hex of the exact
 *  bytes. Bodies must stay free of volatile fields (generatedAt) or the
 *  tag changes every request and conditional requests never hit. */
export function etagForBody(body: string): string {
  return `"${sha256Hex(body)}"`;
}

/** True when an If-None-Match header value matches [etag] (handles
 *  comma lists, weak W/ prefixes and "*"). Pure; unit-tested. */
export function ifNoneMatchHits(header: string | null, etag: string): boolean {
  if (!header) return false;
  return header.split(",").some((part) => {
    const tag = part.trim().replace(/^W\//, "");
    return tag === "*" || tag === etag;
  });
}

