import type { NextRequest } from "next/server";
import { apiError, json } from "@/lib/http";
import { requireAdmin } from "@/lib/auth";
import { envReadiness } from "@/lib/super-admin";
export const dynamic = "force-dynamic";

/** Env readiness: presence/validity booleans only — values never leave
 *  the server. SUPER_ADMIN only. */
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "analytics:read");
  if (!auth.ok) return auth.response;
  if (auth.admin.role !== "SUPER_ADMIN") {
    return apiError(req, "FORBIDDEN", "env readiness requires SUPER_ADMIN");
  }
  return json(req, envReadiness(process.env));
}
