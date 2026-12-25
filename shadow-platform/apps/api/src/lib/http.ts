import { NextResponse, type NextRequest } from "next/server";
import { randomUUID } from "node:crypto";
import { jsonSafe, type ApiErrorCode } from "@shadow/shared";
import { corsOrigins } from "./env";

export function requestId(req: NextRequest): string {
  return req.headers.get("x-request-id") ?? randomUUID();
}
export function clientIp(req: NextRequest): string {
  return (req.headers.get("x-forwarded-for") ?? "").split(",")[0].trim() || "unknown";
}
function corsHeaders(req: NextRequest): Record<string, string> {
  const origin = req.headers.get("origin") ?? "";
  const allowed = corsOrigins();
  const headers: Record<string, string> = { Vary: "Origin" };
  if (allowed.includes(origin)) {
    headers["Access-Control-Allow-Origin"] = origin;
    headers["Access-Control-Allow-Credentials"] = "true";
    headers["Access-Control-Allow-Headers"] =
      "Content-Type, Authorization, Idempotency-Key, X-CSRF-Token, X-Request-Id";
    headers["Access-Control-Allow-Methods"] = "GET, POST, PUT, PATCH, DELETE, OPTIONS";
  }
  return headers;
}
export function json(req: NextRequest, data: unknown, status = 200, extra: Record<string, string> = {}) {
  const rid = requestId(req);
  return NextResponse.json(jsonSafe(data) as object, {
    status,
    headers: { ...corsHeaders(req), "X-Request-Id": rid, ...extra },
  });
}
const STATUS: Record<ApiErrorCode, number> = {
  VALIDATION_ERROR: 400, UNAUTHORIZED: 401, FORBIDDEN: 403, NOT_FOUND: 404,
  CONFLICT: 409, RATE_LIMITED: 429, LOCKED_OUT: 423, MAINTENANCE_MODE: 503,
  TOTP_REQUIRED: 401, TWO_PERSON_REQUIRED: 409, INTERNAL_ERROR: 500,
};
export function apiError(req: NextRequest, code: ApiErrorCode, message: string) {
  return json(req, { error: { code, message, requestId: requestId(req) } }, STATUS[code]);
}
export function preflight(req: NextRequest) {
  return new NextResponse(null, { status: 204, headers: corsHeaders(req) });
}
/** Structured JSON log line (pino-style fields) with request id. */
export function log(level: "info" | "warn" | "error", msg: string, fields: Record<string, unknown> = {}) {
  console.log(JSON.stringify({ level, time: new Date().toISOString(), msg, ...fields }));
}
