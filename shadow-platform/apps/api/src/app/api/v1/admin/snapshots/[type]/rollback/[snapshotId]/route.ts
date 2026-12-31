import type { NextRequest } from "next/server";
import { hasPermission } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAuthenticatedAdmin } from "@/lib/auth";
import { captureSnapshot, MAINTENANCE_FLAG_KEY } from "@/lib/services";
import { planRollback } from "@/lib/logic";
export const dynamic = "force-dynamic";
/** 1-click rollback: snapshot current state first, then restore target.
 *  Permission is per snapshot type: SAFETY_RULES needs safety:write,
 *  FEATURE_FLAGS needs flags:write (a MODERATOR with safety:write must
 *  not roll back flags). A flag rollback that would change
 *  maintenance_mode additionally needs maintenance:toggle. */
export async function POST(
  req: NextRequest, ctx: { params: Promise<{ type: string; snapshotId: string }> },
) {
  const auth = await requireAuthenticatedAdmin(req);
  if (!auth.ok) return auth.response;
  const { type, snapshotId } = await ctx.params;
  if (type !== "SAFETY_RULES" && type !== "FEATURE_FLAGS") {
    return apiError(req, "VALIDATION_ERROR", "type SAFETY_RULES|FEATURE_FLAGS");
  }
  const needed = type === "SAFETY_RULES" ? "safety:write" : "flags:write";
  if (!hasPermission(auth.admin.role, needed)) {
    return apiError(req, "FORBIDDEN", `requires ${needed}`);
  }
  const snapshot = await db.policySnapshot.findUnique({ where: { id: snapshotId } });
  if (!snapshot || snapshot.snapshotType !== type) {
    return apiError(req, "NOT_FOUND", "snapshot not found");
  }
  const plan = planRollback(snapshot.payloadJson as Record<string, unknown>[]);
  const rows = plan.restore.map((r) => {
    const { createdAt: _c, updatedAt: _u, ...rest } = r as Record<string, unknown>;
    return rest;
  });
  if (type === "FEATURE_FLAGS"
    && !hasPermission(auth.admin.role, "maintenance:toggle")) {
    const current = await db.featureFlag.findUnique({
      where: { key: MAINTENANCE_FLAG_KEY },
    });
    const restored = rows.find((r) => r.key === MAINTENANCE_FLAG_KEY);
    const currentEnabled = current?.isEnabled ?? false;
    const restoredEnabled = restored?.isEnabled === true;
    if (currentEnabled !== restoredEnabled || (current && !restored)) {
      return apiError(req, "FORBIDDEN",
        "rollback would change maintenance_mode; requires maintenance:toggle");
    }
  }
  await captureSnapshot(type, auth.admin.sub, `pre-rollback backup before v${snapshot.version}`);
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
