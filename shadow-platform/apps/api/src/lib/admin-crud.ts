import type { NextRequest } from "next/server";
import { z } from "zod";
import {
  CursorPageQuery, decodeCursor, paginate,
  type AdminRole, type Permission,
} from "@shadow/shared";
import { apiError, json, readJsonLimited } from "./http";
import { audit, requireAdmin } from "./auth";
import { idempotencySeen, recordIdempotency } from "./services";

/** Cursor-paginated admin CRUD over a Prisma delegate, with RBAC,
 *  audit logging and Idempotency-Key replay protection on writes.
 *  Options add per-action authorization (e.g. maintenance_mode flag
 *  writes need maintenance:toggle on top of flags:write) and field
 *  stripping (e.g. alert urlEncrypted never leaves the server, in
 *  responses or audit rows). */
// eslint-disable-next-line @typescript-eslint/no-explicit-any
type Delegate = any;

export interface CrudOptions {
  stripFields?: string[];
  /** Return an error response to block, null to allow. `data` is the
   *  parsed body (create/update) and `before` the existing row. */
  authorize?: (ctx: {
    req: NextRequest;
    role: AdminRole;
    data?: Record<string, unknown>;
    before?: Record<string, unknown> | null;
  }) => ReturnType<typeof apiError> | null;
}

function strip<T>(row: T, fields?: string[]): T {
  if (!fields?.length || !row || typeof row !== "object") return row;
  const copy = { ...(row as Record<string, unknown>) };
  for (const f of fields) delete copy[f];
  return copy as T;
}

export function listHandler(
  delegate: Delegate, permission: Permission,
  orderBy: object = { createdAt: "desc" }, opts: CrudOptions = {},
) {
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
    return json(req, paginate(rows.map((r: unknown) => strip(r, opts.stripFields)), q.data.limit));
  };
}

export function createHandler(
  delegate: Delegate, permission: Permission, entityType: string,
  schema: z.ZodTypeAny, transform?: (data: never) => object,
  after?: (req: NextRequest, adminId: string, row: { id: string }) => Promise<void>,
  opts: CrudOptions = {},
) {
  return async (req: NextRequest) => {
    const auth = await requireAdmin(req, permission);
    if (!auth.ok) return auth.response;
    const idem = req.headers.get("idempotency-key") ?? "";
    if (idem && (await idempotencySeen(idem))) {
      return apiError(req, "CONFLICT", "idempotency key already used");
    }
    const parsed = schema.safeParse(await readJsonLimited(req, 64 * 1024));
    if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
    const blocked = opts.authorize?.({
      req, role: auth.admin.role, data: parsed.data as Record<string, unknown>,
    });
    if (blocked) return blocked;
    const data = transform ? transform(parsed.data as never) : (parsed.data as object);
    const row = await delegate.create({ data });
    await recordIdempotency(idem, auth.admin.sub);
    await audit(req, auth.admin.sub, `${entityType}.create`, entityType, row.id, "",
      undefined, strip(row, opts.stripFields));
    if (after) await after(req, auth.admin.sub, row);
    return json(req, strip(row, opts.stripFields), 201);
  };
}

export function updateHandler(
  delegate: Delegate, permission: Permission, entityType: string,
  schema: z.ZodTypeAny,
  after?: (req: NextRequest, adminId: string, row: { id: string }) => Promise<void>,
  opts: CrudOptions = {},
) {
  return async (req: NextRequest, ctx: { params: Promise<{ id: string }> }) => {
    const auth = await requireAdmin(req, permission);
    if (!auth.ok) return auth.response;
    const { id } = await ctx.params;
    const before = await delegate.findUnique({ where: { id } });
    if (!before) return apiError(req, "NOT_FOUND", `${entityType} not found`);
    const parsed = schema.safeParse(await readJsonLimited(req, 64 * 1024));
    if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
    const blocked = opts.authorize?.({
      req, role: auth.admin.role,
      data: parsed.data as Record<string, unknown>, before,
    });
    if (blocked) return blocked;
    const row = await delegate.update({ where: { id }, data: parsed.data as object });
    await audit(req, auth.admin.sub, `${entityType}.update`, entityType, id, "",
      strip(before, opts.stripFields), strip(row, opts.stripFields));
    if (after) await after(req, auth.admin.sub, row);
    return json(req, strip(row, opts.stripFields));
  };
}

export function deleteHandler(
  delegate: Delegate, permission: Permission, entityType: string,
  after?: (req: NextRequest, adminId: string) => Promise<void>,
  opts: CrudOptions = {},
) {
  return async (req: NextRequest, ctx: { params: Promise<{ id: string }> }) => {
    const auth = await requireAdmin(req, permission);
    if (!auth.ok) return auth.response;
    const { id } = await ctx.params;
    const before = await delegate.findUnique({ where: { id } });
    if (!before) return apiError(req, "NOT_FOUND", `${entityType} not found`);
    const blocked = opts.authorize?.({ req, role: auth.admin.role, before });
    if (blocked) return blocked;
    await delegate.delete({ where: { id } });
    await audit(req, auth.admin.sub, `${entityType}.delete`, entityType, id, "",
      strip(before, opts.stripFields));
    if (after) await after(req, auth.admin.sub);
    return json(req, { deleted: true, id });
  };
}
