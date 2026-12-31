import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { json } from "@/lib/http";
import { requireAdmin } from "@/lib/auth";
import { isMaintenanceMode } from "@/lib/services";
export const dynamic = "force-dynamic";
/** Exactly what Android sync will receive, before publishing changes. */
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "models:read");
  if (!auth.ok) return auth.response;
  const [models, release, rules, flags, keys] = await Promise.all([
    db.modelCatalogItem.findMany({ where: { isActive: true } }),
    db.appRelease.findFirst({
      where: { channel: "STABLE", status: "PUBLISHED", isKillSwitched: false,
        publishedAt: { not: null } },
      orderBy: { versionCode: "desc" },
    }),
    db.safetyRule.findMany({ where: { isActive: true }, orderBy: { priority: "desc" } }),
    db.featureFlag.findMany(),
    db.signingKey.findMany({ where: { status: { in: ["ACTIVE", "ROTATING"] } },
      select: { kid: true, status: true } }),
  ]);
  return json(req, {
    maintenanceMode: await isMaintenanceMode(), models, release, rules, flags, keys,
  });
}
