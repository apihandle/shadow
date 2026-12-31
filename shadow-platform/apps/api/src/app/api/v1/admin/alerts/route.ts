import type { NextRequest } from "next/server";
import { z } from "zod";
import { AlertChannelType } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
import { encryptWithKeystore } from "@/lib/crypto";
import { listHandler } from "@/lib/admin-crud";
export const dynamic = "force-dynamic";
// urlEncrypted is a secret at rest: never returned, even encrypted.
export const GET = listHandler(db.alertWebhook, "alerts:read",
  { createdAt: "desc" }, { stripFields: ["urlEncrypted"] });
const CreateAlert = z.object({
  name: z.string().min(1), channelType: AlertChannelType,
  url: z.string().url(), subscribedEvents: z.array(z.string()).min(1),
  isActive: z.boolean().default(true),
});
export async function POST(req: NextRequest) {
  const auth = await requireAdmin(req, "alerts:write");
  if (!auth.ok) return auth.response;
  const parsed = CreateAlert.safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const { url, ...rest } = parsed.data;
  const row = await db.alertWebhook.create({
    data: { ...rest, urlEncrypted: encryptWithKeystore(url) },
  });
  await audit(req, auth.admin.sub, "AlertWebhook.create", "AlertWebhook", row.id);
  const { urlEncrypted: _secret, ...safe } = row;
  return json(req, safe, 201);
}
