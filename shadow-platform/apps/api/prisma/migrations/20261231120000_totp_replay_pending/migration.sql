-- v1.5.22: TOTP replay protection + pending enrollment (begin must not
-- disable the working TOTP before confirm), plus indexes backing the
-- DB-backed public support/telemetry rate caps.
ALTER TABLE "admin_users" ADD COLUMN IF NOT EXISTS "totpPendingSecretEncrypted" TEXT;
ALTER TABLE "admin_users" ADD COLUMN IF NOT EXISTS "totpLastUsedStep" INTEGER;
CREATE INDEX IF NOT EXISTS "telemetry_events_createdAt_idx" ON "telemetry_events"("createdAt");
CREATE INDEX IF NOT EXISTS "support_tickets_email_createdAt_idx" ON "support_tickets"("email", "createdAt");
CREATE INDEX IF NOT EXISTS "support_tickets_createdAt_idx" ON "support_tickets"("createdAt");
