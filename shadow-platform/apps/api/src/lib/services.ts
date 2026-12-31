import type { NextRequest } from "next/server";
import { jsonSafe } from "@shadow/shared";
import { db } from "./db";
import {
  decryptWithKeystore, etagForBody, ifNoneMatchHits, signPayload, verifyPayload,
} from "./crypto";
import { apiError, log } from "./http";
import { corsOrigins } from "./env";
import { REMOTE_CONFIG_DEFAULTS } from "./super-admin";

export interface SignedPayload {
  body: string;
  timestamp: string | null;
  kid: string | null;
  signature: string | null;
  /** Re-verified against the stored public key; false when unsigned. */
  verified: boolean;
}

/** Build + sign a payload exactly as public sync serves it, and verify the
 *  signature back against the public key (catalog inspector reuses this). */
export async function buildSignedPayload(
  data: unknown, signer: "ACTIVE" | "ROOT" = "ACTIVE",
): Promise<SignedPayload> {
  const body = JSON.stringify(jsonSafe(data));
  // ROOT = earliest non-revoked key: the key Android pins. The key list
  // itself is signed by ROOT so a rotated successor is delegated by
  // the pinned key, never self-asserted by the same unauthenticated
  // endpoint that serves it.
  const key = signer === "ROOT"
    ? await db.signingKey.findFirst({
        where: { status: { in: ["ACTIVE", "ROTATING"] } },
        orderBy: { createdAt: "asc" },
      })
    : await db.signingKey.findFirst({
        where: { status: "ACTIVE" }, orderBy: { createdAt: "desc" },
      });
  if (!key) {
    log("warn", "no signing key for signer", { signer });
    return { body, timestamp: null, kid: null, signature: null, verified: false };
  }
  const timestamp = Math.floor(Date.now() / 1000).toString();
  const signature = signPayload(decryptWithKeystore(key.privateKeyEncrypted), timestamp, body);
  return {
    body, timestamp, kid: key.kid, signature,
    verified: verifyPayload(key.publicKeyBase64, timestamp, body, signature),
  };
}

/** Sign a public sync payload with the ACTIVE key. Headers let Android
 *  verify against GET /api/v1/public/keys, including during rotation.
 *  ETag/If-None-Match: unchanged payloads answer 304 with no body, so
 *  the app reuses its previously signature-verified cached copy. */
export async function signedJson(
  req: NextRequest, data: unknown, signer: "ACTIVE" | "ROOT" = "ACTIVE",
) {
  const signed = await buildSignedPayload(data, signer);
  // FAIL CLOSED: a signed endpoint must never answer unsigned 200.
  // No ACTIVE (or ROOT) key = server misconfiguration = error, so
  // clients keep their last verified cache instead of trusting
  // an unsigned payload.
  if (!signed.kid || !signed.timestamp || !signed.signature || !signed.verified) {
    log("error", "signed payload unavailable; refusing unsigned 200", { signer });
    return apiError(req, "INTERNAL_ERROR", "signing key unavailable");
  }
  const body = signed.body;
  const etag = etagForBody(body);
  const headers: Record<string, string> = {
    "Content-Type": "application/json",
    "Cache-Control": "public, s-maxage=60, stale-while-revalidate=300",
    ETag: etag,
  };
  if (signed.kid && signed.timestamp && signed.signature) {
    headers["X-Shadow-Timestamp"] = signed.timestamp;
    headers["X-Shadow-Key-Id"] = signed.kid;
    headers["X-Shadow-Signature"] = signed.signature;
  }
  const origin = req.headers.get("origin") ?? "";
  if (origin && corsOrigins().includes(origin)) {
    headers["Access-Control-Allow-Origin"] = origin;
    headers["Access-Control-Expose-Headers"] =
      "ETag, X-Shadow-Timestamp, X-Shadow-Key-Id, X-Shadow-Signature";
  }
  if (ifNoneMatchHits(req.headers.get("if-none-match"), etag)) {
    return new Response(null, { status: 304, headers });
  }
  return new Response(body, { status: 200, headers });
}

export const MAINTENANCE_FLAG_KEY = "maintenance_mode";
export async function isMaintenanceMode(): Promise<boolean> {
  const flag = await db.featureFlag.findUnique({ where: { key: MAINTENANCE_FLAG_KEY } });
  return flag?.isEnabled ?? false;
}

/** Dispatch an alert to every active webhook subscribed to the event. */
export async function dispatchAlerts(event: string, payload: Record<string, unknown>) {
  const hooks = (await db.alertWebhook.findMany({ where: { isActive: true } })).slice(0, 20);
  for (const hook of hooks) {
    if (!hook.subscribedEvents.includes(event) && !hook.subscribedEvents.includes("*")) continue;
    let statusCode = 0;
    try {
      const url = decryptWithKeystore(hook.urlEncrypted);
      const body =
        hook.channelType === "SLACK" ? { text: `[Shadow] ${event}: ${JSON.stringify(payload)}` }
        : hook.channelType === "DISCORD" ? { content: `[Shadow] ${event}: ${JSON.stringify(payload)}` }
        : { event, payload, at: new Date().toISOString() };
      const res = await fetch(url, {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify(body), signal: AbortSignal.timeout(10_000),
      });
      statusCode = res.status;
    } catch (err) {
      log("error", "alert webhook failed", { event, hookId: hook.id, err: String(err) });
    }
    await db.alertWebhook.update({
      where: { id: hook.id },
      data: { lastTriggeredAt: new Date(), lastStatusCode: statusCode },
    });
  }
}

/** Capture a versioned policy snapshot before a rules/flags change. */
export async function captureSnapshot(
  type: "SAFETY_RULES" | "FEATURE_FLAGS", adminId: string | null, note: string,
) {
  const payload = type === "SAFETY_RULES"
    ? await db.safetyRule.findMany({ orderBy: { priority: "desc" } })
    : await db.featureFlag.findMany({ orderBy: { key: "asc" } });
  const last = await db.policySnapshot.findFirst({
    where: { snapshotType: type }, orderBy: { version: "desc" },
  });
  return db.policySnapshot.create({
    data: {
      snapshotType: type, version: (last?.version ?? 0) + 1,
      payloadJson: jsonSafe(payload) as never,
      createdByAdminId: adminId, note,
    },
  });
}

/** Idempotency-Key: replay-safe mutations recorded in the audit log. */
export async function idempotencySeen(key: string): Promise<boolean> {
  if (!key) return false;
  const found = await db.auditLog.findFirst({
    where: { action: "idempotency", entityId: key },
  });
  return found !== null;
}
export async function recordIdempotency(key: string, adminId: string | null) {
  if (!key) return;
  await db.auditLog.create({
    data: { adminId, action: "idempotency", entityType: "mutation", entityId: key },
  });
}

/** Remote config singleton; returns defaults (not a DB write) when unset. */
export async function getRemoteConfig() {
  const row = await db.remoteConfig.findUnique({ where: { id: "singleton" } });
  if (!row) return { ...REMOTE_CONFIG_DEFAULTS, updatedAt: null as Date | null, isDefault: true };
  const { id: _id, createdAt: _c, updatedByAdminId: _u, ...rest } = row;
  return { ...rest, isDefault: false };
}
