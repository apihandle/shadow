import { z } from "zod";
import { ReleaseChannel } from "@shadow/shared";
import { db } from "@/lib/db";
import { createHandler, listHandler } from "@/lib/admin-crud";
import { captureSnapshot } from "@/lib/services";
import { apiError } from "@/lib/http";
import type { NextRequest } from "next/server";
import type { AdminRole } from "@shadow/shared";

// flags:write must not toggle maintenance_mode (maintenance:toggle
// is SUPER_ADMIN-only in the RBAC matrix) via the generic flag CRUD.
const maintenanceGuard = {
  authorize: ({ req, role, data, before }: {
    req: NextRequest; role: AdminRole;
    data?: Record<string, unknown>; before?: Record<string, unknown> | null;
  }) => {
    const touchesMaintenance = data?.key === "maintenance_mode"
      || before?.key === "maintenance_mode";
    if (touchesMaintenance && role !== "SUPER_ADMIN") {
      return apiError(req, "FORBIDDEN",
        "maintenance_mode requires maintenance:toggle");
    }
    return null;
  },
};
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
  async (_req, adminId) => { await captureSnapshot("FEATURE_FLAGS", adminId, "flag created"); },
  maintenanceGuard);
