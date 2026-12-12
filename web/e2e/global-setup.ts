import { BASE, ENROLL, startServer } from "./server";

export default async function globalSetup() {
  // Share the generated token with the test workers.
  process.env.NW_E2E_ENROLL = ENROLL;
  process.stdout.write(startServer());
  // On Windows the server runs in WSL; wait until localhost forwarding answers.
  for (let i = 0; i < 50; i++) {
    try {
      if ((await fetch(`${BASE}/healthz`)).ok) return;
    } catch {
      // not reachable yet
    }
    await new Promise((r) => setTimeout(r, 200));
  }
  throw new Error(`server not reachable at ${BASE}`);
}
