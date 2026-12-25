import { NextResponse, type NextRequest } from "next/server";

/** CORS preflight: Next.js auto-OPTIONS returns no CORS headers, which
 *  browsers block. Answer preflight here for configured origins. */
export function middleware(req: NextRequest) {
  if (req.method !== "OPTIONS") return NextResponse.next();
  const origin = req.headers.get("origin") ?? "";
  const allowed = (process.env.CORS_ORIGINS ?? "https://shadowx.vercel.app")
    .split(",").map((s) => s.trim());
  const res = new NextResponse(null, { status: 204 });
  if (allowed.includes(origin)) {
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
