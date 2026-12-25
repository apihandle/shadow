import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { json } from "@/lib/http";
export const dynamic = "force-dynamic";
export async function GET(req: NextRequest) {
  const now = new Date();
  const announcements = await db.announcement.findMany({
    where: {
      isActive: true, startsAt: { lte: now },
      OR: [{ endsAt: null }, { endsAt: { gte: now } }],
    },
    orderBy: { startsAt: "desc" },
  });
  return json(req, { announcements });
}
