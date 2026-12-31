import { z } from "zod";
import { ReleaseChannel } from "@shadow/shared";
import { db } from "@/lib/db";
import { deleteHandler, updateHandler } from "@/lib/admin-crud";
import { captureSnapshot } from "@/lib/services";
import { apiError } from "@/lib/http";
import type { NextRequest } from "next/server";
import type { AdminRole } from "@shadow/shared";

// See ../route.ts: maintenance_mode writes need maintenance:toggle.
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
const PatchFlag = z.object({
  description: z.string().optional(), isEnabled: z.boolean().optional(),
  targetChannel: ReleaseChannel.nullable().optional(),
  minVersionCode: z.number().int().nullable().optional(),
  rolloutPercentage: z.number().int().min(0).max(100).optional(),
  payloadJson: z.record(z.unknown()).optional(),
});
export const PUT = updateHandler(db.featureFlag, "flags:write", "FeatureFlag", PatchFlag,
  async (_req, adminId) => { await captureSnapshot("FEATURE_FLAGS", adminId, "flag updated"); },
  maintenanceGuard);
export const DELETE = deleteHandler(db.featureFlag, "flags:write", "FeatureFlag",
  async (_req, adminId) => { await captureSnapshot("FEATURE_FLAGS", adminId, "flag deleted"); },
  maintenanceGuard);
