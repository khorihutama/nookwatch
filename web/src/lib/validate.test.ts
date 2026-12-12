import { describe, expect, it } from "vitest";
import { checkDeviceName, checkIceUri, checkSignalingUrl, checkTurnForm, splitList, wsUrl } from "./validate";

describe("checkIceUri", () => {
  it.each([
    "stun:stun.l.google.com:19302",
    "stuns:stun.example.com:5349",
    "turn:turn.example.com:3478?transport=udp",
    "turns:turn.example.com:443?transport=tcp",
    "turn:192.0.2.10:3478",
    "turn:[2001:db8::1]:3478",
  ])("accepts %s", (u) => {
    expect(checkIceUri(u).ok).toBe(true);
  });

  it.each([
    ["", "empty"],
    ["http://turn.example.com", "Scheme"],
    ["ws://turn.example.com", "Scheme"],
    ["turn.example.com:3478", "Scheme"],
    ["turn:", "incomplete"],
    ["turn: host", "spaces"],
    ["turn://turn.example.com", "//"],
    ["turn:user@turn.example.com", "@"],
    ["turn:turn.example.com:0", "Port"],
    ["turn:turn.example.com:70000", "Port"],
    ["turn:turn.example.com?transport=sctp", "transport"],
    ["stun:stun.example.com?transport=udp", "query parameters"],
    ["STUN:stun.example.com", "Scheme"],
  ])("rejects %s", (u, hint) => {
    const c = checkIceUri(u);
    expect(c.ok).toBe(false);
    if (!c.ok) expect(c.message).toContain(hint);
  });
  it("supports Indonesian validation messages when lang is id", () => {
    const c = checkIceUri("http://turn.example.com", "id");
    expect(c.ok).toBe(false);
    if (!c.ok) expect(c.message).toContain("Skema");
  });
});

describe("checkTurnForm", () => {
  const base = { enabled: true, urls: "", username: "", credential: "" };

  it("ignores fields while the switch is off", () => {
    expect(checkTurnForm({ ...base, enabled: false, urls: "http://x" })).toEqual({});
  });
  it("requires a URL when on", () => {
    expect(checkTurnForm(base).urls).toBe("TURN URL is required when Custom TURN is enabled.");
    expect(checkTurnForm(base, "id").urls).toBe("URL TURN wajib diisi saat Custom TURN aktif.");
  });
  it("needs credentials for turn: but not for stun:", () => {
    const e = checkTurnForm({ ...base, urls: "turn:turn.example.com:3478?transport=udp" });
    expect(e.username).toBeTruthy();
    expect(e.credential).toBeTruthy();
    expect(checkTurnForm({ ...base, urls: "stun:stun.l.google.com:19302" })).toEqual({});
  });
  it("checks every URL in the list", () => {
    expect(checkTurnForm({ ...base, urls: "stun:ok.example.com, http://bad.example.com", username: "u", credential: "c" }).urls).toContain("Scheme");
  });
});

describe("checkSignalingUrl", () => {
  it.each([
    ["https://signal.example.com", "https://signal.example.com"],
    ["wss://signal.example.com", "https://signal.example.com"],
    ["https://signal.example.com:8443/", "https://signal.example.com:8443"],
    ["http://localhost:8080", "http://localhost:8080"],
    ["ws://127.0.0.1:8080", "http://127.0.0.1:8080"],
  ])("accepts %s", (raw, origin) => {
    expect(checkSignalingUrl(raw)).toEqual({ ok: true, origin });
  });
  it.each(["ws://signal.example.com", "http://signal.example.com", "ftp://signal.example.com", "https://signal.example.com/path", "https://u:p@signal.example.com", "signal.example.com", "javascript:alert(1)"])(
    "rejects %s",
    (raw) => {
      expect(checkSignalingUrl(raw).ok).toBe(false);
    },
  );
  it("asks for wss when given plain ws", () => {
    const c = checkSignalingUrl("ws://signal.example.com");
    expect(!c.ok && c.message).toContain("wss://");
  });
});

describe("helpers", () => {
  it("splits lists", () => {
    expect(splitList(" a, ,b ")).toEqual(["a", "b"]);
  });
  it("derives the WebSocket URL", () => {
    expect(wsUrl("https://nook.example")).toBe("wss://nook.example/api/v1/ws");
    expect(wsUrl("http://127.0.0.1:8080")).toBe("ws://127.0.0.1:8080/api/v1/ws");
  });
  it("checks device names like the server", () => {
    expect(checkDeviceName("  iPhone · Safari ")).toEqual({ ok: true, name: "iPhone · Safari" });
    expect(checkDeviceName(" ").ok).toBe(false);
    expect(checkDeviceName("a".repeat(41)).ok).toBe(false);
    expect(checkDeviceName("a‮b").ok).toBe(false);
  });
});
