import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { json, log } from "@/lib/http";
import { requireAdmin } from "@/lib/auth";
import { getRemoteConfig, isMaintenanceMode } from "@/lib/services";
export const dynamic = "force-dynamic";

/** Super Admin dashboard KPIs — every number from live tables.
 *  Empty fleet/telemetry returns honest zeros/nulls, never sample data. */
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "analytics:read");
  if (!auth.ok) return auth.response;
  const now = Date.now();
  const h24 = new Date(now - 24 * 3600_000);
  const d7 = new Date(now - 7 * 24 * 3600_000);
  const d14 = new Date(now - 14 * 24 * 3600_000);
  const d30 = new Date(now - 30 * 24 * 3600_000);

  // DB health + latency first; if the DB is down say so plainly.
  const dbStart = Date.now();
  try {
    await db.$queryRaw`SELECT 1`;
  } catch (err) {
    log("error", "dashboard db health failed", { err: String(err) });
    return json(req, {
      generatedAt: new Date().toISOString(),
      degraded: true,
      db: { healthy: false, latencyMs: null },
    });
  }
  const dbLatencyMs = Date.now() - dbStart;

  const [
    latestPublished, releasesByStatus, releasesTotal,
    installsTotal, installsActive24h, installsActive7d, installsNew24h, installsNew7d,
    activeModels, mirrorChecks, signingKeys,
    versionAdoption, abiBreakdown, androidApiBreakdown,
    crashesNew, crashesTotal, openTickets,
    maintenanceMode, remoteConfig, trafficRows, newInstallRows,
  ] = await Promise.all([
    db.appRelease.findFirst({
      where: { status: { in: ["PUBLISHED", "STAGED"] }, publishedAt: { not: null, lte: new Date() } },
      orderBy: { versionCode: "desc" },
    }),
    db.appRelease.groupBy({ by: ["status"], _count: { _all: true } }),
    db.appRelease.count(),
    db.installHeartbeat.count(),
    db.installHeartbeat.count({ where: { lastSeenAt: { gte: h24 } } }),
    db.installHeartbeat.count({ where: { lastSeenAt: { gte: d7 } } }),
    db.installHeartbeat.count({ where: { firstSeenAt: { gte: h24 } } }),
    db.installHeartbeat.count({ where: { firstSeenAt: { gte: d7 } } }),
    db.modelCatalogItem.count({ where: { isActive: true } }),
    db.mirrorHealthCheck.findMany({
      where: { checkedAt: { gte: h24 } }, orderBy: { checkedAt: "desc" }, take: 500,
    }),
    db.signingKey.findMany({
      orderBy: { createdAt: "desc" },
      select: { kid: true, status: true, createdAt: true, rotatedAt: true },
    }),
    db.installHeartbeat.groupBy({
      by: ["appVersionCode"], where: { lastSeenAt: { gte: d30 } },
      _count: { _all: true }, orderBy: { appVersionCode: "desc" },
    }),
    db.installHeartbeat.groupBy({
      by: ["abi"], where: { lastSeenAt: { gte: d30 } }, _count: { _all: true },
    }),
    db.installHeartbeat.groupBy({
      by: ["androidApi"], where: { lastSeenAt: { gte: d30 } },
      _count: { _all: true }, orderBy: { androidApi: "desc" },
    }),
    db.crashReport.count({ where: { status: "NEW" } }),
    db.crashReport.count(),
    db.supportTicket.count({ where: { status: { in: ["OPEN", "IN_PROGRESS"] } } }),
    isMaintenanceMode(),
    getRemoteConfig(),
    // Daily traffic from real telemetry events (APP_SYNC / crashes / downloads).
    db.$queryRaw<{ day: Date; eventType: string; count: bigint }[]>`
      SELECT date_trunc('day', "createdAt") AS day, "eventType"::text AS "eventType",
             COUNT(*) AS count
      FROM telemetry_events WHERE "createdAt" >= ${d14}
      GROUP BY day, "eventType" ORDER BY day ASC`,
    db.$queryRaw<{ day: Date; count: bigint }[]>`
      SELECT date_trunc('day', "firstSeenAt") AS day, COUNT(*) AS count
      FROM install_heartbeats WHERE "firstSeenAt" >= ${d14}
      GROUP BY day ORDER BY day ASC`,
  ]);

  // Catalog health: latest check per mirror URL within 24h.
  const latestByUrl = new Map<string, (typeof mirrorChecks)[number]>();
  for (const c of mirrorChecks) if (!latestByUrl.has(c.url)) latestByUrl.set(c.url, c);
  const mirrors = [...latestByUrl.values()];
  const healthyMirrors = mirrors.filter((m) => m.isHealthy);
  const catalog = {
    activeModels,
    mirrorsChecked24h: mirrors.length,
    mirrorsHealthy: healthyMirrors.length,
    mirrorUptime: mirrors.length ? healthyMirrors.length / mirrors.length : null,
    avgLatencyMs: mirrors.length
      ? Math.round(mirrors.reduce((a, m) => a + m.latencyMs, 0) / mirrors.length)
      : null,
    lastCheckedAt: mirrors[0]?.checkedAt ?? null,
  };

  const activeKey = signingKeys.find((k) => k.status === "ACTIVE") ?? null;
  const adoptionTotal = versionAdoption.reduce((a, r) => a + r._count._all, 0);

  // 14-day series, zero-filled, sources labelled.
  const days: string[] = [];
  for (let i = 13; i >= 0; i--) {
    days.push(new Date(now - i * 24 * 3600_000).toISOString().slice(0, 10));
  }
  const traffic = days.map((day) => ({
    day, syncs: 0, downloads: 0, crashEvents: 0, newInstalls: 0,
  }));
  const byDay = new Map(traffic.map((t) => [t.day, t]));
  for (const r of trafficRows) {
    const t = byDay.get(new Date(r.day).toISOString().slice(0, 10));
    if (!t) continue;
    if (r.eventType === "APP_SYNC") t.syncs = Number(r.count);
    else if (r.eventType === "MODEL_DOWNLOAD") t.downloads = Number(r.count);
    else if (r.eventType === "CRASH_REPORT") t.crashEvents = Number(r.count);
  }
  for (const r of newInstallRows) {
    const t = byDay.get(new Date(r.day).toISOString().slice(0, 10));
    if (t) t.newInstalls = Number(r.count);
  }

  return json(req, {
    generatedAt: new Date().toISOString(),
    degraded: false,
    db: { healthy: true, latencyMs: dbLatencyMs },
    maintenanceMode,
    latestPublished,
    releases: {
      total: releasesTotal,
      byStatus: Object.fromEntries(
        ["DRAFT", "STAGED", "PUBLISHED", "ARCHIVED"].map((s) => [
          s, releasesByStatus.find((r) => r.status === s)?._count._all ?? 0,
        ]),
      ),
    },
    installs: {
      total: installsTotal,
      active24h: installsActive24h,
      active7d: installsActive7d,
      new24h: installsNew24h,
      new7d: installsNew7d,
    },
    catalog,
    signing: {
      hasActiveKey: activeKey !== null,
      activeKid: activeKey?.kid ?? null,
      keys: signingKeys,
    },
    versionAdoption30d: versionAdoption.map((r) => ({
      appVersionCode: r.appVersionCode,
      installs: r._count._all,
      percent: adoptionTotal ? Math.round((r._count._all / adoptionTotal) * 1000) / 10 : 0,
    })),
    abiBreakdown30d: abiBreakdown.map((r) => ({ abi: r.abi || "unknown", installs: r._count._all })),
    androidApiBreakdown30d: androidApiBreakdown.map((r) => ({
      androidApi: r.androidApi, installs: r._count._all,
    })),
    traffic14d: traffic,
    crashes: { new: crashesNew, totalFingerprints: crashesTotal },
    openTickets,
    remoteConfig,
  });
}
