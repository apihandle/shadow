import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { signedJson } from "@/lib/services";
export const dynamic = "force-dynamic";
export async function GET(req: NextRequest) {
  const models = await db.modelCatalogItem.findMany({
    where: { isActive: true }, orderBy: [{ isFeatured: "desc" }, { name: "asc" }],
  });
  return signedJson(req, { models, generatedAt: new Date().toISOString() });
}
