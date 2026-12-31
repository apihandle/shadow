import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { dispatchAlerts } from "@/lib/services";
import { cronAuthorized } from "../_guard";
export const dynamic = "force-dynamic";
/** Every 5m: publish releases whose scheduledPublishAt has arrived. */
export async function GET(req: NextRequest) {
  if (!cronAuthorized(req)) return apiError(req, "UNAUTHORIZED", "bad cron secret");
  const due = await db.appRelease.findMany({
    // Kill-switched releases are never auto-published.
    where: { scheduledPublishAt: { lte: new Date() }, publishedAt: null,
      isKillSwitched: false, status: { in: ["DRAFT", "STAGED"] } },
  });
  for (const release of due) {
    await db.appRelease.update({
      where: { id: release.id },
      data: { publishedAt: new Date(), scheduledPublishAt: null, status: "PUBLISHED" },
    });
    await db.auditLog.create({
      data: {
        action: "AppRelease.scheduled_publish", entityType: "AppRelease",
        entityId: release.id,
      },
    });
    await dispatchAlerts("release.published", { versionName: release.versionName });
  }
  return json(req, { published: due.map((r) => r.versionName) });
}
