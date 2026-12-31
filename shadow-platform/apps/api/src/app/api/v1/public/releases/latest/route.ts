import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { signedJson } from "@/lib/services";
import { apiError } from "@/lib/http";
import { selectLatestRelease } from "@/lib/logic";
export const dynamic = "force-dynamic";
/** Latest publicly-offerable release. Only PUBLISHED, never STAGED,
 *  never kill-switched. Android sends ?bucket=0-99 (deterministic
 *  local cohort, no identifier) + ?currentVersionCode=N and the
 *  staged rollout is enforced here AND again on-device; when the
 *  newest release is outside the bucket / halted / kill-switched,
 *  the newest eligible older release is served instead. */
export async function GET(req: NextRequest) {
  const channel = (req.nextUrl.searchParams.get("channel") ?? "STABLE").toUpperCase();
  if (!["STABLE", "BETA", "NIGHTLY"].includes(channel)) {
    return apiError(req, "VALIDATION_ERROR", "channel must be STABLE|BETA|NIGHTLY");
  }
  const bucketRaw = req.nextUrl.searchParams.get("bucket");
  const vcRaw = req.nextUrl.searchParams.get("currentVersionCode");
  const bucket = bucketRaw === null ? null : Number(bucketRaw);
  const currentVersionCode = vcRaw === null ? null : Number(vcRaw);
  if (bucket !== null && (!Number.isInteger(bucket) || bucket < 0 || bucket > 99)) {
    return apiError(req, "VALIDATION_ERROR", "bucket must be an integer 0-99");
  }
  if (currentVersionCode !== null
    && (!Number.isInteger(currentVersionCode) || currentVersionCode <= 0)) {
    return apiError(req, "VALIDATION_ERROR", "currentVersionCode must be a positive integer");
  }
  const releases = await db.appRelease.findMany({
    where: {
      channel: channel as never,
      status: "PUBLISHED",
      isKillSwitched: false,
      publishedAt: { not: null, lte: new Date() },
    },
    orderBy: { versionCode: "desc" },
    take: 20,
  });
  const release = selectLatestRelease(releases, { bucket, currentVersionCode });
  if (!release) return apiError(req, "NOT_FOUND", "no published release for this cohort");
  return signedJson(req, { release });
}
