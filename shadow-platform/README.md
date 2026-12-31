# Shadow Platform (Phase 9 — Backend Control Plane)

pnpm Turborepo monorepo for the Shadow ecosystem, adapted for
**Vercel + Supabase** (web https://shadowx-seven.vercel.app, API https://shadowx-api-bice.vercel.app).
The Android app stays at the repository root, untouched.

```
shadow-platform/
├── packages/shared/   # Zod DTOs, RBAC matrix, cursor pagination, BigInt helpers
└── apps/api/          # Next.js API routes (Vercel) + Prisma (Supabase Postgres)
    ├── prisma/        # schema.prisma (16 tables) + idempotent seed.ts
    ├── vercel.json    # Cron: mirror-health 15m, canary 10m, publish 5m, rollup nightly
    └── src/app/api/   # healthz/readyz/metrics, v1/public, v1/admin, v1/cron
```

## Stack mapping (from the original Fastify/Redis design)

| Original | Vercel + Supabase |
|---|---|
| Fastify 5 API | Next.js route handlers in `apps/api` |
| PostgreSQL 16 + Prisma | Supabase PostgreSQL + Prisma (`DATABASE_URL` pooled, `DIRECT_URL` direct) |
| Redis SSE Pub/Sub | Supabase Realtime on `audit_logs` + authenticated SSE endpoint |
| BullMQ workers | Vercel Cron routes (`/api/v1/cron/*`, `CRON_SECRET` bearer) |
| Redis rate limiting | Audit-log-backed brute-force lockout (5 fails → 15m exponential) |

## Security

- Ed25519-signed sync payloads: `X-Shadow-Signature`, `X-Shadow-Key-Id`,
  `X-Shadow-Timestamp`; multi-key rotation via `GET /api/v1/public/keys`
  (ACTIVE / ROTATING / REVOKED), private keys AES-256-GCM encrypted.
- Argon2id passwords, 15-minute JWT access tokens, rotating
  `HttpOnly; Secure; SameSite=Strict` refresh cookie, CSRF double-submit,
  mandatory TOTP 2FA, IP allowlist, RBAC permission matrix in `@shadow/shared`.
- Two-person approval queue for kill-switch / force-update / role
  escalation / key rotation; PolicySnapshot capture + 1-click rollback;
  Emergency Read-Only Maintenance Mode (signed reads stay online).
- `Idempotency-Key` on mutations, cursor pagination, Prometheus `/api/metrics`
  behind a bearer token, fail-fast Zod env validation. Zero mock data —
  every endpoint reads/writes real tables.

## Run

```bash
pnpm install
cp .env.example .env   # fill Supabase + secrets
pnpm --filter @shadow/api exec prisma migrate deploy
pnpm --filter @shadow/api db:seed
pnpm build && pnpm test
```

Deploy: Vercel project root = `shadow-platform/apps/api`, domain
`shadowx-api-bice.vercel.app`, env vars from `.env.example`, `CRON_SECRET` set so
Vercel Cron can call the cron routes.
