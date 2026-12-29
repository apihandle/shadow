import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
import { FleetQuery, fleetWhere } from "@/lib/fleet";
import { toCsv } from "@/lib/super-admin";
export const dynamic = "force-dynamic";

const EXPORT_CAP = 10_000;

/** Fleet export ?format=csv|json with the same filters as /admin/fleet.
 *  Export is audited (bulk read of install hashes). */
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "analytics:read");
  if (!auth.ok) return auth.response;
  const format = (req.nextUrl.searchParams.get("format") ?? "json").toLowerCase();
  if (format !== "csv" && format !== "json") {
    return apiError(req, "VALIDATION_ERROR", "format must be csv|json");
  }
  const params = Object.fromEntries(req.nextUrl.searchParams);
  delete params.format;
  const q = FleetQuery.safeParse(params);
  if (!q.success) return apiError(req, "VALIDATION_ERROR", q.error.issues[0].message);
  const rows = await db.installHeartbeat.findMany({
    where: fleetWhere(q.data), orderBy: { lastSeenAt: "desc" }, take: EXPORT_CAP,
  });
  await audit(req, auth.admin.sub, "InstallHeartbeat.export", "InstallHeartbeat", "",
    `format=${format} rows=${rows.length}`);
  if (format === "json") return json(req, { count: rows.length, installs: rows });
  const csv = toCsv(
    ["installHash", "appVersionCode", "androidApi", "abi", "heartbeatCount",
      "firstSeenAt", "lastSeenAt"],
    rows.map((r) => [r.installHash, r.appVersionCode, r.androidApi, r.abi,
      r.heartbeatCount, r.firstSeenAt.toISOString(), r.lastSeenAt.toISOString()]),
  );
  return new Response(csv, {
    status: 200,
    headers: {
      "Content-Type": "text/csv; charset=utf-8",
      "Content-Disposition": 'attachment; filename="fleet-export.csv"',
    },
  });
}
