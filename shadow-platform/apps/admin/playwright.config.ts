import { defineConfig } from "@playwright/test";
export default defineConfig({
  testDir: "./e2e",
  timeout: 30_000,
  use: { baseURL: process.env.ADMIN_BASE_URL ?? "http://localhost:3001" },
  webServer: process.env.ADMIN_BASE_URL ? undefined : {
    command: "pnpm start -p 3001",
    url: "http://localhost:3001/login",
    reuseExistingServer: true,
    timeout: 60_000,
  },
});
