import { z } from "zod";
import { ReleaseChannel } from "@shadow/shared";
import { db } from "@/lib/db";
import { createHandler, listHandler } from "@/lib/admin-crud";
import { captureSnapshot } from "@/lib/services";
export const dynamic = "force-dynamic";
const CreateFlag = z.object({
  key: z.string().regex(/^[a-z0-9_]+$/), description: z.string().default(""),
  isEnabled: z.boolean().default(false), targetChannel: ReleaseChannel.nullable().optional(),
  minVersionCode: z.number().int().nullable().optional(),
  rolloutPercentage: z.number().int().min(0).max(100).default(100),
  payloadJson: z.record(z.unknown()).default({}),
});
export const GET = listHandler(db.featureFlag, "flags:read", { key: "asc" });
export const POST = createHandler(db.featureFlag, "flags:write", "FeatureFlag", CreateFlag, undefined,
  async (_req, adminId) => { await captureSnapshot("FEATURE_FLAGS", adminId, "flag created"); });
