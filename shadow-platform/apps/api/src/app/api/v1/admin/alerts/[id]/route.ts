import type { NextRequest } from "next/server";
import { z } from "zod";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
import { deleteHandler } from "@/lib/admin-crud";
import { dispatchAlerts } from "@/lib/services";
export const dynamic = "force-dynamic";
export const DELETE = deleteHandler(db.alertWebhook, "alerts:write", "AlertWebhook",
  undefined, { stripFields: ["urlEncrypted"] });
/** POST {action:"test"} fires a test alert through this webhook. */
export async function POST(req: NextRequest, ctx: { params: Promise<{ id: string }> }) {
  const auth = await requireAdmin(req, "alerts:write");
  if (!auth.ok) return auth.response;
  const { id } = await ctx.params;
  const body = z.object({ action: z.literal("test") }).safeParse(await req.json().catch(() => null));
  if (!body.success) return apiError(req, "VALIDATION_ERROR", "action test required");
  const hook = await db.alertWebhook.findUnique({ where: { id } });
  if (!hook) return apiError(req, "NOT_FOUND", "webhook not found");
  await dispatchAlerts("alert.test", { webhookId: id, by: auth.admin.email });
  const updated = await db.alertWebhook.findUnique({ where: { id } });
  await audit(req, auth.admin.sub, "AlertWebhook.test", "AlertWebhook", id);
  return json(req, { lastStatusCode: updated?.lastStatusCode, lastTriggeredAt: updated?.lastTriggeredAt });
}
