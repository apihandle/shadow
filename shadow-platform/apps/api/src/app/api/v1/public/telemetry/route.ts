import type { NextRequest } from "next/server";
import { TelemetryIngestSchema } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, clientIp, json, rateLimited, readJsonLimited } from "@/lib/http";
import { telemetryLimiter } from "@/lib/guards";
import { isMaintenanceMode } from "@/lib/services";
export const dynamic = "force-dynamic";
/** Anonymous opt-in telemetry. Per-IP limiter + 8KB body cap + capped
 *  payloadJson + DB-backed global per-minute ceiling (instance churn
 *  cannot reset it). Paused in maintenance mode. */
export async function POST(req: NextRequest) {
  const limit = telemetryLimiter.check(clientIp(req));
  if (!limit.allowed) return rateLimited(req, limit, "telemetry");
  if (await isMaintenanceMode()) {
    return apiError(req, "MAINTENANCE_MODE", "telemetry paused during maintenance");
  }
  const parsed = TelemetryIngestSchema.safeParse(
    await readJsonLimited(req, 8 * 1024),
  );
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const payloadJson = parsed.data.payloadJson ?? {};
  if (Object.keys(payloadJson).length > 20
    || JSON.stringify(payloadJson).length > 4096) {
    return apiError(req, "VALIDATION_ERROR", "payloadJson too large");
  }
  const recent = await db.telemetryEvent.count({
    where: { createdAt: { gte: new Date(Date.now() - 60_000) } },
  });
  if (recent >= 600) {
    const res = apiError(req, "RATE_LIMITED", "telemetry rate limit; retry later");
    res.headers.set("Retry-After", "60");
    return res;
  }
  const event = await db.telemetryEvent.create({ data: parsed.data as never });
  return json(req, { id: event.id, accepted: true }, 201);
}
