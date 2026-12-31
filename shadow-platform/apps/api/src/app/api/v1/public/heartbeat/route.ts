import type { NextRequest } from "next/server";
import { z } from "zod";
import { db } from "@/lib/db";
import { apiError, clientIp, json, readJsonLimited } from "@/lib/http";
import { heartbeatLimiter } from "@/lib/guards";
export const dynamic = "force-dynamic";

/** Anonymous install heartbeat. installHash must be a client-side SHA-256
 *  hex of a random install id — strict schema rejects any extra field,
 *  so no PII/device identifiers can be stored. Allowed during
 *  maintenance so fleet visibility survives an incident. */
const Body = z.object({
  installHash: z.string().regex(/^[a-f0-9]{64}$/, "installHash must be sha256 hex"),
  appVersionCode: z.number().int().positive(),
  androidApi: z.number().int().min(1).max(100),
  abi: z.string().max(64).default(""),
}).strict();

export async function POST(req: NextRequest) {
  const limit = heartbeatLimiter.check(clientIp(req));
  if (!limit.allowed) {
    const res = apiError(req, "RATE_LIMITED", "heartbeat rate limit");
    res.headers.set("Retry-After", String(limit.retryAfterSeconds));
    return res;
  }
  const parsed = Body.safeParse(await readJsonLimited(req, 4 * 1024));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const now = new Date();
  const row = await db.installHeartbeat.upsert({
    where: { installHash: parsed.data.installHash },
    update: {
      appVersionCode: parsed.data.appVersionCode,
      androidApi: parsed.data.androidApi,
      abi: parsed.data.abi,
      lastSeenAt: now,
      heartbeatCount: { increment: 1 },
    },
    create: { ...parsed.data, firstSeenAt: now, lastSeenAt: now },
  });
  return json(req, { accepted: true, heartbeatCount: row.heartbeatCount }, 201);
}
