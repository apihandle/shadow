import type { NextRequest } from "next/server";
import { z } from "zod";
import { CreateSafetyRuleSchema } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { requireAdmin } from "@/lib/auth";
import { simulateSafetyRules } from "@/lib/logic";
export const dynamic = "force-dynamic";
const Body = z.object({
  candidate: CreateSafetyRuleSchema.optional(),
  samples: z.array(z.string()).max(1000).default([]),
});
/** Test rules (plus an optional candidate) against sample texts; when no
 *  samples are given, uses patterns from the last 1,000 telemetry payloads. */
export async function POST(req: NextRequest) {
  const auth = await requireAdmin(req, "safety:read");
  if (!auth.ok) return auth.response;
  const parsed = Body.safeParse(await req.json().catch(() => ({})));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  let samples = parsed.data.samples;
  if (samples.length === 0) {
    const events = await db.telemetryEvent.findMany({
      orderBy: { createdAt: "desc" }, take: 1000, select: { payloadJson: true },
    });
    samples = events
      .map((e) => (e.payloadJson as { pattern?: string })?.pattern ?? "")
      .filter(Boolean);
  }
  const rules = await db.safetyRule.findMany();
  const all = parsed.data.candidate
    ? [...rules, { ...parsed.data.candidate, id: "candidate" }]
    : rules;
  return json(req, { results: simulateSafetyRules(all as never, samples), sampleCount: samples.length });
}
