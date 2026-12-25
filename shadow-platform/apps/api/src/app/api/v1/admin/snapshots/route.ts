import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { json } from "@/lib/http";
import { requireAdmin } from "@/lib/auth";
export const dynamic = "force-dynamic";
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "safety:read");
  if (!auth.ok) return auth.response;
  const type = req.nextUrl.searchParams.get("type");
  const snapshots = await db.policySnapshot.findMany({
    where: type === "SAFETY_RULES" || type === "FEATURE_FLAGS"
      ? { snapshotType: type } : {},
    orderBy: [{ snapshotType: "asc" }, { version: "desc" }],
    take: 100,
  });
  return json(req, { snapshots });
}
