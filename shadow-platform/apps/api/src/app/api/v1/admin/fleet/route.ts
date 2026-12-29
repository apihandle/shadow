import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { requireAdmin } from "@/lib/auth";
import { FleetQuery, fleetWhere } from "@/lib/fleet";
export const dynamic = "force-dynamic";

/** Fleet = anonymous install heartbeats. Search by installHash substring,
 *  filter by versionCode/androidApi/abi/activeWithinHours. */
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "analytics:read");
  if (!auth.ok) return auth.response;
  const q = FleetQuery.safeParse(Object.fromEntries(req.nextUrl.searchParams));
  if (!q.success) return apiError(req, "VALIDATION_ERROR", q.error.issues[0].message);
  const where = fleetWhere(q.data);
  const [total, rows] = await Promise.all([
    db.installHeartbeat.count({ where }),
    db.installHeartbeat.findMany({
      where, orderBy: { lastSeenAt: "desc" },
      take: q.data.limit, skip: q.data.offset,
    }),
  ]);
  return json(req, { total, limit: q.data.limit, offset: q.data.offset, installs: rows });
}
