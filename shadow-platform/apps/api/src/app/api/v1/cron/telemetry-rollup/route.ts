import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { cronAuthorized } from "../_guard";
export const dynamic = "force-dynamic";
export const maxDuration = 60;
/** Nightly: aggregate yesterday into DailyTelemetryRollup and purge
 *  raw TelemetryEvent rows older than 90 days. */
export async function GET(req: NextRequest) {
  if (!cronAuthorized(req)) return apiError(req, "UNAUTHORIZED", "bad cron secret");
  const day = new Date();
  day.setUTCDate(day.getUTCDate() - 1);
  day.setUTCHours(0, 0, 0, 0);
  const nextDay = new Date(day.getTime() + 24 * 3600_000);
  const groups = await db.telemetryEvent.groupBy({
    by: ["appVersionCode", "ramTier", "eventType"],
    where: { createdAt: { gte: day, lt: nextDay } },
    _count: { _all: true },
  });
  const byKey = new Map<string, { sync: number; download: number; crash: number }>();
  for (const g of groups) {
    const key = `${g.appVersionCode}:${g.ramTier}`;
    const entry = byKey.get(key) ?? { sync: 0, download: 0, crash: 0 };
    if (g.eventType === "APP_SYNC") entry.sync = g._count._all;
    if (g.eventType === "MODEL_DOWNLOAD") entry.download = g._count._all;
    if (g.eventType === "CRASH_REPORT") entry.crash = g._count._all;
    byKey.set(key, entry);
  }
  for (const [key, counts] of byKey) {
    const [versionCode, ramTier] = key.split(":");
    await db.dailyTelemetryRollup.upsert({
      where: {
        date_appVersionCode_ramTier: {
          date: day, appVersionCode: Number(versionCode), ramTier: ramTier as never,
        },
      },
      update: {
        syncCount: counts.sync, downloadCount: counts.download, crashCount: counts.crash,
      },
      create: {
        date: day, appVersionCode: Number(versionCode), ramTier: ramTier as never,
        syncCount: counts.sync, downloadCount: counts.download, crashCount: counts.crash,
      },
    });
  }
  const purged = await db.telemetryEvent.deleteMany({
    where: { createdAt: { lt: new Date(Date.now() - 90 * 24 * 3600_000) } },
  });
  return json(req, { date: day.toISOString(), rollups: byKey.size, purged: purged.count });
}
