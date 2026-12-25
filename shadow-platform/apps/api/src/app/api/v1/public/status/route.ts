import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { json } from "@/lib/http";
import { isMaintenanceMode } from "@/lib/services";
export const dynamic = "force-dynamic";
export async function GET(req: NextRequest) {
  const since = new Date(Date.now() - 24 * 3600_000);
  const checks = await db.mirrorHealthCheck.findMany({
    where: { checkedAt: { gte: since } },
    orderBy: { checkedAt: "desc" }, take: 500,
  });
  const latestByUrl = new Map<string, (typeof checks)[number]>();
  for (const c of checks) if (!latestByUrl.has(c.url)) latestByUrl.set(c.url, c);
  const mirrors = [...latestByUrl.values()].map((c) => ({
    url: c.url, isHealthy: c.isHealthy, latencyMs: c.latencyMs,
    supportsRangeRequests: c.supportsRangeRequests, checkedAt: c.checkedAt,
  }));
  const healthy = mirrors.filter((m) => m.isHealthy).length;
  return json(req, {
    maintenanceMode: await isMaintenanceMode(),
    mirrorUptime: mirrors.length ? healthy / mirrors.length : null,
    mirrors,
  });
}
