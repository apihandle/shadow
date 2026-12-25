import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { apiError, json, log } from "@/lib/http";
import { dispatchAlerts } from "@/lib/services";
import { cronAuthorized } from "../_guard";
export const dynamic = "force-dynamic";
export const maxDuration = 60;
/** Every 15m (Vercel Cron): probe model/mirror URLs for 200, latency,
 *  Accept-Ranges; persist MirrorHealthCheck; alert on downtime. */
export async function GET(req: NextRequest) {
  if (!cronAuthorized(req)) return apiError(req, "UNAUTHORIZED", "bad cron secret");
  const models = await db.modelCatalogItem.findMany({ where: { isActive: true } });
  let checked = 0; let unhealthy = 0;
  for (const model of models) {
    for (const url of [model.downloadUrl, ...model.mirrorUrls]) {
      const started = Date.now();
      let statusCode = 0; let supportsRange = false;
      try {
        const res = await fetch(url, {
          method: "HEAD", redirect: "follow", signal: AbortSignal.timeout(15_000),
        });
        statusCode = res.status;
        supportsRange = (res.headers.get("accept-ranges") ?? "").includes("bytes");
      } catch (err) {
        log("warn", "mirror probe failed", { url, err: String(err) });
      }
      const isHealthy = statusCode >= 200 && statusCode < 400;
      await db.mirrorHealthCheck.create({
        data: {
          modelId: model.id, url, statusCode,
          latencyMs: Date.now() - started,
          supportsRangeRequests: supportsRange, isHealthy,
        },
      });
      checked += 1;
      if (!isHealthy) {
        unhealthy += 1;
        await dispatchAlerts("mirror.down", { slug: model.slug, url, statusCode });
      }
    }
  }
  return json(req, { checked, unhealthy });
}
