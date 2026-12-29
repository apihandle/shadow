import type { NextRequest } from "next/server";
import { signedJson, getRemoteConfig } from "@/lib/services";
export const dynamic = "force-dynamic";
/** Signed + CDN-cached (signedJson headers) remote config for the app.
 *  Additive endpoint; defaults served until an admin saves a config. */
export async function GET(req: NextRequest) {
  const remoteConfig = await getRemoteConfig();
  return signedJson(req, { remoteConfig, generatedAt: new Date().toISOString() });
}
