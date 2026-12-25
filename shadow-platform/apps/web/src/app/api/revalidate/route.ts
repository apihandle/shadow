import { revalidatePath } from "next/cache";
import { NextResponse, type NextRequest } from "next/server";
import { timingSafeEqual } from "node:crypto";

export const dynamic = "force-dynamic";

/** On-demand ISR purge, called by the admin API after release/model
 *  updates. Secured by WEB_REVALIDATE_SECRET (Vercel env var only). */
export async function POST(req: NextRequest) {
  const secret = process.env.WEB_REVALIDATE_SECRET ?? "";
  const given = req.headers.get("x-revalidate-secret") ?? "";
  const a = Buffer.from(secret); const b = Buffer.from(given);
  if (!secret || a.length !== b.length || !timingSafeEqual(a, b)) {
    return NextResponse.json({ error: "unauthorized" }, { status: 401 });
  }
  const body = await req.json().catch(() => ({}));
  const paths: string[] = Array.isArray(body?.paths)
    ? body.paths.filter((p: unknown) => typeof p === "string" && p.startsWith("/"))
    : [typeof body?.path === "string" ? body.path : "/"];
  for (const path of paths) revalidatePath(path);
  return NextResponse.json({ revalidated: paths, at: new Date().toISOString() });
}
