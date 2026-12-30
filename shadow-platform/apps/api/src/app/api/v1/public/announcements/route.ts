import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { apiError } from "@/lib/http";
import { signedJson } from "@/lib/services";
import { announcementMatchesVersion } from "@/lib/super-admin";
export const dynamic = "force-dynamic";
/** Active announcements. Optional ?versionCode=N keeps only announcements
 *  whose targetMin/MaxVersionCode window includes N (null = unbounded).
 *  Without the param the legacy unfiltered list is returned. */
export async function GET(req: NextRequest) {
  const raw = req.nextUrl.searchParams.get("versionCode");
  let versionCode: number | null = null;
  if (raw !== null) {
    versionCode = Number(raw);
    if (!Number.isInteger(versionCode) || versionCode <= 0) {
      return apiError(req, "VALIDATION_ERROR", "versionCode must be a positive integer");
    }
  }
  const now = new Date();
  const announcements = await db.announcement.findMany({
    where: {
      isActive: true, startsAt: { lte: now },
      OR: [{ endsAt: null }, { endsAt: { gte: now } }],
    },
    orderBy: { startsAt: "desc" },
  });
  return signedJson(req, {
    announcements: announcements.filter((a) => announcementMatchesVersion(a, versionCode)),
  });
}
