import type { NextRequest } from "next/server";
import { TelemetryIngestSchema } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { isMaintenanceMode } from "@/lib/services";
export const dynamic = "force-dynamic";
/** Anonymous opt-in telemetry. Paused in maintenance mode. */
export async function POST(req: NextRequest) {
  if (await isMaintenanceMode()) {
    return apiError(req, "MAINTENANCE_MODE", "telemetry paused during maintenance");
  }
  const parsed = TelemetryIngestSchema.safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const event = await db.telemetryEvent.create({ data: parsed.data as never });
  return json(req, { id: event.id, accepted: true }, 201);
}
