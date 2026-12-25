import type { NextRequest } from "next/server";
import { z } from "zod";
import { CursorPageQuery, decodeCursor, paginate, type Permission } from "@shadow/shared";
import { apiError, json } from "./http";
import { audit, requireAdmin } from "./auth";
import { idempotencySeen, recordIdempotency } from "./services";

/** Cursor-paginated admin CRUD over a Prisma delegate, with RBAC,
 *  audit logging and Idempotency-Key replay protection on writes. */
// eslint-disable-next-line @typescript-eslint/no-explicit-any
type Delegate = any;

export function listHandler(delegate: Delegate, permission: Permission, orderBy: object = { createdAt: "desc" }) {
  return async (req: NextRequest) => {
    const auth = await requireAdmin(req, permission);
    if (!auth.ok) return auth.response;
    const q = CursorPageQuery.safeParse(Object.fromEntries(req.nextUrl.searchParams));
    if (!q.success) return apiError(req, "VALIDATION_ERROR", q.error.issues[0].message);
    const rows = await delegate.findMany({
      take: q.data.limit + 1,
      ...(q.data.cursor ? { cursor: { id: decodeCursor(q.data.cursor) }, skip: 1 } : {}),
      orderBy,
    });
    return json(req, paginate(rows, q.data.limit));
  };
}

export function createHandler(
  delegate: Delegate, permission: Permission, entityType: string,
  schema: z.ZodTypeAny, transform?: (data: never) => object,
  after?: (req: NextRequest, adminId: string, row: { id: string }) => Promise<void>,
) {
  return async (req: NextRequest) => {
    const auth = await requireAdmin(req, permission);
    if (!auth.ok) return auth.response;
    const idem = req.headers.get("idempotency-key") ?? "";
    if (idem && (await idempotencySeen(idem))) {
      return apiError(req, "CONFLICT", "idempotency key already used");
    }
    const parsed = schema.safeParse(await req.json().catch(() => null));
    if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
    const data = transform ? transform(parsed.data as never) : (parsed.data as object);
    const row = await delegate.create({ data });
    await recordIdempotency(idem, auth.admin.sub);
    await audit(req, auth.admin.sub, `${entityType}.create`, entityType, row.id, "", undefined, row);
    if (after) await after(req, auth.admin.sub, row);
    return json(req, row, 201);
  };
}

export function updateHandler(
  delegate: Delegate, permission: Permission, entityType: string,
  schema: z.ZodTypeAny,
  after?: (req: NextRequest, adminId: string, row: { id: string }) => Promise<void>,
) {
  return async (req: NextRequest, ctx: { params: Promise<{ id: string }> }) => {
    const auth = await requireAdmin(req, permission);
    if (!auth.ok) return auth.response;
    const { id } = await ctx.params;
    const before = await delegate.findUnique({ where: { id } });
    if (!before) return apiError(req, "NOT_FOUND", `${entityType} not found`);
    const parsed = schema.safeParse(await req.json().catch(() => null));
    if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
    const row = await delegate.update({ where: { id }, data: parsed.data as object });
    await audit(req, auth.admin.sub, `${entityType}.update`, entityType, id, "", before, row);
    if (after) await after(req, auth.admin.sub, row);
    return json(req, row);
  };
}

export function deleteHandler(
  delegate: Delegate, permission: Permission, entityType: string,
  after?: (req: NextRequest, adminId: string) => Promise<void>,
) {
  return async (req: NextRequest, ctx: { params: Promise<{ id: string }> }) => {
    const auth = await requireAdmin(req, permission);
    if (!auth.ok) return auth.response;
    const { id } = await ctx.params;
    const before = await delegate.findUnique({ where: { id } });
    if (!before) return apiError(req, "NOT_FOUND", `${entityType} not found`);
    await delegate.delete({ where: { id } });
    await audit(req, auth.admin.sub, `${entityType}.delete`, entityType, id, "", before);
    if (after) await after(req, auth.admin.sub);
    return json(req, { deleted: true, id });
  };
}
