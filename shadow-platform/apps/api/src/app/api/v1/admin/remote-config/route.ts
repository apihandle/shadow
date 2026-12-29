import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
import { getRemoteConfig } from "@/lib/services";
import { RemoteConfigSchema } from "@/lib/super-admin";
export const dynamic = "force-dynamic";

export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "flags:read");
  if (!auth.ok) return auth.response;
  return json(req, { remoteConfig: await getRemoteConfig() });
}

/** Full replace of the singleton remote config (audited). The app reads
 *  it signed from GET /public/remote-config. */
export async function PUT(req: NextRequest) {
  const auth = await requireAdmin(req, "flags:write");
  if (!auth.ok) return auth.response;
  const parsed = RemoteConfigSchema.safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const before = await getRemoteConfig();
  const row = await db.remoteConfig.upsert({
    where: { id: "singleton" },
    update: { ...parsed.data, versionRulesJson: parsed.data.versionRulesJson as never,
      updatedByAdminId: auth.admin.sub },
    create: { id: "singleton", ...parsed.data,
      versionRulesJson: parsed.data.versionRulesJson as never,
      updatedByAdminId: auth.admin.sub },
  });
  await audit(req, auth.admin.sub, "RemoteConfig.update", "RemoteConfig", "singleton",
    "", before, row);
  return json(req, { remoteConfig: await getRemoteConfig() });
}
