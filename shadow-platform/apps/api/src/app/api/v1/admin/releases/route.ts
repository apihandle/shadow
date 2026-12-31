import { z } from "zod";
import { BigIntString, ReleaseChannel } from "@shadow/shared";
import { db } from "@/lib/db";
import { createHandler, listHandler } from "@/lib/admin-crud";
import { ReleaseStatus } from "@/lib/super-admin";
import { apiError } from "@/lib/http";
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
  status: ReleaseStatus.default("DRAFT"),
  minSdk: z.number().int().min(1).max(100).default(26),
  certFingerprint: z.string().max(200).default(""),
  zipalignVerified: z.boolean().default(false),
  githubTag: z.string().max(200).nullable().optional(),
});
export const GET = listHandler(db.appRelease, "releases:read", { versionCode: "desc" });
// Creating directly PUBLISHED/STAGED or with force-update would skip
// the lifecycle action + two-person force rule: non-SUPER_ADMIN may
// only create DRAFT, non-force releases and publish via /action.
export const POST = createHandler(db.appRelease, "releases:write", "AppRelease", CreateRelease,
  (d: z.infer<typeof CreateRelease>) => ({
    ...d,
    scheduledPublishAt: d.scheduledPublishAt ? new Date(d.scheduledPublishAt) : null,
    publishedAt: d.status === "PUBLISHED" || d.status === "STAGED" ? new Date() : null,
  }), undefined, {
    authorize: ({ req, role, data }) => {
      if (role === "SUPER_ADMIN") return null;
      if (data?.status !== undefined && data.status !== "DRAFT") {
        return apiError(req, "FORBIDDEN",
          "create as DRAFT and publish via the release action");
      }
      if (data?.isForceUpdate === true) {
        return apiError(req, "TWO_PERSON_REQUIRED",
          "force-update needs SUPER_ADMIN or an approved change request");
      }
      return null;
    },
  });
