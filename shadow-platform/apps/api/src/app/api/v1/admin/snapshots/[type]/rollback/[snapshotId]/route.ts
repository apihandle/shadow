import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
import { captureSnapshot } from "@/lib/services";
import { planRollback } from "@/lib/logic";
export const dynamic = "force-dynamic";
/** 1-click rollback: snapshot current state first, then restore target. */
export async function POST(
  req: NextRequest, ctx: { params: Promise<{ type: string; snapshotId: string }> },
) {
  const auth = await requireAdmin(req, "safety:write");
  if (!auth.ok) return auth.response;
  const { type, snapshotId } = await ctx.params;
  if (type !== "SAFETY_RULES" && type !== "FEATURE_FLAGS") {
    return apiError(req, "VALIDATION_ERROR", "type SAFETY_RULES|FEATURE_FLAGS");
  }
  const snapshot = await db.policySnapshot.findUnique({ where: { id: snapshotId } });
  if (!snapshot || snapshot.snapshotType !== type) {
    return apiError(req, "NOT_FOUND", "snapshot not found");
  }
  await captureSnapshot(type, auth.admin.sub, `pre-rollback backup before v${snapshot.version}`);
  const plan = planRollback(snapshot.payloadJson as Record<string, unknown>[]);
  const rows = plan.restore.map((r) => {
    const { createdAt: _c, updatedAt: _u, ...rest } = r as Record<string, unknown>;
    return rest;
  });
  if (type === "SAFETY_RULES") {
    await db.$transaction([
      db.safetyRule.deleteMany(),
      ...rows.map((r) => db.safetyRule.create({ data: r as never })),
    ]);
  } else {
    await db.$transaction([
      db.featureFlag.deleteMany(),
      ...rows.map((r) => db.featureFlag.create({ data: r as never })),
    ]);
  }
  await captureSnapshot(type, auth.admin.sub, `rolled back to v${snapshot.version}`);
  await audit(req, auth.admin.sub, "PolicySnapshot.rollback", "PolicySnapshot", snapshotId,
    `restored ${type} v${snapshot.version}`);
  return json(req, { rolledBackTo: snapshot.version, restoredRows: rows.length });
}
