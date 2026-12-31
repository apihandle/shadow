import type { NextRequest } from "next/server";
import { SupportTicketCreateSchema } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, clientIp, json, rateLimited, readJsonLimited } from "@/lib/http";
import { supportLimiter } from "@/lib/guards";
import { dispatchAlerts, isMaintenanceMode } from "@/lib/services";
export const dynamic = "force-dynamic";
/** Public support intake: per-IP limiter (in-memory brake) + DB-backed
 *  per-email and global hourly caps (survive instance churn), 16KB
 *  body cap, and webhook dispatch only after the caps pass — so this
 *  endpoint cannot be used for ticket spam or webhook amplification. */
export async function POST(req: NextRequest) {
  const limit = supportLimiter.check(clientIp(req));
  if (!limit.allowed) return rateLimited(req, limit, "support");
  if (await isMaintenanceMode()) {
    return apiError(req, "MAINTENANCE_MODE", "support intake paused during maintenance");
  }
  const parsed = SupportTicketCreateSchema.safeParse(
    await readJsonLimited(req, 16 * 1024),
  );
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const since = new Date(Date.now() - 60 * 60_000);
  const [perEmail, global] = await Promise.all([
    db.supportTicket.count({
      where: { email: parsed.data.email.toLowerCase(), createdAt: { gte: since } },
    }),
    db.supportTicket.count({ where: { createdAt: { gte: since } } }),
  ]);
  if (perEmail >= 5 || global >= 100) {
    const res = apiError(req, "RATE_LIMITED", "support rate limit; retry later");
    res.headers.set("Retry-After", "3600");
    return res;
  }
  const ticket = await db.supportTicket.create({
    data: { ...parsed.data, email: parsed.data.email.toLowerCase() },
  });
  await dispatchAlerts("support.ticket_created", { id: ticket.id, category: ticket.category });
  return json(req, { id: ticket.id, status: ticket.status }, 201);
}
