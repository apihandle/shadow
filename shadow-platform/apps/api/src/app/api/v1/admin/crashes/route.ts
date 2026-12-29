import type { NextRequest } from "next/server";
import { z } from "zod";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { requireAdmin } from "@/lib/auth";
export const dynamic = "force-dynamic";

const Query = z.object({
  status: z.enum(["NEW", "TRIAGED", "RESOLVED", "IGNORED"]).optional(),
  search: z.string().max(200).optional(),
  versionCode: z.coerce.number().int().positive().optional(),
  limit: z.coerce.number().int().min(1).max(500).default(50),
  offset: z.coerce.number().int().min(0).default(0),
});

/** Deduplicated crash fingerprints, most recent first. */
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "analytics:read");
  if (!auth.ok) return auth.response;
  const q = Query.safeParse(Object.fromEntries(req.nextUrl.searchParams));
  if (!q.success) return apiError(req, "VALIDATION_ERROR", q.error.issues[0].message);
  const where = {
    ...(q.data.status ? { status: q.data.status } : {}),
    ...(q.data.versionCode ? { appVersionCode: q.data.versionCode } : {}),
    ...(q.data.search
      ? { summary: { contains: q.data.search, mode: "insensitive" as const } } : {}),
  };
  const [total, rows, byStatus] = await Promise.all([
    db.crashReport.count({ where }),
    db.crashReport.findMany({
      where, orderBy: { lastSeenAt: "desc" }, take: q.data.limit, skip: q.data.offset,
    }),
    db.crashReport.groupBy({ by: ["status"], _count: { _all: true } }),
  ]);
  return json(req, {
    total, limit: q.data.limit, offset: q.data.offset, crashes: rows,
    byStatus: Object.fromEntries(byStatus.map((r) => [r.status, r._count._all])),
  });
}
