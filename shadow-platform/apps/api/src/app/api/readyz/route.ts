import { NextResponse } from "next/server";
import { db } from "@/lib/db";
export const dynamic = "force-dynamic";
export async function GET() {
  try {
    await db.$queryRaw`SELECT 1`;
    const key = await db.signingKey.findFirst({ where: { status: "ACTIVE" } });
    return NextResponse.json({ status: "ready", database: "ok", signingKey: key ? key.kid : null });
  } catch {
    return NextResponse.json({ status: "not-ready", database: "error" }, { status: 503 });
  }
}
