import type { NextRequest } from "next/server";
import { z } from "zod";
import { db } from "@/lib/db";
import { apiError, clientIp, json, readJsonLimited } from "@/lib/http";
import { crashLimiter } from "@/lib/guards";
import { crashFingerprint, sanitizeCrashSummary } from "@/lib/super-admin";
export const dynamic = "force-dynamic";

/** Anonymous crash intake: summary is sanitized (emails/URLs/tokens/paths
 *  stripped) then deduplicated by fingerprint. A RESOLVED crash that
 *  recurs reopens as NEW; IGNORED stays ignored. Strict schema: no PII. */
const Body = z.object({
  appVersionCode: z.number().int().positive(),
  androidApi: z.number().int().min(1).max(100),
  abi: z.string().max(64).default(""),
  summary: z.string().min(1).max(2000),
}).strict();

export async function POST(req: NextRequest) {
  const limit = crashLimiter.check(clientIp(req));
  if (!limit.allowed) {
    const res = apiError(req, "RATE_LIMITED", "crash report rate limit");
    res.headers.set("Retry-After", String(limit.retryAfterSeconds));
    return res;
  }
  const parsed = Body.safeParse(await readJsonLimited(req, 8 * 1024));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const summary = sanitizeCrashSummary(parsed.data.summary);
  if (!summary) return apiError(req, "VALIDATION_ERROR", "summary empty after sanitizing");
  const fingerprint = crashFingerprint(summary);
  const now = new Date();
  const existing = await db.crashReport.findUnique({ where: { fingerprint } });
  const row = existing
    ? await db.crashReport.update({
        where: { fingerprint },
        data: {
          appVersionCode: parsed.data.appVersionCode,
          androidApi: parsed.data.androidApi,
          abi: parsed.data.abi,
          summary,
          lastSeenAt: now,
          occurrenceCount: { increment: 1 },
          ...(existing.status === "RESOLVED" ? { status: "NEW" as const } : {}),
        },
      })
    : await db.crashReport.create({
        data: {
          fingerprint, summary,
          appVersionCode: parsed.data.appVersionCode,
          androidApi: parsed.data.androidApi,
          abi: parsed.data.abi,
          firstSeenAt: now, lastSeenAt: now,
        },
      });
  return json(req, {
    accepted: true, fingerprint, occurrenceCount: row.occurrenceCount, status: row.status,
  }, 201);
}
