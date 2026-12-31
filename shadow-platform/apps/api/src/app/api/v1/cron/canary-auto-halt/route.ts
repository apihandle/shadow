import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { dispatchAlerts } from "@/lib/services";
import { evaluateCanary } from "@/lib/logic";
import { cronAuthorized } from "../_guard";
export const dynamic = "force-dynamic";
/** Every 10m (Vercel Cron): freeze partial STABLE rollouts whose
 *  CRASH_REPORT / APP_SYNC ratio exceeds 2% (min 50 syncs). */
export async function GET(req: NextRequest) {
  if (!cronAuthorized(req)) return apiError(req, "UNAUTHORIZED", "bad cron secret");
  const releases = await db.appRelease.findMany({
    where: {
      channel: "STABLE", status: "PUBLISHED", isKillSwitched: false,
      publishedAt: { not: null },
      rolloutPercentage: { gt: 0, lt: 100 }, autoHaltedAt: null,
    },
  });
  const results = [];
  for (const release of releases) {
    const [syncs, crashes] = await Promise.all([
      db.telemetryEvent.count({
        where: { appVersionCode: release.versionCode, eventType: "APP_SYNC" },
      }),
      db.telemetryEvent.count({
        where: { appVersionCode: release.versionCode, eventType: "CRASH_REPORT" },
      }),
    ]);
    const decision = evaluateCanary({
      rolloutPercentage: release.rolloutPercentage, syncCount: syncs, crashCount: crashes,
    });
    if (decision.halt) {
      await db.appRelease.update({
        where: { id: release.id }, data: { autoHaltedAt: new Date() },
      });
      await db.auditLog.create({
        data: {
          action: "AppRelease.auto_halt", entityType: "AppRelease",
          entityId: release.id, reason: decision.reason,
        },
      });
      await dispatchAlerts("release.auto_halted", {
        versionName: release.versionName, crashRate: decision.crashRate,
        syncs, crashes,
      });
    }
    results.push({ versionName: release.versionName, syncs, crashes, ...decision });
  }
  return json(req, { evaluated: results.length, results });
}
