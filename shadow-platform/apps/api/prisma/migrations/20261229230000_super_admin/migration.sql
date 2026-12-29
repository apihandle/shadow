-- Super Admin upgrade (2026-12-29). Additive + backward-compatible only:
-- no drops, no renames, no NOT NULL without a default. Written with
-- IF NOT EXISTS / duplicate_object guards so a partial re-run is safe.

-- CreateEnum (guarded)
DO $$ BEGIN
  CREATE TYPE "ReleaseStatus" AS ENUM ('DRAFT', 'STAGED', 'PUBLISHED', 'ARCHIVED');
EXCEPTION WHEN duplicate_object THEN NULL;
END $$;

DO $$ BEGIN
  CREATE TYPE "CrashStatus" AS ENUM ('NEW', 'TRIAGED', 'RESOLVED', 'IGNORED');
EXCEPTION WHEN duplicate_object THEN NULL;
END $$;

-- AlterTable: app_releases lifecycle + build provenance.
-- rolloutPercentage already exists and stays the single rollout field.
ALTER TABLE "app_releases" ADD COLUMN IF NOT EXISTS "status" "ReleaseStatus" NOT NULL DEFAULT 'DRAFT';
ALTER TABLE "app_releases" ADD COLUMN IF NOT EXISTS "minSdk" INTEGER NOT NULL DEFAULT 26;
ALTER TABLE "app_releases" ADD COLUMN IF NOT EXISTS "certFingerprint" TEXT NOT NULL DEFAULT '';
ALTER TABLE "app_releases" ADD COLUMN IF NOT EXISTS "zipalignVerified" BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE "app_releases" ADD COLUMN IF NOT EXISTS "githubTag" TEXT;

-- Backfill legacy rows: publishedAt set => PUBLISHED (partial rollout => STAGED).
-- Only touches rows still at the DRAFT default, so re-running is a no-op and
-- an admin-set ARCHIVED/PUBLISHED status is never overwritten.
UPDATE "app_releases"
SET "status" = CASE
  WHEN "rolloutPercentage" > 0 AND "rolloutPercentage" < 100 THEN 'STAGED'::"ReleaseStatus"
  ELSE 'PUBLISHED'::"ReleaseStatus"
END
WHERE "status" = 'DRAFT' AND "publishedAt" IS NOT NULL;

CREATE INDEX IF NOT EXISTS "app_releases_status_versionCode_idx"
  ON "app_releases" ("status", "versionCode");

-- AlterTable: announcements version targeting (null = unbounded).
ALTER TABLE "announcements" ADD COLUMN IF NOT EXISTS "targetMinVersionCode" INTEGER;
ALTER TABLE "announcements" ADD COLUMN IF NOT EXISTS "targetMaxVersionCode" INTEGER;

-- CreateTable: remote_config (singleton row, id = 'singleton')
CREATE TABLE IF NOT EXISTS "remote_config" (
    "id" TEXT NOT NULL DEFAULT 'singleton',
    "defaultModel" TEXT NOT NULL DEFAULT '',
    "duplexBeta" BOOLEAN NOT NULL DEFAULT false,
    "wakeWordEnabled" BOOLEAN NOT NULL DEFAULT false,
    "studyModeEnabled" BOOLEAN NOT NULL DEFAULT false,
    "hudEnabled" BOOLEAN NOT NULL DEFAULT false,
    "screenControlEnabled" BOOLEAN NOT NULL DEFAULT false,
    "safetyEnabled" BOOLEAN NOT NULL DEFAULT true,
    "maintenanceBanner" TEXT NOT NULL DEFAULT '',
    "versionRulesJson" JSONB NOT NULL DEFAULT '{}',
    "updatedByAdminId" TEXT,
    "createdAt" TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt" TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT "remote_config_pkey" PRIMARY KEY ("id")
);

-- CreateTable: install_heartbeats (anonymous, hash only)
CREATE TABLE IF NOT EXISTS "install_heartbeats" (
    "id" TEXT NOT NULL,
    "installHash" TEXT NOT NULL,
    "appVersionCode" INTEGER NOT NULL,
    "androidApi" INTEGER NOT NULL,
    "abi" TEXT NOT NULL DEFAULT '',
    "heartbeatCount" INTEGER NOT NULL DEFAULT 1,
    "firstSeenAt" TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "lastSeenAt" TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT "install_heartbeats_pkey" PRIMARY KEY ("id")
);
CREATE UNIQUE INDEX IF NOT EXISTS "install_heartbeats_installHash_key"
  ON "install_heartbeats" ("installHash");
CREATE INDEX IF NOT EXISTS "install_heartbeats_lastSeenAt_idx"
  ON "install_heartbeats" ("lastSeenAt");
CREATE INDEX IF NOT EXISTS "install_heartbeats_appVersionCode_lastSeenAt_idx"
  ON "install_heartbeats" ("appVersionCode", "lastSeenAt");
CREATE INDEX IF NOT EXISTS "install_heartbeats_abi_lastSeenAt_idx"
  ON "install_heartbeats" ("abi", "lastSeenAt");

-- CreateTable: crash_reports (deduplicated by fingerprint)
CREATE TABLE IF NOT EXISTS "crash_reports" (
    "id" TEXT NOT NULL,
    "fingerprint" TEXT NOT NULL,
    "appVersionCode" INTEGER NOT NULL,
    "androidApi" INTEGER NOT NULL,
    "abi" TEXT NOT NULL DEFAULT '',
    "summary" TEXT NOT NULL,
    "status" "CrashStatus" NOT NULL DEFAULT 'NEW',
    "occurrenceCount" INTEGER NOT NULL DEFAULT 1,
    "firstSeenAt" TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "lastSeenAt" TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "createdAt" TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    "updatedAt" TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT "crash_reports_pkey" PRIMARY KEY ("id")
);
CREATE UNIQUE INDEX IF NOT EXISTS "crash_reports_fingerprint_key"
  ON "crash_reports" ("fingerprint");
CREATE INDEX IF NOT EXISTS "crash_reports_status_lastSeenAt_idx"
  ON "crash_reports" ("status", "lastSeenAt");
CREATE INDEX IF NOT EXISTS "crash_reports_appVersionCode_lastSeenAt_idx"
  ON "crash_reports" ("appVersionCode", "lastSeenAt");
