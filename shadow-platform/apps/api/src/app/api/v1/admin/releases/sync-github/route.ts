import type { NextRequest } from "next/server";
import { z } from "zod";
import { db } from "@/lib/db";
import { apiError, json, log } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
import { mapGithubRelease, type GithubRelease } from "@/lib/super-admin";
export const dynamic = "force-dynamic";

const Body = z.object({
  // tag -> versionCode, for tags/assets without an explicit code marker.
  versionCodeByTag: z.record(z.string(), z.number().int().positive()).default({}),
}).default({});

/** Sync GitHub releases (apihandle/shadow) into DRAFT AppRelease rows.
 *  Public repo: no token needed; GITHUB_TOKEN used only if configured
 *  (raises rate limit) and never echoed. Existing live/archived releases
 *  are never overwritten; drafts get refreshed metadata. A release whose
 *  versionCode cannot be determined is reported, not guessed. */
export async function POST(req: NextRequest) {
  const auth = await requireAdmin(req, "releases:write");
  if (!auth.ok) return auth.response;
  const parsed = Body.safeParse((await req.json().catch(() => null)) ?? {});
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", parsed.error.issues[0].message);

  const headers: Record<string, string> = {
    Accept: "application/vnd.github+json",
    "User-Agent": "shadow-super-admin",
    "X-GitHub-Api-Version": "2022-11-28",
  };
  if (process.env.GITHUB_TOKEN) headers.Authorization = `Bearer ${process.env.GITHUB_TOKEN}`;

  let res: Response;
  try {
    res = await fetch(
      "https://api.github.com/repos/apihandle/shadow/releases?per_page=30",
      { headers, signal: AbortSignal.timeout(15_000) },
    );
  } catch (err) {
    log("error", "github sync fetch failed", { err: String(err) });
    return apiError(req, "INTERNAL_ERROR", "GitHub unreachable");
  }
  if (res.status === 403 || res.status === 429) {
    const reset = res.headers.get("x-ratelimit-reset");
    return apiError(req, "RATE_LIMITED",
      `GitHub rate limit hit${reset ? `; resets at ${new Date(Number(reset) * 1000).toISOString()}` : ""}`);
  }
  if (!res.ok) return apiError(req, "INTERNAL_ERROR", `GitHub responded ${res.status}`);

  const releases = (await res.json()) as GithubRelease[];
  const created: string[] = [];
  const updated: string[] = [];
  const skipped: { tag: string; reason: string }[] = [];

  for (const rel of releases) {
    if (rel.draft) { skipped.push({ tag: rel.tag_name, reason: "github draft" }); continue; }
    const mapped = mapGithubRelease(rel, parsed.data.versionCodeByTag);
    if ("skip" in mapped) { skipped.push({ tag: mapped.tag, reason: mapped.skip }); continue; }

    const existing = await db.appRelease.findUnique({
      where: { versionName: mapped.versionName },
    });
    if (existing) {
      if (existing.status !== "DRAFT") {
        skipped.push({ tag: mapped.tag, reason: `already ${existing.status}; not overwritten` });
        continue;
      }
      await db.appRelease.update({
        where: { id: existing.id },
        data: {
          channel: mapped.channel, apkUrl: mapped.apkUrl, sizeBytes: mapped.sizeBytes,
          changelogMd: mapped.changelogMd, githubTag: mapped.tag,
          ...(mapped.sha256 ? { sha256: mapped.sha256 } : {}),
          ...(mapped.versionCode ? { versionCode: mapped.versionCode } : {}),
        },
      });
      updated.push(mapped.versionName);
      continue;
    }
    if (mapped.versionCode === null) {
      skipped.push({
        tag: mapped.tag,
        reason: "versionCode unknown (no +code in tag, no vc marker in asset); "
          + "re-run with versionCodeByTag",
      });
      continue;
    }
    const codeClash = await db.appRelease.findUnique({
      where: { versionCode: mapped.versionCode },
    });
    if (codeClash) {
      skipped.push({
        tag: mapped.tag,
        reason: `versionCode ${mapped.versionCode} already used by ${codeClash.versionName}`,
      });
      continue;
    }
    await db.appRelease.create({
      data: {
        versionName: mapped.versionName,
        versionCode: mapped.versionCode,
        channel: mapped.channel,
        apkUrl: mapped.apkUrl,
        sha256: mapped.sha256, // may be "" — publish guard blocks until set
        sizeBytes: mapped.sizeBytes,
        changelogMd: mapped.changelogMd,
        status: "DRAFT",
        rolloutPercentage: 0,
        githubTag: mapped.tag,
      },
    });
    created.push(mapped.versionName);
  }

  await audit(req, auth.admin.sub, "AppRelease.sync_github", "AppRelease", "",
    `created=${created.length} updated=${updated.length} skipped=${skipped.length}`,
    undefined, { created, updated, skipped });
  return json(req, { created, updated, skipped, fetched: releases.length });
}
