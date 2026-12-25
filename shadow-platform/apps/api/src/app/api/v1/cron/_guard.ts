import type { NextRequest } from "next/server";
import { env } from "@/lib/env";
import { safeEqual } from "@/lib/crypto";
/** Vercel Cron sends Authorization: Bearer $CRON_SECRET. */
export function cronAuthorized(req: NextRequest): boolean {
  return safeEqual(req.headers.get("authorization") ?? "", `Bearer ${env().CRON_SECRET}`);
}
