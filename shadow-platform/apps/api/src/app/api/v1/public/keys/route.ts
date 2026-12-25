import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { json } from "@/lib/http";
export const dynamic = "force-dynamic";
/** All non-revoked keys so installs verify during rotation. */
export async function GET(req: NextRequest) {
  const keys = await db.signingKey.findMany({
    where: { status: { in: ["ACTIVE", "ROTATING"] } },
    orderBy: { createdAt: "desc" },
    select: { kid: true, publicKeyBase64: true, status: true, createdAt: true },
  });
  return json(req, { keys: keys.map((k) => ({ ...k, algorithm: "Ed25519" })) });
}
