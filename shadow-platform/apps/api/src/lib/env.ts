import { z } from "zod";

/** Fail-fast env validation. Called lazily so `next build` works without
 *  secrets, but every request that needs config validates strictly. */
const EnvSchema = z.object({
  DATABASE_URL: z.string().url(),
  DIRECT_URL: z.string().url(),
  SUPABASE_URL: z.string().url().optional(),
  SUPABASE_SERVICE_ROLE_KEY: z.string().optional(),
  JWT_ACCESS_SECRET: z.string().min(32),
  JWT_REFRESH_SECRET: z.string().min(32),
  TOTP_ENCRYPTION_KEY: z.string().min(32),
  KEYSTORE_MASTER_SECRET: z.string().min(32),
  WEB_REVALIDATE_SECRET: z.string().min(16),
  CRON_SECRET: z.string().min(16),
  METRICS_BEARER_TOKEN: z.string().min(16),
  CORS_ORIGINS: z.string().default(
    "https://shadowx-seven.vercel.app,https://shadowx-admin.vercel.app",
  ),
});
export type Env = z.infer<typeof EnvSchema>;
let cached: Env | null = null;
export function env(): Env {
  if (!cached) {
    const parsed = EnvSchema.safeParse(process.env);
    if (!parsed.success) {
      throw new Error(
        `Invalid environment: ${parsed.error.issues.map((i) => i.path.join(".")).join(", ")}`,
      );
    }
    cached = parsed.data;
  }
  return cached;
}
export function corsOrigins(): string[] {
  return (process.env.CORS_ORIGINS ??
    "https://shadowx-seven.vercel.app,https://shadowx-admin.vercel.app")
    .split(",").map((s) => s.trim()).filter(Boolean);
}
