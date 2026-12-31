import { describe, expect, it } from "vitest";
import {
  decodeCursor, encodeCursor, hasPermission, jsonSafe, paginate, parseBigInt,
} from "@shadow/shared";
import { generateSigningKey, signPayload, verifyPayload } from "./crypto";
import {
  evaluateCanary, evaluateLockout, evaluateTwoPersonApproval,
  planRollback, simulateSafetyRules,
} from "./logic";

describe("Ed25519 signing + key rotation", () => {
  it("signs and verifies a payload", () => {
    const key = generateSigningKey();
    const body = JSON.stringify({ models: [] });
    const sig = signPayload(key.privateKeyPem, "1735000000", body);
    expect(verifyPayload(key.publicKeyBase64, "1735000000", body, sig)).toBe(true);
  });
  it("rejects tampered body and wrong timestamp", () => {
    const key = generateSigningKey();
    const sig = signPayload(key.privateKeyPem, "1735000000", "original");
    expect(verifyPayload(key.publicKeyBase64, "1735000000", "tampered", sig)).toBe(false);
    expect(verifyPayload(key.publicKeyBase64, "1735000001", "original", sig)).toBe(false);
  });
  it("old ROTATING key still verifies after a new ACTIVE key is issued", () => {
    const oldKey = generateSigningKey();
    const newKey = generateSigningKey();
    expect(oldKey.kid).not.toBe(newKey.kid);
    const sig = signPayload(oldKey.privateKeyPem, "1735000000", "catalog");
    // Android fetches both keys from /public/keys and tries each kid.
    const keys = [newKey, oldKey];
    expect(keys.some((k) => verifyPayload(k.publicKeyBase64, "1735000000", "catalog", sig))).toBe(true);
  });
});

describe("Canary auto-halt", () => {
  it("halts partial rollout above 2% crash rate with enough syncs", () => {
    const d = evaluateCanary({ rolloutPercentage: 25, syncCount: 1000, crashCount: 30 });
    expect(d.halt).toBe(true);
    expect(d.crashRate).toBeCloseTo(0.03);
  });
  it("does not halt below minimum syncs or at full rollout", () => {
    expect(evaluateCanary({ rolloutPercentage: 25, syncCount: 40, crashCount: 10 }).halt).toBe(false);
    expect(evaluateCanary({ rolloutPercentage: 100, syncCount: 1000, crashCount: 100 }).halt).toBe(false);
    expect(evaluateCanary({ rolloutPercentage: 0, syncCount: 1000, crashCount: 100 }).halt).toBe(false);
  });
  it("does not halt at exactly 2%", () => {
    expect(evaluateCanary({ rolloutPercentage: 50, syncCount: 1000, crashCount: 20 }).halt).toBe(false);
  });
});

describe("Brute-force lockout", () => {
  const now = new Date("2026-12-25T10:00:00Z");
  it("locks after 5 failures for 15 minutes", () => {
    const d = evaluateLockout({
      failedAttempts: 5, lastFailureAt: new Date("2026-12-25T09:55:00Z"), now,
    });
    expect(d.locked).toBe(true);
    expect(d.retryAfterSeconds).toBe(600);
  });
  it("cooldown doubles per extra failure and expires", () => {
    expect(evaluateLockout({
      failedAttempts: 6, lastFailureAt: new Date("2026-12-25T09:55:00Z"), now,
    }).retryAfterSeconds).toBe(1500);
    expect(evaluateLockout({
      failedAttempts: 5, lastFailureAt: new Date("2026-12-25T09:40:00Z"), now,
    }).locked).toBe(false);
    expect(evaluateLockout({ failedAttempts: 4, lastFailureAt: now, now }).locked).toBe(false);
  });
});

describe("Two-person approval", () => {
  it("requester cannot approve own change", () => {
    expect(evaluateTwoPersonApproval({
      requestedByAdminId: "a", approverAdminId: "a", status: "PENDING",
    }).ok).toBe(false);
  });
  it("second admin can approve a pending request once", () => {
    expect(evaluateTwoPersonApproval({
      requestedByAdminId: "a", approverAdminId: "b", status: "PENDING",
    }).ok).toBe(true);
    expect(evaluateTwoPersonApproval({
      requestedByAdminId: "a", approverAdminId: "b", status: "EXECUTED",
    }).ok).toBe(false);
  });
});

describe("Cursor pagination + BigInt", () => {
  it("paginates with opaque cursors", () => {
    const rows = Array.from({ length: 26 }, (_, i) => ({ id: `id-${i}` }));
    const page = paginate(rows, 25);
    expect(page.data).toHaveLength(25);
    expect(page.hasMore).toBe(true);
    expect(decodeCursor(page.nextCursor!)).toBe("id-24");
    expect(encodeCursor("id-24")).toBe(page.nextCursor);
    const last = paginate(rows.slice(25), 25);
    expect(last.hasMore).toBe(false);
    expect(last.nextCursor).toBeNull();
  });
  it("serializes BigInt sizeBytes as string", () => {
    expect(jsonSafe({ sizeBytes: 2104932768n })).toEqual({ sizeBytes: "2104932768" });
    expect(parseBigInt("2104932768")).toBe(2104932768n);
    expect(() => parseBigInt("1.5")).toThrow();
  });
});

describe("RBAC + safety simulation + rollback plan", () => {
  it("enforces the permission matrix", () => {
    expect(hasPermission("SUPER_ADMIN", "keys:rotate")).toBe(true);
    expect(hasPermission("VIEWER", "models:write")).toBe(false);
    expect(hasPermission("MODERATOR", "safety:write")).toBe(true);
    expect(hasPermission("RELEASE_MANAGER", "releases:kill_switch")).toBe(false);
  });
  it("simulates keyword and regex rules by priority", () => {
    const rules = [
      { name: "pay", pattern: "pay", matchType: "KEYWORD", riskLevel: "CONFIRM_REQUIRED", category: "PAYMENT", priority: 50, isActive: true },
      { name: "otp", pattern: "\\botp\\b", matchType: "REGEX", riskLevel: "BLOCKED", category: "CREDENTIAL", priority: 100, isActive: true },
    ];
    const results = simulateSafetyRules(rules, ["Enter OTP to pay", "Open settings"]);
    expect(results[0].matchedRule).toBe("otp");
    expect(results[0].riskLevel).toBe("BLOCKED");
    expect(results[1].matchedRule).toBeNull();
  });
  it("rollback plan strips ids and restores snapshot rows", () => {
    const plan = planRollback([{ id: "x", name: "pay", priority: 50 }]);
    expect(plan.deleteAll).toBe(true);
    expect(plan.restore).toEqual([{ name: "pay", priority: 50 }]);
  });
});

import {
  MAX_LOCKOUT_MINUTES, releaseEligibleFor, selectLatestRelease,
  totpStep, totpStepAcceptable, type PublicReleaseLike,
} from "./logic";
import { parseClientIp, parseOrigins } from "./guards";

describe("lockout cap (no permanent DoS)", () => {
  it("cooldown never exceeds the cap however many failures", () => {
    const now = new Date("2026-12-31T10:00:00Z");
    for (const failedAttempts of [5, 8, 20, 100]) {
      const d = evaluateLockout({ failedAttempts, lastFailureAt: now, now });
      expect(d.locked).toBe(true);
      expect(d.retryAfterSeconds).toBeLessThanOrEqual(MAX_LOCKOUT_MINUTES * 60);
    }
  });
});

describe("public release selection (kill-switch + staged rollout)", () => {
  const rel = (over: Partial<PublicReleaseLike>): PublicReleaseLike => ({
    versionCode: 31, status: "PUBLISHED", isKillSwitched: false,
    isForceUpdate: false, rolloutPercentage: 100,
    minSupportedVersionCode: 1, autoHaltedAt: null,
    publishedAt: new Date("2026-12-30T00:00:00Z"), ...over,
  });
  it("never serves STAGED/DRAFT/ARCHIVED or kill-switched", () => {
    for (const status of ["STAGED", "DRAFT", "ARCHIVED"]) {
      expect(releaseEligibleFor(rel({ status }), { bucket: 0 })).toBe(false);
    }
    expect(releaseEligibleFor(rel({ isKillSwitched: true }), { bucket: 0 })).toBe(false);
    expect(releaseEligibleFor(rel({ publishedAt: null }), { bucket: 0 })).toBe(false);
  });
  it("enforces rollout bucket deterministically with older fallback", () => {
    const newest = rel({ versionCode: 31, rolloutPercentage: 10 });
    const older = rel({ versionCode: 30, rolloutPercentage: 100 });
    expect(selectLatestRelease([newest, older], { bucket: 5 })?.versionCode).toBe(31);
    expect(selectLatestRelease([newest, older], { bucket: 50 })?.versionCode).toBe(30);
    expect(selectLatestRelease([newest], { bucket: 50 })).toBeNull();
    expect(releaseEligibleFor(rel({ rolloutPercentage: 0 }), { bucket: 0 })).toBe(false);
  });
  it("force below minSupported bypasses bucket, never kill-switch", () => {
    const forced = rel({
      rolloutPercentage: 0, isForceUpdate: true, minSupportedVersionCode: 30,
    });
    expect(releaseEligibleFor(forced, { bucket: 99, currentVersionCode: 29 })).toBe(true);
    expect(releaseEligibleFor(forced, { bucket: 99, currentVersionCode: 30 })).toBe(false);
    expect(releaseEligibleFor(
      { ...forced, isKillSwitched: true }, { bucket: 0, currentVersionCode: 1 },
    )).toBe(false);
  });
  it("halted partial rollout offers nothing new", () => {
    expect(releaseEligibleFor(
      rel({ rolloutPercentage: 50, autoHaltedAt: new Date() }), { bucket: 0 },
    )).toBe(false);
  });
});

describe("totp replay + client ip + origins", () => {
  it("step must strictly increase", () => {
    const step = totpStep(1_767_000_000_000, 0);
    expect(totpStepAcceptable(step, null)).toBe(true);
    expect(totpStepAcceptable(step, step)).toBe(false);
    expect(totpStepAcceptable(step, step + 1)).toBe(false);
    expect(totpStepAcceptable(step + 1, step)).toBe(true);
  });
  it("x-real-ip wins; spoofed first XFF entry is ignored", () => {
    const h = (m: Record<string, string>) => ({ get: (n: string) => m[n] ?? null });
    expect(parseClientIp(h({ "x-real-ip": "203.0.113.7" }))).toBe("203.0.113.7");
    expect(parseClientIp(h({
      "x-forwarded-for": "1.2.3.4, 198.51.100.9",
    }))).toBe("198.51.100.9");
    expect(parseClientIp(h({ "x-forwarded-for": "not-an-ip" }))).toBe("unknown");
    expect(parseClientIp(h({}))).toBe("unknown");
  });
  it("default CORS origins are the real web/admin origins", () => {
    expect(parseOrigins(undefined)).toEqual([
      "https://shadowx-seven.vercel.app",
      "https://shadowx-admin.vercel.app",
    ]);
  });
});
