import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { requireAdmin } from "@/lib/auth";
export const dynamic = "force-dynamic";
export const maxDuration = 60;
/** Authenticated SSE stream of audit events. On Supabase, the same
 *  audit_logs table is exposed via Realtime for the admin panel;
 *  this endpoint polls it so it also works without Realtime enabled. */
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "audit:read");
  if (!auth.ok) return auth.response;
  const encoder = new TextEncoder();
  let lastId = "";
  const stream = new ReadableStream({
    async start(controller) {
      const send = (event: string, data: unknown) =>
        controller.enqueue(encoder.encode(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`));
      send("connected", { at: new Date().toISOString() });
      const started = Date.now();
      while (Date.now() - started < 55_000 && !req.signal.aborted) {
        const rows = await db.auditLog.findMany({
          where: lastId ? { id: { gt: lastId } } : {},
          orderBy: { createdAt: "asc" }, take: 50,
        });
        for (const row of rows) {
          lastId = row.id;
          send("audit", {
            id: row.id, action: row.action, entityType: row.entityType,
            entityId: row.entityId, createdAt: row.createdAt,
          });
        }
        await new Promise((r) => setTimeout(r, 3000));
      }
      controller.close();
    },
  });
  return new Response(stream, {
    headers: {
      "Content-Type": "text/event-stream", "Cache-Control": "no-cache",
      Connection: "keep-alive",
    },
  });
}
