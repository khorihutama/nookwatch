import { defineConfig } from "@playwright/test";

// End-to-end tests against the real Go server serving the production build
// (self-host mode). A dev-only camera simulator drives real WebRTC with
// Chrome's fake camera and microphone.
export default defineConfig({
  testDir: "./e2e",
  timeout: 180000,
  expect: { timeout: 15000 },
  fullyParallel: false,
  workers: 1,
  reporter: [["list"]],
  globalSetup: "./e2e/global-setup.ts",
  globalTeardown: "./e2e/global-teardown.ts",
  use: {
    browserName: "chromium",
    channel: "chrome",
    headless: true,
    serviceWorkers: "block",
    launchOptions: {
      args: [
        "--use-fake-device-for-media-stream",
        "--use-fake-ui-for-media-stream",
        // Real host candidates on loopback instead of mDNS names.
        "--disable-features=WebRtcHideLocalIpsWithMdns",
      ],
    },
  },
});
