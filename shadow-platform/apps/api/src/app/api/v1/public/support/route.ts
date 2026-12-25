import type { NextRequest } from "next/server";
import { SupportTicketCreateSchema } from "@shadow/shared";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { dispatchAlerts, isMaintenanceMode } from "@/lib/services";
export const dynamic = "force-dynamic";
export async function POST(req: NextRequest) {
  if (await isMaintenanceMode()) {
    return apiError(req, "MAINTENANCE_MODE", "support intake paused during maintenance");
  }
  const parsed = SupportTicketCreateSchema.safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);
  const ticket = await db.supportTicket.create({ data: parsed.data });
  await dispatchAlerts("support.ticket_created", { id: ticket.id, category: ticket.category });
  return json(req, { id: ticket.id, status: ticket.status }, 201);
}
