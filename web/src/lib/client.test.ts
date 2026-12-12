// Tests for the parts that talk to the server: the REST client and the
// signaling client. Both are checked for what they send, so the BYO-TURN
// settings can be shown never to leave the device.
import { describe, expect, it, vi } from "vitest";
import { Api, ApiError, describeError } from "./api";
import { SignalingClient, type SocketLike } from "./signaling";
import { DEFAULT_NETWORK, isCustomised, loadNetwork, loadSession, resetNetwork, saveNetwork, saveSession, type KV } from "./storage";

const CANARY = "byo-turn-canary-3e7b";

function memoryKV(): KV & { data: Map<string, string> } {
  const data = new Map<string, string>();
  return { data, getItem: (k) => data.get(k) ?? null, setItem: (k, v) => void data.set(k, v), removeItem: (k) => void data.delete(k) };
}

describe("storage", () => {
  it("round-trips the session and the network settings separately", () => {
    const kv = memoryKV();
    saveSession(kv, { token: "nw1.dev_a.s", deviceId: "dev_a", deviceName: "iPhone", roomId: "room_a", roomName: "Kamar", server: "" });
    saveNetwork(kv, { ...DEFAULT_NETWORK, customTurn: true, turnUrls: "turn:t.example.com", turnUsername: "u", turnCredential: CANARY });
    expect(loadSession(kv)?.deviceId).toBe("dev_a");
    expect(loadNetwork(kv).turnCredential).toBe(CANARY);
    expect(kv.data.get("nookwatch.session.v1")).not.toContain(CANARY);
  });
  it("reset removes the network record entirely", () => {
    const kv = memoryKV();
    saveNetwork(kv, { ...DEFAULT_NETWORK, customTurn: true, turnCredential: CANARY });
    resetNetwork(kv);
    expect([...kv.data.values()].join()).not.toContain(CANARY);
    expect(loadNetwork(kv)).toEqual(DEFAULT_NETWORK);
    expect(isCustomised(loadNetwork(kv))).toBe(false);
  });
  it("ignores corrupt records", () => {
    const kv = memoryKV();
    kv.setItem("nookwatch.session.v1", "{not json");
    kv.setItem("nookwatch.network.v1", JSON.stringify({ customTurn: "yes", turnUrls: 5 }));
    expect(loadSession(kv)).toBe(null);
    expect(loadNetwork(kv)).toEqual(DEFAULT_NETWORK);
  });
});

describe("Api", () => {
  it("sends the token as a bearer header and nothing else", async () => {
    const fetchFn = vi.fn(async () => new Response(JSON.stringify({ ice_servers: [], provider: "stun-only", ttl_seconds: 0 }), { status: 200 }));
    await new Api("https://nook.example", "nw1.dev_a.s", fetchFn).iceConfig();
    const [url, init] = fetchFn.mock.calls[0] as unknown as [string, RequestInit];
    expect(url).toBe("https://nook.example/api/v1/ice-config");
    expect(init.method).toBe("GET");
    expect(init.body).toBeUndefined();
    expect(init.credentials).toBe("omit");
    expect(init.headers).toEqual({ Authorization: "Bearer nw1.dev_a.s" });
  });
  it("maps server errors to codes and localised text (default English + Indonesian)", async () => {
    const fetchFn = vi.fn(async () => new Response(JSON.stringify({ error: { code: "pairing_expired", message: "pairing code expired" } }), { status: 410 }));
    const err = await new Api("", null, fetchFn).redeem({ code: "123456", device_name: "X" }).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect((err as ApiError).code).toBe("pairing_expired");
    expect(describeError(err)).toContain("expired");
    expect(describeError(err, "id")).toContain("kedaluwarsa");
  });
  it("reports network failures", async () => {
    const fetchFn = vi.fn(async () => {
      throw new TypeError("Failed to fetch");
    });
    const err = await new Api("", null, fetchFn).health().catch((e: unknown) => e);
    expect((err as ApiError).code).toBe("network");
  });
});

class FakeSocket implements SocketLike {
  readyState = 0;
  sent: string[] = [];
  onopen: ((ev: Event) => void) | null = null;
  onmessage: ((ev: MessageEvent) => void) | null = null;
  onclose: ((ev: CloseEvent) => void) | null = null;
  send(d: string) {
    this.sent.push(d);
  }
  close() {
    this.readyState = 3;
  }
  open() {
    this.readyState = 1;
    this.onopen?.(new Event("open"));
  }
  receive(m: object) {
    this.onmessage?.({ data: JSON.stringify(m) } as MessageEvent);
  }
  drop(code: number) {
    this.readyState = 3;
    this.onclose?.({ code } as CloseEvent);
  }
}

describe("SignalingClient", () => {
  function setup() {
    const sockets: FakeSocket[] = [];
    const urls: string[] = [];
    const c = new SignalingClient("wss://nook.example/api/v1/ws", "nw1.dev_a.s", (u) => {
      urls.push(u);
      const s = new FakeSocket();
      sockets.push(s);
      return s;
    });
    return { c, sockets, urls };
  }

  it("authenticates in the first message, not in the URL", () => {
    const { c, sockets, urls } = setup();
    c.connect();
    sockets[0]!.open();
    expect(urls[0]).toBe("wss://nook.example/api/v1/ws");
    expect(JSON.parse(sockets[0]!.sent[0]!)).toEqual({ type: "auth", token: "nw1.dev_a.s" });
    expect(c.send({ type: "watch_start" })).toBe(false); // not before auth_ok
    sockets[0]!.receive({ type: "auth_ok" });
    expect(c.status).toBe("online");
    expect(c.send({ type: "watch_start" })).toBe(true);
    c.close();
  });

  it("stops reconnecting once revoked", () => {
    vi.useFakeTimers();
    const { c, sockets } = setup();
    c.connect();
    sockets[0]!.open();
    sockets[0]!.receive({ type: "auth_ok" });
    sockets[0]!.drop(4403);
    expect(c.status).toBe("revoked");
    vi.advanceTimersByTime(60000);
    expect(sockets).toHaveLength(1);
    vi.useRealTimers();
  });

  it("reconnects with backoff after a network drop", () => {
    vi.useFakeTimers();
    const { c, sockets } = setup();
    c.connect();
    sockets[0]!.open();
    sockets[0]!.drop(1006);
    expect(c.status).toBe("offline");
    vi.advanceTimersByTime(1000);
    expect(sockets).toHaveLength(2);
    c.close();
    vi.useRealTimers();
  });
});
