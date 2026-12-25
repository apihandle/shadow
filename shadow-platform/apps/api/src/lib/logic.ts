/** Pure decision logic, unit-tested in src/lib/logic.test.ts.
 *  Route handlers and cron jobs call these; no DB access here. */

export interface CanaryInput {
  rolloutPercentage: number;
  syncCount: number;
  crashCount: number;
}
export interface CanaryDecision { halt: boolean; crashRate: number; reason: string }
/** Auto-halt a partial STABLE rollout when crash rate > 2% over >= 50 syncs. */
export function evaluateCanary(input: CanaryInput): CanaryDecision {
  const crashRate = input.syncCount > 0 ? input.crashCount / input.syncCount : 0;
  if (input.rolloutPercentage <= 0 || input.rolloutPercentage >= 100) {
    return { halt: false, crashRate, reason: "not a partial rollout" };
  }
  if (input.syncCount < 50) {
    return { halt: false, crashRate, reason: "below minimum 50 syncs" };
  }
  if (crashRate > 0.02) {
    return { halt: true, crashRate, reason: `crash rate ${(crashRate * 100).toFixed(2)}% > 2%` };
  }
  return { halt: false, crashRate, reason: "crash rate within threshold" };
}

export interface LockoutInput { failedAttempts: number; lastFailureAt: Date | null; now: Date }
export interface LockoutDecision { locked: boolean; retryAfterSeconds: number }
/** 5 failures -> 15m cooldown, doubling per extra failure (exponential). */
export function evaluateLockout(input: LockoutInput): LockoutDecision {
  if (input.failedAttempts < 5 || !input.lastFailureAt) {
    return { locked: false, retryAfterSeconds: 0 };
  }
  const cooldownMinutes = 15 * 2 ** (input.failedAttempts - 5);
  const unlockAt = input.lastFailureAt.getTime() + cooldownMinutes * 60_000;
  const remainingMs = unlockAt - input.now.getTime();
  return remainingMs > 0
    ? { locked: true, retryAfterSeconds: Math.ceil(remainingMs / 1000) }
    : { locked: false, retryAfterSeconds: 0 };
}

export interface TwoPersonInput {
  requestedByAdminId: string;
  approverAdminId: string;
  status: string;
}
/** A change request can only be approved by a different admin, once. */
export function evaluateTwoPersonApproval(input: TwoPersonInput): { ok: boolean; reason: string } {
  if (input.status !== "PENDING") return { ok: false, reason: `already ${input.status}` };
  if (input.requestedByAdminId === input.approverAdminId) {
    return { ok: false, reason: "requester cannot approve their own change" };
  }
  return { ok: true, reason: "second admin approved" };
}

export interface SafetyRuleLike {
  name: string; pattern: string; matchType: string;
  riskLevel: string; category: string; priority: number; isActive: boolean;
}
/** Simulate rules against sample texts (admin /safety-rules/simulate). */
export function simulateSafetyRules(
  rules: SafetyRuleLike[], samples: string[],
): { sample: string; matchedRule: string | null; riskLevel: string | null }[] {
  const active = rules.filter((r) => r.isActive).sort((a, b) => b.priority - a.priority);
  return samples.map((sample) => {
    for (const rule of active) {
      let matched = false;
      if (rule.matchType === "REGEX") {
        try { matched = new RegExp(rule.pattern, "i").test(sample); } catch { matched = false; }
      } else {
        matched = sample.toLowerCase().includes(rule.pattern.toLowerCase());
      }
      if (matched) return { sample, matchedRule: rule.name, riskLevel: rule.riskLevel };
    }
    return { sample, matchedRule: null, riskLevel: null };
  });
}

/** Rollback = restore the exact rule/flag set captured in a snapshot. */
export function planRollback<T extends { id?: string }>(
  snapshotPayload: T[],
): { deleteAll: true; restore: Omit<T, "id">[] } {
  return {
    deleteAll: true,
    restore: snapshotPayload.map(({ id: _id, ...rest }) => rest),
  };
}
