import { describe, expect, it } from "vitest";
import { buildIce } from "./ice";
import { classify, pathFromStats } from "./icePath";
import { DEFAULT_NETWORK } from "./storage";

describe("classify", () => {
  it("host to host is local P2P", () => {
    expect(classify({ candidateType: "host" }, { candidateType: "host" }, [])).toBe("p2p");
  });
  it("reflexive candidates mean STUN", () => {
    expect(classify({ candidateType: "srflx" }, { candidateType: "host" }, [])).toBe("stun");
    expect(classify({ candidateType: "host" }, { candidateType: "prflx" }, [])).toBe("stun");
    expect(classify({ candidateType: "host" }, { candidateType: "prflx", address: "203.0.113.9" }, [])).toBe("stun");
  });
  it("a peer-reflexive candidate with a private address is still local", () => {
    expect(classify({ candidateType: "host" }, { candidateType: "prflx", address: "10.0.0.20" }, [])).toBe("p2p");
    expect(classify({ candidateType: "prflx", address: "fd00::5" }, { candidateType: "host" }, [])).toBe("p2p");
  });
  it("a relay on either side is TURN", () => {
    expect(classify({ candidateType: "relay" }, { candidateType: "host" }, [])).toBe("turn");
    expect(classify({ candidateType: "host" }, { candidateType: "relay" }, ["turn.mine.example"])).toBe("turn");
  });
  it("a local relay on the user's server is Custom TURN", () => {
    expect(classify({ candidateType: "relay", url: "turn:turn.mine.example:3478?transport=udp" }, { candidateType: "host" }, ["turn.mine.example"])).toBe("custom");
    expect(classify({ candidateType: "relay", url: "turns:turn.cloudflare.com:443?transport=tcp" }, { candidateType: "host" }, ["turn.mine.example"])).toBe("turn");
    expect(classify({ candidateType: "relay" }, { candidateType: "host" }, ["turn.mine.example"])).toBe("custom");
  });
});

describe("pathFromStats", () => {
  it("follows transport.selectedCandidatePairId", () => {
    const stats = new Map<string, { id: string; type: string; [k: string]: unknown }>([
      ["T1", { id: "T1", type: "transport", selectedCandidatePairId: "P2" }],
      ["P1", { id: "P1", type: "candidate-pair", state: "succeeded", nominated: true, localCandidateId: "L1", remoteCandidateId: "R1" }],
      ["P2", { id: "P2", type: "candidate-pair", state: "succeeded", nominated: true, localCandidateId: "L2", remoteCandidateId: "R2" }],
      ["L1", { id: "L1", type: "local-candidate", candidateType: "relay" }],
      ["R1", { id: "R1", type: "remote-candidate", candidateType: "host" }],
      ["L2", { id: "L2", type: "local-candidate", candidateType: "host" }],
      ["R2", { id: "R2", type: "remote-candidate", candidateType: "host" }],
    ]);
    expect(pathFromStats(stats, [])).toBe("p2p");
  });
  it("falls back to a nominated pair and returns null without one", () => {
    const stats = new Map<string, { id: string; type: string; [k: string]: unknown }>([
      ["P", { id: "P", type: "candidate-pair", state: "succeeded", nominated: true, localCandidateId: "L", remoteCandidateId: "R" }],
      ["L", { id: "L", type: "local-candidate", candidateType: "srflx" }],
      ["R", { id: "R", type: "remote-candidate", candidateType: "host" }],
    ]);
    expect(pathFromStats(stats, [])).toBe("stun");
    expect(pathFromStats(new Map(), [])).toBe(null);
  });
});

describe("buildIce", () => {
  const server = [{ urls: ["stun:stun.cloudflare.com:3478"] }, { urls: ["turn:turn.cloudflare.com:3478"], username: "srv", credential: "srv-cred" }];

  it("uses the server list as is by default", () => {
    expect(buildIce(server, DEFAULT_NETWORK)).toEqual({ config: { iceServers: server }, customHosts: [] });
  });
  it("with Custom TURN, keeps server STUN and adds the user's servers", () => {
    const plan = buildIce(server, {
      ...DEFAULT_NETWORK,
      customTurn: true,
      turnUrls: "stun:stun.mine.example, turn:turn.mine.example:3478?transport=udp",
      turnUsername: "me",
      turnCredential: "secret",
    });
    expect(plan.config.iceServers).toEqual([
      { urls: ["stun:stun.cloudflare.com:3478"] },
      { urls: ["stun:stun.mine.example"] },
      { urls: ["turn:turn.mine.example:3478?transport=udp"], username: "me", credential: "secret" },
    ]);
    expect(plan.customHosts).toEqual(["turn.mine.example"]);
  });
});
