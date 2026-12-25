import type { NextRequest } from "next/server";
import { ChangeRequestCreateSchema } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
import { listHandler } from "@/lib/admin-crud";
export const dynamic = "force-dynamic";
export const GET = listHandler(db.changeRequest, "audit:read");
export async function POST(req: NextRequest) {
  const auth = await requireAdmin(req, "releases:write");
  if (!auth.ok) return auth.response;
  const parsed = ChangeRequestCreateSchema.safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const row = await db.changeRequest.create({
    data: { ...parsed.data, requestedByAdminId: auth.admin.sub } as never,
  });
  await audit(req, auth.admin.sub, "ChangeRequest.create", "ChangeRequest", row.id, parsed.data.reason);
  return json(req, row, 201);
}
