import type { NextRequest } from "next/server";
import { z } from "zod";
import { CreateModelSchema } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
export const dynamic = "force-dynamic";
const Body = z.object({ dryRun: z.boolean().default(true), items: z.array(CreateModelSchema).min(1).max(200) });
export async function POST(req: NextRequest) {
  const auth = await requireAdmin(req, "models:write");
  if (!auth.ok) return auth.response;
  const parsed = Body.safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const slugs = parsed.data.items.map((i) => i.slug);
  const existing = await db.modelCatalogItem.findMany({
    where: { slug: { in: slugs } }, select: { slug: true },
  });
  const conflicts = existing.map((e) => e.slug);
  if (parsed.data.dryRun) {
    return json(req, { dryRun: true, wouldCreate: slugs.filter((s) => !conflicts.includes(s)), conflicts });
  }
  let created = 0;
  for (const item of parsed.data.items) {
    if (conflicts.includes(item.slug)) continue;
    await db.modelCatalogItem.create({ data: item as never });
    created += 1;
  }
  await audit(req, auth.admin.sub, "ModelCatalogItem.import", "ModelCatalogItem", "", `${created} created`);
  return json(req, { dryRun: false, created, conflicts }, 201);
}
