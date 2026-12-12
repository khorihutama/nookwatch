import { describe, expect, it } from "vitest";
import { deviceStatus, shortTime } from "./format";

describe("deviceStatus", () => {
  const base = { online: true, watching: false };
  it("follows the room for the camera (default English and Indonesian)", () => {
    expect(deviceStatus({ ...base, role: "camera" }, 0)).toBe("Connected, camera off");
    expect(deviceStatus({ ...base, role: "camera" }, 2)).toBe("Connected, camera on");
    expect(deviceStatus({ ...base, role: "camera" }, 0, "id")).toBe("Tersambung, kamera mati");
    expect(deviceStatus({ ...base, role: "camera" }, 2, "id")).toBe("Tersambung, kamera menyala");
  });
  it("describes viewers", () => {
    expect(deviceStatus({ ...base, role: "viewer", watching: true })).toBe("Watching");
    expect(deviceStatus({ ...base, role: "viewer" })).toBe("Open, not watching");
    expect(deviceStatus({ role: "viewer", online: false, watching: false })).toBe("Never connected");
    expect(deviceStatus({ ...base, role: "viewer", watching: true }, 1, "id")).toBe("Sedang memantau");
    expect(deviceStatus({ ...base, role: "viewer" }, 0, "id")).toBe("Terbuka, tidak memantau");
    expect(deviceStatus({ role: "viewer", online: false, watching: false }, 0, "id")).toBe("Belum pernah tersambung");
  });
  it("puts revocation first", () => {
    expect(deviceStatus({ ...base, role: "viewer", watching: true, revoked_at: "2026-12-12T04:00:00Z" })).toMatch(/^Revoked /);
    expect(deviceStatus({ ...base, role: "viewer", watching: true, revoked_at: "2026-12-12T04:00:00Z" }, 0, "id")).toMatch(/^Dicabut /);
  });
});

describe("shortTime", () => {
  it("shows the date only for other days", () => {
    const now = new Date("2026-12-12T10:00:00");
    expect(shortTime("2026-12-12T09:05:00", now)).toBe("09:05");
    expect(shortTime("2026-12-10T09:05:00", now)).toMatch(/^10 Dec 09:05$/);
    expect(shortTime("2026-12-10T09:05:00", now, "id")).toMatch(/^10 Des 09:05$/);
    expect(shortTime("not a date", now)).toBe("");
  });
});
