import type { NextRequest } from "next/server";
import { CursorPageQuery, decodeCursor, paginate } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { requireAdmin } from "@/lib/auth";
export const dynamic = "force-dynamic";
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "audit:read");
  if (!auth.ok) return auth.response;
  const params = Object.fromEntries(req.nextUrl.searchParams);
  const q = CursorPageQuery.safeParse(params);
  if (!q.success) return apiError(req, "VALIDATION_ERROR", q.error.issues[0].message);
  const where = {
    ...(params.entityType ? { entityType: params.entityType } : {}),
    ...(params.action ? { action: params.action } : {}),
  };
  if (params.format === "csv" || params.format === "json") {
    const rows = await db.auditLog.findMany({
      where, orderBy: { createdAt: "desc" }, take: 5000,
    });
    if (params.format === "json") return json(req, { data: rows });
    const header = "id,createdAt,adminId,action,entityType,entityId,reason,ipAddress,requestId";
    const esc = (v: unknown) => `"${String(v ?? "").replaceAll('"', '""')}"`;
    const csv = [header, ...rows.map((r) => [
      r.id, r.createdAt.toISOString(), r.adminId, r.action, r.entityType,
      r.entityId, r.reason, r.ipAddress, r.requestId,
    ].map(esc).join(","))].join("\n");
    return new Response(csv, {
      headers: { "Content-Type": "text/csv", "Content-Disposition": "attachment; filename=audit-logs.csv" },
    });
  }
  const rows = await db.auditLog.findMany({
    where, take: q.data.limit + 1,
    ...(q.data.cursor ? { cursor: { id: decodeCursor(q.data.cursor) }, skip: 1 } : {}),
    orderBy: { createdAt: "desc" },
  });
  return json(req, paginate(rows, q.data.limit));
}
