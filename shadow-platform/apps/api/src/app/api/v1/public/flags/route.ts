import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { json } from "@/lib/http";
export const dynamic = "force-dynamic";
export async function GET(req: NextRequest) {
  const flags = await db.featureFlag.findMany({ orderBy: { key: "asc" } });
  return json(req, { flags });
}
