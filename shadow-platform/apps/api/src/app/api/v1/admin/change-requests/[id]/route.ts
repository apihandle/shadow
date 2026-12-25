import type { NextRequest } from "next/server";
import { z } from "zod";
import { db } from "@/lib/db";
import { apiError, json } from "@/lib/http";
import { audit, requireAdmin } from "@/lib/auth";
import { evaluateTwoPersonApproval } from "@/lib/logic";
import { dispatchAlerts } from "@/lib/services";
export const dynamic = "force-dynamic";
const Body = z.object({ decision: z.enum(["APPROVE", "REJECT"]) });
/** Two-person rule: a second admin approves; approval executes the action. */
export async function POST(req: NextRequest, ctx: { params: Promise<{ id: string }> }) {
  const auth = await requireAdmin(req, "change_requests:approve");
  if (!auth.ok) return auth.response;
  const { id } = await ctx.params;
  const parsed = Body.safeParse(await req.json().catch(() => null));
  if (!parsed.success) return apiError(req, "VALIDATION_ERROR", "decision APPROVE|REJECT required");
  const cr = await db.changeRequest.findUnique({ where: { id } });
  if (!cr) return apiError(req, "NOT_FOUND", "change request not found");
  const check = evaluateTwoPersonApproval({
    requestedByAdminId: cr.requestedByAdminId,
    approverAdminId: auth.admin.sub, status: cr.status,
  });
  if (!check.ok) return apiError(req, "TWO_PERSON_REQUIRED", check.reason);
  if (parsed.data.decision === "REJECT") {
    const row = await db.changeRequest.update({
      where: { id },
      data: { status: "REJECTED", approvedByAdminId: auth.admin.sub, resolvedAt: new Date() },
    });
    await audit(req, auth.admin.sub, "ChangeRequest.reject", "ChangeRequest", id, cr.reason);
    return json(req, row);
  }
  const payload = (cr.payloadJson ?? {}) as Record<string, unknown>;
  if (cr.actionType === "KILL_SWITCH" || cr.actionType === "FORCE_UPDATE") {
    await db.appRelease.update({
      where: { id: cr.targetEntityId },
      data: cr.actionType === "KILL_SWITCH"
        ? { isKillSwitched: payload.value !== false }
        : { isForceUpdate: payload.value !== false },
    });
  } else if (cr.actionType === "ROLE_ESCALATION") {
    await db.adminUser.update({
      where: { id: cr.targetEntityId },
      data: { role: (payload.role as never) ?? "VIEWER" },
    });
  } else if (cr.actionType === "KEY_ROTATION") {
    await db.signingKey.updateMany({
      where: { status: "ACTIVE" }, data: { status: "ROTATING", rotatedAt: new Date() },
    });
    const { generateSigningKey, encryptWithKeystore } = await import("@/lib/crypto");
    const key = generateSigningKey();
    await db.signingKey.create({
      data: {
        kid: key.kid, publicKeyBase64: key.publicKeyBase64,
        privateKeyEncrypted: encryptWithKeystore(key.privateKeyPem), status: "ACTIVE",
      },
    });
  }
  const row = await db.changeRequest.update({
    where: { id },
    data: { status: "EXECUTED", approvedByAdminId: auth.admin.sub, resolvedAt: new Date() },
  });
  await audit(req, auth.admin.sub, "ChangeRequest.execute", "ChangeRequest", id, cr.reason);
  await dispatchAlerts("change_request.executed", { id, actionType: cr.actionType });
  return json(req, row);
}
