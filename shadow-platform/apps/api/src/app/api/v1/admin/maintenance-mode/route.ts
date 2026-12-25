import type { NextRequest } from "next/server";
import { z } from "zod";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
import { dispatchAlerts, isMaintenanceMode, MAINTENANCE_FLAG_KEY } from "@/lib/services";
export const dynamic = "force-dynamic";
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "flags:read");
  if (!auth.ok) return auth.response;
  return json(req, { maintenanceMode: await isMaintenanceMode() });
}
/** Emergency read-only mode: pauses telemetry/support writes; signed
 *  catalog/releases/safety-rules stay 100% online. */
export async function POST(req: NextRequest) {
  const auth = await requireAdmin(req, "maintenance:toggle");
  if (!auth.ok) return auth.response;
  const parsed = z.object({ enabled: z.boolean(), reason: z.string().max(1000).default("") })
    .safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", "enabled boolean required");
  const flag = await db.featureFlag.upsert({
    where: { key: MAINTENANCE_FLAG_KEY },
    update: { isEnabled: parsed.data.enabled },
    create: {
      key: MAINTENANCE_FLAG_KEY, description: "Emergency read-only maintenance mode",
      isEnabled: parsed.data.enabled,
    },
  });
  await audit(req, auth.admin.sub, "MaintenanceMode.toggle", "FeatureFlag", flag.id, parsed.data.reason);
  await dispatchAlerts("maintenance_mode.toggled", { enabled: parsed.data.enabled });
  return json(req, { maintenanceMode: flag.isEnabled });
}
