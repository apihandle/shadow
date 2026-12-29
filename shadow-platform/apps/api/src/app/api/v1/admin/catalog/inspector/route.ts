import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { json } from "@/lib/http";
import { requireAdmin } from "@/lib/auth";
import { buildSignedPayload } from "@/lib/services";
export const dynamic = "force-dynamic";

/** Signed catalog inspector: the exact payload + signature Android would
 *  receive from GET /public/catalog, re-verified against the public key.
 *  verified=false + signature=null honestly means no ACTIVE signing key. */
export async function GET(req: NextRequest) {
  const auth = await requireAdmin(req, "models:read");
  if (!auth.ok) return auth.response;
  const models = await db.modelCatalogItem.findMany({
    where: { isActive: true }, orderBy: [{ isFeatured: "desc" }, { name: "asc" }],
  });
  const payload = { models, generatedAt: new Date().toISOString() };
  const signed = await buildSignedPayload(payload);
  return json(req, {
    payload,
    body: signed.body,
    signature: signed.signature,
    kid: signed.kid,
    timestamp: signed.timestamp,
    verified: signed.verified,
    algorithm: "Ed25519",
    signedBytes: "<timestamp>.<body>",
    headers: {
      "X-Shadow-Timestamp": signed.timestamp,
      "X-Shadow-Key-Id": signed.kid,
      "X-Shadow-Signature": signed.signature,
    },
  });
}
