import { NextResponse, type NextRequest } from "next/server";
import { originAllowed, parseOrigins } from "./lib/guards";

/** CORS preflight + origin check.
 *  - OPTIONS: answer preflight here (Next auto-OPTIONS has no CORS headers).
 *  - Admin mutations (non-GET under /api/v1/admin/): a browser Origin that
 *    is not in CORS_ORIGINS is rejected 403 before any handler runs.
 *    No-Origin clients (native/curl bearer) pass; requireAdmin still
 *    enforces auth + double-submit CSRF for cookie clients. */
export function middleware(req: NextRequest) {
  const allowed = parseOrigins(process.env.CORS_ORIGINS);
  const origin = req.headers.get("origin");

  if (
    req.method !== "GET" && req.method !== "OPTIONS" && req.method !== "HEAD"
    && req.nextUrl.pathname.startsWith("/api/v1/admin/")
    && !originAllowed(origin, allowed)
  ) {
    return NextResponse.json(
      { error: { code: "FORBIDDEN", message: "origin not allowed" } },
      { status: 403 },
    );
  }

  if (req.method !== "OPTIONS") return NextResponse.next();
  const res = new NextResponse(null, { status: 204 });
  if (origin && allowed.includes(origin)) {
    res.headers.set("Access-Control-Allow-Origin", origin);
    res.headers.set("Access-Control-Allow-Credentials", "true");
    res.headers.set(
      "Access-Control-Allow-Headers",
      "Content-Type, Authorization, Idempotency-Key, X-CSRF-Token, X-Request-Id",
    );
    res.headers.set(
      "Access-Control-Allow-Methods",
      "GET, POST, PUT, PATCH, DELETE, OPTIONS",
    );
    res.headers.set("Access-Control-Max-Age", "86400");
    res.headers.set("Vary", "Origin");
  }
  return res;
}

export const config = { matcher: "/api/:path*" };
