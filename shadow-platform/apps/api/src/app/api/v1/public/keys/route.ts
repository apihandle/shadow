import type { NextRequest } from "next/server";
import { db } from "@/lib/db";
import { signedJson } from "@/lib/services";
export const dynamic = "force-dynamic";
/** Signing-key list INCLUDING revoked keys (so clients learn a
 *  revocation instead of resurrecting a cached key), signed by the
 *  ROOT key (earliest non-revoked). Android pins the root kid +
 *  fingerprint in the APK and only trusts ACTIVE/ROTATING keys from
 *  a root-signed, fresh list — never keys asserted by this endpoint
 *  alone. No root key = error, never unsigned 200. */
export async function GET(req: NextRequest) {
  const keys = await db.signingKey.findMany({
    orderBy: { createdAt: "asc" },
    select: { kid: true, publicKeyBase64: true, status: true, createdAt: true },
  });
  return signedJson(
    req,
    { keys: keys.map((k) => ({ ...k, algorithm: "Ed25519" })) },
    "ROOT",
  );
}
