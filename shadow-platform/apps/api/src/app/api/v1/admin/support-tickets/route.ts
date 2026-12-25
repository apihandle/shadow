import { db } from "@/lib/db";
import { listHandler } from "@/lib/admin-crud";
export const dynamic = "force-dynamic";
export const GET = listHandler(db.supportTicket, "tickets:read");
