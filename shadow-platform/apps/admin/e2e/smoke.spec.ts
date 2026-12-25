import { expect, test } from "@playwright/test";

/** Smoke: login gate + TOTP fields render; unauthenticated module
 *  routes redirect to /login. Full Login+2FA -> model -> simulator ->
 *  approval -> audit flow runs against a deployed API with
 *  ADMIN_E2E_EMAIL / ADMIN_E2E_PASSWORD / ADMIN_E2E_TOTP set. */
test("login page shows email, password and TOTP", async ({ page }) => {
  await page.goto("/login");
  await expect(page.getByText("Shadow Admin")).toBeVisible();
  await expect(page.getByLabel(/Email/)).toBeVisible();
  await expect(page.getByLabel(/Password/)).toBeVisible();
  await expect(page.getByLabel(/TOTP/)).toBeVisible();
});

test("unauthenticated dashboard redirects to login", async ({ page }) => {
  await page.goto("/");
  await expect(page).toHaveURL(/\/login/);
});

test("full admin flow", async ({ page }) => {
  test.skip(!process.env.ADMIN_E2E_EMAIL, "needs deployed API + e2e admin credentials");
  await page.goto("/login");
  await page.getByLabel(/Email/).fill(process.env.ADMIN_E2E_EMAIL!);
  await page.getByLabel(/Password/).fill(process.env.ADMIN_E2E_PASSWORD!);
  if (process.env.ADMIN_E2E_TOTP) {
    await page.getByLabel(/TOTP/).fill(process.env.ADMIN_E2E_TOTP);
  }
  await page.getByRole("button", { name: "Sign in" }).click();
  await expect(page.getByText("Mission Control")).toBeVisible();
  await page.goto("/safety-rules");
  await expect(page.getByText("Historical impact simulator")).toBeVisible();
  await page.goto("/approvals");
  await expect(page.getByText("Two-Person Approval Queue")).toBeVisible();
  await page.goto("/audit-logs");
  await expect(page.getByText("Immutable audit trail")).toBeVisible();
});
