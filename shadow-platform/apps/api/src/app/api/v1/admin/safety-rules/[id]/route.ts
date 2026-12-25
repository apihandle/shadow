import { CreateSafetyRuleSchema } from "@shadow/shared";
import { db } from "@/lib/db";
import { deleteHandler, updateHandler } from "@/lib/admin-crud";
import { captureSnapshot } from "@/lib/services";
export const dynamic = "force-dynamic";
export const PUT = updateHandler(
  db.safetyRule, "safety:write", "SafetyRule", CreateSafetyRuleSchema.partial(), undefined,
);
export const DELETE = deleteHandler(
  db.safetyRule, "safety:write", "SafetyRule",
  async (_req, adminId) => { await captureSnapshot("SAFETY_RULES", adminId, "rule deleted"); },
);
