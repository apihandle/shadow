import type { NextRequest } from "next/server";
import { jsonSafe } from "@shadow/shared";
import { db } from "./db";
import { decryptWithKeystore, signPayload } from "./crypto";
import { log } from "./http";

/** Sign a public sync payload with the ACTIVE key. Headers let Android
 *  verify against GET /api/v1/public/keys, including during rotation. */
export async function signedJson(req: NextRequest, data: unknown) {
  const body = JSON.stringify(jsonSafe(data));
  const key = await db.signingKey.findFirst({
    where: { status: "ACTIVE" }, orderBy: { createdAt: "desc" },
  });
  const headers: Record<string, string> = {
    "Content-Type": "application/json",
    "Cache-Control": "public, s-maxage=60, stale-while-revalidate=300",
  };
  if (key) {
    const timestamp = Math.floor(Date.now() / 1000).toString();
    headers["X-Shadow-Timestamp"] = timestamp;
    headers["X-Shadow-Key-Id"] = key.kid;
    headers["X-Shadow-Signature"] = signPayload(
      decryptWithKeystore(key.privateKeyEncrypted), timestamp, body,
    );
  } else {
    log("warn", "no ACTIVE signing key; serving unsigned payload");
  }
  const origin = req.headers.get("origin") ?? "";
  if (origin) headers["Access-Control-Allow-Origin"] = origin;
  return new Response(body, { status: 200, headers });
}

export const MAINTENANCE_FLAG_KEY = "maintenance_mode";
export async function isMaintenanceMode(): Promise<boolean> {
  const flag = await db.featureFlag.findUnique({ where: { key: MAINTENANCE_FLAG_KEY } });
  return flag?.isEnabled ?? false;
}

/** Dispatch an alert to every active webhook subscribed to the event. */
export async function dispatchAlerts(event: string, payload: Record<string, unknown>) {
  const hooks = await db.alertWebhook.findMany({ where: { isActive: true } });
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
