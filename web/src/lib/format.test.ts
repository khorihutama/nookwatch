import { describe, expect, it } from "vitest";
import { deviceStatus, shortTime } from "./format";

describe("deviceStatus", () => {
  const base = { online: true, watching: false };
  it("follows the room for the camera", () => {
    expect(deviceStatus({ ...base, role: "camera" }, 0)).toBe("Tersambung, kamera mati");
    expect(deviceStatus({ ...base, role: "camera" }, 2)).toBe("Tersambung, kamera menyala");
  });
  it("describes viewers", () => {
    expect(deviceStatus({ ...base, role: "viewer", watching: true })).toBe("Sedang memantau");
    expect(deviceStatus({ ...base, role: "viewer" })).toBe("Terbuka, tidak memantau");
    expect(deviceStatus({ role: "viewer", online: false, watching: false })).toBe("Belum pernah tersambung");
  });
  it("puts revocation first", () => {
    expect(deviceStatus({ ...base, role: "viewer", watching: true, revoked_at: "2026-12-12T04:00:00Z" })).toMatch(/^Dicabut /);
  });
});

describe("shortTime", () => {
  it("shows the date only for other days", () => {
    const now = new Date("2026-12-12T10:00:00");
    expect(shortTime("2026-12-12T09:05:00", now)).toBe("09:05");
    expect(shortTime("2026-12-10T09:05:00", now)).toMatch(/^10 Des 09:05$/);
    expect(shortTime("not a date", now)).toBe("");
  });
});
