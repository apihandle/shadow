import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { signedJson } from "@/lib/services";
import { apiError } from "@/lib/http";
export const dynamic = "force-dynamic";
export async function GET(req: NextRequest) {
  const channel = (req.nextUrl.searchParams.get("channel") ?? "STABLE").toUpperCase();
  if (!["STABLE", "BETA", "NIGHTLY"].includes(channel)) {
    return apiError(req, "VALIDATION_ERROR", "channel must be STABLE|BETA|NIGHTLY");
  }
  const release = await db.appRelease.findFirst({
    where: {
      channel: channel as never,
      status: { in: ["PUBLISHED", "STAGED"] },
      publishedAt: { not: null, lte: new Date() },
    },
    orderBy: { versionCode: "desc" },
  });
  if (!release) return apiError(req, "NOT_FOUND", "no published release");
  return signedJson(req, { release });
}
