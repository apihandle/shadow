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
export const MAX_LOCKOUT_MINUTES = 60;
/** 5 failures -> 15m cooldown, doubling per extra failure, CAPPED at
 *  60m. Uncapped doubling let anyone who could trigger failures lock
 *  an account effectively forever (permanent DoS). Callers scope the
 *  failure count to (account + IP) and to IP alone, never to the
 *  account globally, so an attacker cannot lock the owner out from
 *  the owner's own address. */
export function evaluateLockout(input: LockoutInput): LockoutDecision {
  if (input.failedAttempts < 5 || !input.lastFailureAt) {
    return { locked: false, retryAfterSeconds: 0 };
  }
  const cooldownMinutes = Math.min(
    MAX_LOCKOUT_MINUTES, 15 * 2 ** (input.failedAttempts - 5),
  );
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

// ---------- Public release selection (kill-switch + staged rollout) ----

export interface PublicReleaseLike {
  versionCode: number;
  status: string;
  isKillSwitched: boolean;
  isForceUpdate: boolean;
  rolloutPercentage: number;
  minSupportedVersionCode: number;
  autoHaltedAt: Date | string | null;
  publishedAt: Date | string | null;
}

/** A release may be offered publicly only when PUBLISHED (never STAGED/
 *  DRAFT/ARCHIVED), not kill-switched, actually published, and — when
 *  the client sends its deterministic rollout bucket (0-99) — inside
 *  the rollout cohort. A halted partial rollout offers nothing new.
 *  Force-update below minSupportedVersionCode bypasses the bucket
 *  (security floor) but NEVER the kill-switch. Without a bucket (web
 *  download page) the newest published non-kill-switched release is
 *  shown; Android always sends bucket + currentVersionCode and also
 *  enforces eligibility locally. */
export function releaseEligibleFor(
  release: PublicReleaseLike,
  opts: { bucket?: number | null; currentVersionCode?: number | null; now?: Date } = {},
): boolean {
  if (release.status !== "PUBLISHED") return false;
  if (release.isKillSwitched) return false;
  if (!release.publishedAt) return false;
  const publishedAt = new Date(release.publishedAt).getTime();
  if (!Number.isFinite(publishedAt) || publishedAt > (opts.now ?? new Date()).getTime()) {
    return false;
  }
  const rollout = Math.min(100, Math.max(0, release.rolloutPercentage));
  if (release.autoHaltedAt && rollout < 100) return false;
  if (opts.bucket === undefined || opts.bucket === null) return true;
  const bucket = Math.min(99, Math.max(0, Math.floor(opts.bucket)));
  if (bucket < rollout) return true;
  return release.isForceUpdate
    && opts.currentVersionCode !== undefined && opts.currentVersionCode !== null
    && opts.currentVersionCode < release.minSupportedVersionCode;
}

/** Newest eligible release, falling back to older eligible ones when
 *  the newest is kill-switched / staged / outside the bucket. */
export function selectLatestRelease<T extends PublicReleaseLike>(
  releases: T[],
  opts: { bucket?: number | null; currentVersionCode?: number | null; now?: Date } = {},
): T | null {
  const eligible = releases
    .filter((r) => releaseEligibleFor(r, opts))
    .sort((a, b) => b.versionCode - a.versionCode);
  return eligible[0] ?? null;
}

// ---------- TOTP replay protection --------------------------------------

/** Absolute TOTP step for a validate() delta (-1/0/+1 window). A code
 *  is accepted only for a step strictly greater than the last used
 *  step, so the same 6-digit code can never be replayed inside its
 *  validity window. */
export function totpStep(nowMs: number, delta: number, periodSeconds = 30): number {
  return Math.floor(nowMs / 1000 / periodSeconds) + delta;
}
export function totpStepAcceptable(step: number, lastUsedStep: number | null): boolean {
  return lastUsedStep === null || step > lastUsedStep;
}
