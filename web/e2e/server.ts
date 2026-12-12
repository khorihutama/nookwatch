// Runs e2e/server.sh. On Windows the Go server is built and run inside WSL,
// so no Go binary or test executable ever runs on Windows itself.
import { execFileSync } from "node:child_process";
import path from "node:path";
import { fileURLToPath } from "node:url";

export const PORT = Number(process.env.NW_E2E_PORT ?? 18787);
export const BASE = `http://127.0.0.1:${PORT}`;
// Test-only enrollment token, generated per run.
export const ENROLL = process.env.NW_E2E_ENROLL ?? "e2e-enroll-" + Math.random().toString(36).slice(2) + Math.random().toString(36).slice(2);

const here = path.dirname(fileURLToPath(import.meta.url));
const repo = path.resolve(here, "..", "..");

const toWsl = (p: string): string => p.replace(/^([A-Za-z]):\\/, (_, d: string) => `/mnt/${d.toLowerCase()}/`).replace(/\\/g, "/");

export function server(...args: string[]): string {
  const script = path.join(here, "server.sh");
  const goBin = process.env.NW_E2E_GO_BIN ?? "go";
  if (process.platform === "win32") {
    return execFileSync("wsl.exe", ["-e", "env", `GO_BIN=${goBin}`, "bash", toWsl(script), ...args.map((a) => (a === repo ? toWsl(a) : a))], {
      encoding: "utf8",
      timeout: 180000,
    });
  }
  return execFileSync("bash", [script, ...args], { encoding: "utf8", env: { ...process.env, GO_BIN: goBin }, timeout: 180000 });
}

export const startServer = () => server("start", repo, String(PORT), ENROLL);
export const stopServer = () => server("stop");

/** How many times each needle occurs in the server's database files and log. */
export function serverOccurrences(needles: string[]): number[] {
  return server("grep", ...needles)
    .trim()
    .split(/\s+/)
    .map((n) => Number(n));
}
