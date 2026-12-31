import { describe, expect, it } from "vitest";
import {
  announcementMatchesVersion, crashFingerprint, deriveReleaseStatus,
  envReadiness, mapGithubRelease, parseExplicitVersionCode,
  planReleaseAction, sanitizeCrashSummary, toCsv,
  RemoteConfigSchema, type ReleaseLike,
} from "./super-admin";
import { SlidingWindowLimiter, originAllowed } from "./guards";

const SHA = "a".repeat(64);
const base: ReleaseLike = {
  status: "DRAFT", publishedAt: null, rolloutPercentage: 0,
  sha256: SHA, apkUrl: "https://example.com/app.apk",
  channel: "STABLE", versionCode: 25,
};

describe("release lifecycle", () => {
  it("publish defaults rollout to 100 and stamps publishedAt", () => {
    const plan = planReleaseAction(base, "publish");
    expect(plan.ok).toBe(true);
    expect(plan.data?.status).toBe("PUBLISHED");
    expect(plan.data?.rolloutPercentage).toBe(100);
    expect(plan.data?.publishedAt).toBeInstanceOf(Date);
  });
  it("stage clamps rollout to 1..99", () => {
    expect(planReleaseAction(base, "stage", { rolloutPercentage: 100 })
      .data?.rolloutPercentage).toBe(99);
    expect(planReleaseAction(base, "stage", {}).data?.rolloutPercentage).toBe(10);
  });
  it("blocks publish when sha256 unknown (github draft without digest)", () => {
    const plan = planReleaseAction({ ...base, sha256: "" }, "publish");
    expect(plan.ok).toBe(false);
    expect(plan.reason).toContain("sha256");
  });
  it("archive keeps publishedAt history, zeroes rollout", () => {
    const publishedAt = new Date("2026-12-01T00:00:00Z");
    const plan = planReleaseAction(
      { ...base, status: "PUBLISHED", publishedAt, rolloutPercentage: 100 }, "archive");
    expect(plan.data).toMatchObject({ status: "ARCHIVED", publishedAt, rolloutPercentage: 0 });
  });
  it("rollback requires previously published and archives newer live", () => {
    expect(planReleaseAction(base, "rollback").ok).toBe(false);
    const plan = planReleaseAction(
      { ...base, status: "ARCHIVED", publishedAt: new Date() }, "rollback");
    expect(plan.ok).toBe(true);
    expect(plan.archiveOthersAboveVersionCode).toBe(25);
    expect(plan.data?.rolloutPercentage).toBe(100);
  });
  it("derives legacy status from publishedAt + rollout", () => {
    expect(deriveReleaseStatus(null, 0)).toBe("DRAFT");
    expect(deriveReleaseStatus(new Date(), 25)).toBe("STAGED");
    expect(deriveReleaseStatus(new Date(), 100)).toBe("PUBLISHED");
    expect(deriveReleaseStatus(new Date(), 0)).toBe("PUBLISHED");
  });
});

describe("announcement targeting", () => {
  const a = { targetMinVersionCode: 20, targetMaxVersionCode: 25 };
  it("window inclusive, null unbounded, no version = unfiltered", () => {
    expect(announcementMatchesVersion(a, 20)).toBe(true);
    expect(announcementMatchesVersion(a, 25)).toBe(true);
    expect(announcementMatchesVersion(a, 19)).toBe(false);
    expect(announcementMatchesVersion(a, 26)).toBe(false);
    expect(announcementMatchesVersion(
      { targetMinVersionCode: null, targetMaxVersionCode: null }, 1)).toBe(true);
    expect(announcementMatchesVersion(a, null)).toBe(true);
  });
});

describe("crash sanitize + fingerprint", () => {
  it("strips emails, urls, tokens, paths, long numbers", () => {
    const s = sanitizeCrashSummary(
      "NPE for user@example.com at https://x.y/z?token=abc123 "
      + "path /data/user/0/com.shadow/files id 9876543210 "
      + "key abcdef0123456789abcdef0123456789");
    expect(s).not.toContain("user@example.com");
    expect(s).not.toContain("token=abc123");
    expect(s).not.toContain("/data/user");
    expect(s).not.toContain("9876543210");
    expect(s).toContain("<email>");
  });
  it("fingerprint stable across volatile numbers, differs by crash", () => {
    const f1 = crashFingerprint(sanitizeCrashSummary("NullPointer at line 42 in Foo"));
    const f2 = crashFingerprint(sanitizeCrashSummary("NullPointer at line 97 in Foo"));
    const f3 = crashFingerprint(sanitizeCrashSummary("IllegalState in Bar"));
    expect(f1).toBe(f2);
    expect(f1).not.toBe(f3);
    expect(f1).toMatch(/^[a-f0-9]{64}$/);
  });
});

describe("github release mapping", () => {
  const rel = {
    tag_name: "v1.5.13", name: "Nova", body: "notes", prerelease: false,
    draft: false, published_at: "2026-12-29T00:00:00Z",
    assets: [{
      name: "nova.apk", browser_download_url: "https://gh/nova.apk",
      size: 123, digest: `sha256:${SHA}`,
    }],
  };
  it("does not guess versionCode from semver", () => {
    const m = mapGithubRelease(rel);
    expect("skip" in m).toBe(false);
    if (!("skip" in m)) {
      expect(m.versionName).toBe("1.5.13");
      expect(m.versionCode).toBeNull();
      expect(m.sha256).toBe(SHA);
      expect(m.sizeBytes).toBe(123n);
    }
  });
  it("explicit markers and overrides give versionCode", () => {
    expect(parseExplicitVersionCode("v1.5.13+25", "nova.apk")).toBe(25);
    expect(parseExplicitVersionCode("v1.5.13", "nova-vc25.apk")).toBe(25);
    expect(parseExplicitVersionCode("v1.5.13", "nova.apk")).toBeNull();
    const m = mapGithubRelease(rel, { "v1.5.13": 25 });
    if (!("skip" in m)) expect(m.versionCode).toBe(25);
  });
  it("skips releases without apk, missing digest -> empty sha", () => {
    expect(mapGithubRelease({ ...rel, assets: [] })).toMatchObject({ skip: "no .apk asset" });
    const m = mapGithubRelease({
      ...rel, assets: [{ ...rel.assets[0], digest: null }],
    });
    if (!("skip" in m)) expect(m.sha256).toBe("");
  });
});

describe("csv + env readiness + remote config", () => {
  it("escapes csv fields", () => {
    expect(toCsv(["a", "b"], [["x,y", 'q"z'], [1, null]]))
      .toBe('a,b\r\n"x,y","q""z"\r\n1,\r\n');
  });
  it("env readiness returns booleans only", () => {
    const r = envReadiness({ DATABASE_URL: "postgresql://secret-value-here" });
    expect(r.ready).toBe(false);
    expect(JSON.stringify(r)).not.toContain("secret-value");
    expect(r.vars.find((v) => v.key === "DATABASE_URL"))
      .toMatchObject({ required: true, present: true });
    expect(r.vars.find((v) => v.key === "GITHUB_TOKEN"))
      .toMatchObject({ required: false, present: false });
  });
  it("remote config defaults + strict keys", () => {
    const d = RemoteConfigSchema.parse({});
    expect(d.safetyEnabled).toBe(true);
    expect(d.duplexBeta).toBe(false);
    expect(RemoteConfigSchema.safeParse({ nope: true }).success).toBe(false);
  });
});

describe("guards", () => {
  it("origin check: no origin passes, listed passes, others blocked", () => {
    const allowed = ["https://shadowx-seven.vercel.app"];
    expect(originAllowed(null, allowed)).toBe(true);
    expect(originAllowed("https://shadowx-seven.vercel.app", allowed)).toBe(true);
    expect(originAllowed("https://evil.example", allowed)).toBe(false);
  });
  it("sliding window limiter blocks then recovers", () => {
    const limiter = new SlidingWindowLimiter(2, 1000);
    expect(limiter.check("k", 0).allowed).toBe(true);
    expect(limiter.check("k", 100).allowed).toBe(true);
    const blocked = limiter.check("k", 200);
    expect(blocked.allowed).toBe(false);
    expect(blocked.retryAfterSeconds).toBe(1);
    expect(limiter.check("k", 1100).allowed).toBe(true);
    expect(limiter.check("other", 200).allowed).toBe(true);
  });
});

import { etagForBody, ifNoneMatchHits } from "./crypto";
describe("etag conditional requests", () => {
  it("strong quoted sha256 tag, stable for same body", () => {
    expect(etagForBody("{}")).toMatch(/^"[a-f0-9]{64}"$/);
    expect(etagForBody("{}")).toBe(etagForBody("{}"));
    expect(etagForBody("{}")).not.toBe(etagForBody('{"a":1}'));
  });
  it("if-none-match: exact, weak, list, star, miss", () => {
    const tag = etagForBody("body");
    expect(ifNoneMatchHits(tag, tag)).toBe(true);
    expect(ifNoneMatchHits(`W/${tag}`, tag)).toBe(true);
    expect(ifNoneMatchHits(`"other", ${tag}`, tag)).toBe(true);
    expect(ifNoneMatchHits("*", tag)).toBe(true);
    expect(ifNoneMatchHits('"other"', tag)).toBe(false);
    expect(ifNoneMatchHits(null, tag)).toBe(false);
    expect(ifNoneMatchHits("", tag)).toBe(false);
  });
});
