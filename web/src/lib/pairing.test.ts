import { describe, expect, it } from "vitest";
import { formatCode, parsePairHash, parsePairInput } from "./pairing";

const id = "pair_" + "a1".repeat(16);
const k = "A".repeat(42) + "z";

describe("parsePairInput", () => {
  it("accepts six digits with spaces", () => {
    expect(parsePairInput(" 482 913 ")).toEqual({ ok: true, value: { kind: "code", code: "482913" } });
  });
  it("rejects short codes", () => {
    expect(parsePairInput("48291").ok).toBe(false);
  });
  it("parses the QR URI with its server", () => {
    const r = parsePairInput(`nookwatch://pair?v=1&id=${id}&k=${k}&s=https%3A%2F%2Fnook.example`);
    expect(r).toEqual({ ok: true, value: { kind: "qr", pairingId: id, secret: k, server: "https://nook.example" } });
  });
  it("parses a QR URI without a server", () => {
    const r = parsePairInput(`nookwatch://pair?v=1&id=${id}&k=${k}`);
    expect(r.ok && r.value.kind === "qr" && r.value.server).toBe(null);
  });
  it.each([
    `nookwatch://pair?v=2&id=${id}&k=${k}`,
    `nookwatch://pair?v=1&id=pair_x&k=${k}`,
    `nookwatch://pair?v=1&id=${id}&k=short`,
    `https://evil.example/pair?v=1&id=${id}&k=${k}`,
    `nookwatch://pair?v=1&id=${id}&k=${k}&s=http%3A%2F%2Fevil.example`,
  ])("rejects %s", (raw) => {
    expect(parsePairInput(raw).ok).toBe(false);
  });
  it("formats codes for reading", () => {
    expect(formatCode("482913")).toBe("482 913");
  });
});

describe("parsePairHash", () => {
  it("parses a valid LAN pairing fragment into canonical QR URI", () => {
    expect(parsePairHash(`#pair=v1&id=${id}&k=${k}`)).toEqual({
      pairingId: id,
      secret: k,
      uri: `nookwatch://pair?v=1&id=${id}&k=${k}`,
    });
  });
  it.each(["", "#main", `#pair=v2&id=${id}&k=${k}`, `#pair=v1&id=bad&k=${k}`, `#pair=v1&id=${id}&k=short`])(
    "ignores invalid fragment %s",
    (raw) => {
      expect(parsePairHash(raw)).toBeNull();
    },
  );
});