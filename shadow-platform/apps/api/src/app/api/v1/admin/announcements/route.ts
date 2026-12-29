import { z } from "zod";
import { AnnouncementSeverity, AnnouncementSurface } from "@shadow/shared";
import { db } from "@/lib/db";
import { createHandler, listHandler } from "@/lib/admin-crud";
export const dynamic = "force-dynamic";
const CreateAnnouncement = z.object({
  title: z.string().min(1), bodyMd: z.string().min(1),
  severity: AnnouncementSeverity.default("INFO"),
  targetSurface: AnnouncementSurface.default("BOTH"),
  startsAt: z.string().datetime().optional(),
  endsAt: z.string().datetime().nullable().optional(),
  isActive: z.boolean().default(true),
  targetMinVersionCode: z.number().int().positive().nullable().optional(),
  targetMaxVersionCode: z.number().int().positive().nullable().optional(),
}).refine(
  (d) => d.targetMinVersionCode == null || d.targetMaxVersionCode == null
    || d.targetMinVersionCode <= d.targetMaxVersionCode,
  { message: "targetMinVersionCode must be <= targetMaxVersionCode" },
);
export const GET = listHandler(db.announcement, "announcements:read");
export const POST = createHandler(db.announcement, "announcements:write", "Announcement",
  CreateAnnouncement,
  (d: z.infer<typeof CreateAnnouncement>) => ({
    ...d,
    startsAt: d.startsAt ? new Date(d.startsAt) : new Date(),
    endsAt: d.endsAt ? new Date(d.endsAt) : null,
  }));
