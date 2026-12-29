import { z } from "zod";

/** Shared fleet (install heartbeat) filter parsing for list + export. */
export const FleetQuery = z.object({
  search: z.string().max(128).optional(), // installHash prefix/substring
  versionCode: z.coerce.number().int().positive().optional(),
  androidApi: z.coerce.number().int().positive().optional(),
  abi: z.string().max(64).optional(),
  activeWithinHours: z.coerce.number().positive().max(24 * 365).optional(),
  limit: z.coerce.number().int().min(1).max(500).default(50),
  offset: z.coerce.number().int().min(0).default(0),
});
export type FleetQuery = z.infer<typeof FleetQuery>;

export function fleetWhere(q: FleetQuery) {
  return {
    ...(q.search ? { installHash: { contains: q.search.toLowerCase() } } : {}),
    ...(q.versionCode ? { appVersionCode: q.versionCode } : {}),
    ...(q.androidApi ? { androidApi: q.androidApi } : {}),
    ...(q.abi ? { abi: q.abi } : {}),
    ...(q.activeWithinHours
      ? { lastSeenAt: { gte: new Date(Date.now() - q.activeWithinHours * 3600_000) } }
      : {}),
  };
}
