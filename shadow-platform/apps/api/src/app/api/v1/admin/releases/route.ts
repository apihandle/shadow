import { z } from "zod";
import { BigIntString, ReleaseChannel } from "@shadow/shared";
import { db } from "@/lib/db";
import { createHandler, listHandler } from "@/lib/admin-crud";
export const dynamic = "force-dynamic";
const CreateRelease = z.object({
  versionName: z.string().min(1), versionCode: z.number().int().positive(),
  channel: ReleaseChannel.default("STABLE"), apkUrl: z.string().url(),
  sha256: z.string().regex(/^[a-f0-9]{64}$/), sizeBytes: BigIntString,
  changelogMd: z.string().default(""),
  rolloutPercentage: z.number().int().min(0).max(100).default(0),
  minSupportedVersionCode: z.number().int().default(1),
  isForceUpdate: z.boolean().default(false),
  scheduledPublishAt: z.string().datetime().nullable().optional(),
});
export const GET = listHandler(db.appRelease, "releases:read", { versionCode: "desc" });
export const POST = createHandler(db.appRelease, "releases:write", "AppRelease", CreateRelease,
  (d: z.infer<typeof CreateRelease>) => ({
    ...d,
    scheduledPublishAt: d.scheduledPublishAt ? new Date(d.scheduledPublishAt) : null,
  }));
