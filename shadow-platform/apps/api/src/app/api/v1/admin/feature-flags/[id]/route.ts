import { z } from "zod";
import { ReleaseChannel } from "@shadow/shared";
import { db } from "@/lib/db";
import { deleteHandler, updateHandler } from "@/lib/admin-crud";
import { captureSnapshot } from "@/lib/services";
export const dynamic = "force-dynamic";
const PatchFlag = z.object({
  description: z.string().optional(), isEnabled: z.boolean().optional(),
  targetChannel: ReleaseChannel.nullable().optional(),
  minVersionCode: z.number().int().nullable().optional(),
  rolloutPercentage: z.number().int().min(0).max(100).optional(),
  payloadJson: z.record(z.unknown()).optional(),
});
export const PUT = updateHandler(db.featureFlag, "flags:write", "FeatureFlag", PatchFlag,
  async (_req, adminId) => { await captureSnapshot("FEATURE_FLAGS", adminId, "flag updated"); });
export const DELETE = deleteHandler(db.featureFlag, "flags:write", "FeatureFlag",
  async (_req, adminId) => { await captureSnapshot("FEATURE_FLAGS", adminId, "flag deleted"); });
