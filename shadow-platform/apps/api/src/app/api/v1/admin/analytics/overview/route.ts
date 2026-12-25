import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { json } from "@/lib/http";
import { requireAdmin } from "@/lib/auth";
export const dynamic = "force-dynamic";
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "analytics:read");
  if (!auth.ok) return auth.response;
  const since = new Date(Date.now() - 30 * 24 * 3600_000);
  const [rollups, models, openTickets, releases] = await Promise.all([
    db.dailyTelemetryRollup.findMany({ where: { date: { gte: since } }, orderBy: { date: "asc" } }),
    db.modelCatalogItem.findMany({
      where: { isActive: true }, orderBy: { downloadCount: "desc" },
      select: { slug: true, name: true, downloadCount: true },
    }),
    db.supportTicket.count({ where: { status: { in: ["OPEN", "IN_PROGRESS"] } } }),
    db.appRelease.findMany({ orderBy: { versionCode: "desc" }, take: 5 }),
  ]);
  const totals = rollups.reduce(
    (a, r) => ({
      syncs: a.syncs + r.syncCount, downloads: a.downloads + r.downloadCount,
      crashes: a.crashes + r.crashCount,
    }),
    { syncs: 0, downloads: 0, crashes: 0 },
  );
  return json(req, { windowDays: 30, totals, rollups, models, openTickets, releases });
}
