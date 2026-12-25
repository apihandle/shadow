import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { signedJson } from "@/lib/services";
export const dynamic = "force-dynamic";
export async function GET(req: NextRequest) {
  const rules = await db.safetyRule.findMany({
    where: { isActive: true }, orderBy: { priority: "desc" },
  });
  const snapshot = await db.policySnapshot.findFirst({
    where: { snapshotType: "SAFETY_RULES" }, orderBy: { version: "desc" },
  });
  return signedJson(req, { rules, version: snapshot?.version ?? 0 });
}
