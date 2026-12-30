import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { signedJson } from "@/lib/services";
export const dynamic = "force-dynamic";
export async function GET(req: NextRequest) {
  const flags = await db.featureFlag.findMany({ orderBy: { key: "asc" } });
  return signedJson(req, { flags });
}
