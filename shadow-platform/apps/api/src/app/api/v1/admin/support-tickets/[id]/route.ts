import { z } from "zod";
import { TicketPriority, TicketStatus } from "@shadow/shared";
import { db } from "@/lib/db";
import { updateHandler } from "@/lib/admin-crud";
export const dynamic = "force-dynamic";
const Patch = z.object({
  status: TicketStatus.optional(), priority: TicketPriority.optional(),
  assignedAdminId: z.string().nullable().optional(),
});
export const PUT = updateHandler(db.supportTicket, "tickets:write", "SupportTicket", Patch);
