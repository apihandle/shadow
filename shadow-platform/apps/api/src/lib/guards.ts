/** Pure request guards (no node:* imports — safe for edge middleware):
 *  origin check for admin mutations + in-memory sliding-window rate limit.
 *  Unit-tested in src/lib/super-admin.test.ts. */

/** Browser mutations must come from a configured CORS origin. Requests
 *  without an Origin header (native app / curl / server-to-server bearer
 *  clients) pass — they are not subject to CSRF, and requireAdmin still
 *  enforces auth + double-submit CSRF for cookie clients. */
export function originAllowed(origin: string | null, allowedOrigins: string[]): boolean {
  if (!origin) return true;
  return allowedOrigins.includes(origin);
}

export function parseOrigins(raw: string | undefined): string[] {
  return (raw ??
    "https://shadowx-seven.vercel.app,https://shadowx-admin.vercel.app")
    .split(",").map((s) => s.trim()).filter(Boolean);
}

export interface RateLimitDecision {
  allowed: boolean;
  remaining: number;
  retryAfterSeconds: number;
}

/** Sliding-window limiter. In-memory per instance: on serverless this is
 *  a best-effort brake in front of the DB-backed login lockout, not a
 *  distributed guarantee. Keys are caller-chosen (ip, ip+email, ...). */
export class SlidingWindowLimiter {
  private hits = new Map<string, number[]>();
  constructor(
    private readonly limit: number,
    private readonly windowMs: number,
  ) {}

  check(key: string, now: number = Date.now()): RateLimitDecision {
    const cutoff = now - this.windowMs;
    const recent = (this.hits.get(key) ?? []).filter((t) => t > cutoff);
    if (recent.length >= this.limit) {
      this.hits.set(key, recent);
      return {
        allowed: false,
        remaining: 0,
        retryAfterSeconds: Math.max(1, Math.ceil((recent[0] + this.windowMs - now) / 1000)),
      };
    }
    recent.push(now);
    this.hits.set(key, recent);
    // Opportunistic cleanup so a long-lived instance does not grow forever.
    if (this.hits.size > 10_000) {
      for (const [k, v] of this.hits) {
        if (v.every((t) => t <= cutoff)) this.hits.delete(k);
      }
    }
    return { allowed: true, remaining: this.limit - recent.length, retryAfterSeconds: 0 };
  }
}

/** Shared limiters (module-level = per serverless instance). These are a
 *  first brake only; support/telemetry also enforce DB-backed caps in
 *  their routes so a fresh instance cannot reset the budget. */
export const loginLimiter = new SlidingWindowLimiter(10, 15 * 60_000);
export const heartbeatLimiter = new SlidingWindowLimiter(60, 60_000);
export const crashLimiter = new SlidingWindowLimiter(30, 60_000);
export const supportLimiter = new SlidingWindowLimiter(5, 60 * 60_000);
export const telemetryLimiter = new SlidingWindowLimiter(60, 60_000);

const IPV4_RE = /^(?:\d{1,3}\.){3}\d{1,3}$/;
const IPV6_RE = /^[0-9a-fA-F:]+$/;
function plausibleIp(value: string): string | null {
  const v = value.trim().replace(/^\[|\]$/g, "");
  if (IPV4_RE.test(v) && v.split(".").every((o) => Number(o) <= 255)) return v;
  if (v.includes(":") && IPV6_RE.test(v)) return v.toLowerCase();
  return null;
}

/** Client IP behind the platform proxy (Vercel). NEVER trust the first
 *  X-Forwarded-For entry: a client can prepend arbitrary values and the
 *  platform appends the real peer last. Prefer x-real-ip (set by the
 *  platform edge, not forwarded from the client), else the LAST XFF
 *  entry. Anything unparseable is "unknown" so spoofed headers share
 *  one rate-limit bucket instead of minting fresh ones. */
export function parseClientIp(headers: {
  get(name: string): string | null;
}): string {
  const real = headers.get("x-real-ip");
  if (real) {
    const ip = plausibleIp(real.split(",").pop() ?? "");
    if (ip) return ip;
  }
  const xff = headers.get("x-forwarded-for");
  if (xff) {
    const parts = xff.split(",");
    const ip = plausibleIp(parts[parts.length - 1] ?? "");
    if (ip) return ip;
  }
  return "unknown";
}
