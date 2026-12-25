import { CreateSafetyRuleSchema } from "@shadow/shared";
import { db } from "@/lib/db";
import { createHandler, listHandler } from "@/lib/admin-crud";
import { captureSnapshot } from "@/lib/services";
export const dynamic = "force-dynamic";
export const GET = listHandler(db.safetyRule, "safety:read", { priority: "desc" });
export const POST = createHandler(
  db.safetyRule, "safety:write", "SafetyRule", CreateSafetyRuleSchema, undefined,
  async (_req, adminId) => { await captureSnapshot("SAFETY_RULES", adminId, "rule created"); },
);
