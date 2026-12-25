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
