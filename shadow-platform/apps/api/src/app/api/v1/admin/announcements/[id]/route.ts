import { z } from "zod";
import { AnnouncementSeverity, AnnouncementSurface } from "@shadow/shared";
import { db } from "@/lib/db";
import { deleteHandler, updateHandler } from "@/lib/admin-crud";
export const dynamic = "force-dynamic";
const Patch = z.object({
  title: z.string().optional(), bodyMd: z.string().optional(),
  severity: AnnouncementSeverity.optional(), targetSurface: AnnouncementSurface.optional(),
  isActive: z.boolean().optional(),
});
export const PUT = updateHandler(db.announcement, "announcements:write", "Announcement", Patch);
export const DELETE = deleteHandler(db.announcement, "announcements:write", "Announcement");
