import type { NextConfig } from "next";
const nextConfig: NextConfig = {
  transpilePackages: ["@shadow/shared"],
  serverExternalPackages: ["@prisma/client", "@node-rs/argon2"],
};
export default nextConfig;
