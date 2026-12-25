import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { env } from "@/lib/env";
import { safeEqual } from "@/lib/crypto";
export const dynamic = "force-dynamic";
/** Prometheus text exposition, protected by internal bearer token. */
export async function GET(req: NextRequest) {
  const auth = req.headers.get("authorization") ?? "";
  if (!safeEqual(auth, `Bearer ${env().METRICS_BEARER_TOKEN}`)) {
    return new Response("unauthorized", { status: 401 });
  }
  const [models, releases, tickets, syncs, crashes] = await Promise.all([
    db.modelCatalogItem.count({ where: { isActive: true } }),
    db.appRelease.count(),
    db.supportTicket.count({ where: { status: { in: ["OPEN", "IN_PROGRESS"] } } }),
    db.telemetryEvent.count({ where: { eventType: "APP_SYNC" } }),
    db.telemetryEvent.count({ where: { eventType: "CRASH_REPORT" } }),
  ]);
  const body = [
    "# HELP shadow_active_models Active catalog models",
    "# TYPE shadow_active_models gauge",
    `shadow_active_models ${models}`,
    "# HELP shadow_releases_total App releases",
    "# TYPE shadow_releases_total gauge",
    `shadow_releases_total ${releases}`,
    "# HELP shadow_open_tickets Open support tickets",
    "# TYPE shadow_open_tickets gauge",
    `shadow_open_tickets ${tickets}`,
    "# HELP shadow_telemetry_syncs_total APP_SYNC events",
    "# TYPE shadow_telemetry_syncs_total counter",
    `shadow_telemetry_syncs_total ${syncs}`,
    "# HELP shadow_telemetry_crashes_total CRASH_REPORT events",
    "# TYPE shadow_telemetry_crashes_total counter",
    `shadow_telemetry_crashes_total ${crashes}`,
    "",
  ].join("\n");
  return new Response(body, { headers: { "Content-Type": "text/plain; version=0.0.4" } });
}
