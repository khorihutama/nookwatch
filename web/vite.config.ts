import { defineConfig } from "vitest/config";
import react from "@vitejs/plugin-react";

// In development the Go server runs on 127.0.0.1:8080 (WSL). The proxy keeps
// the PWA same-origin with the API, exactly like the self-hosted build.
const api = process.env.NW_DEV_API ?? "http://127.0.0.1:8080";

export default defineConfig({
  plugins: [react()],
  server: {
    host: "127.0.0.1",
    proxy: {
      "/api": { target: api, ws: true },
      "/healthz": { target: api },
    },
  },
  build: {
    target: "es2022",
    sourcemap: false,
  },
  test: {
    include: ["src/**/*.test.ts", "src/**/*.test.tsx"],
    environment: "node",
  },
});
