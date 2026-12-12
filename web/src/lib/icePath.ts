// Names the media path from WebRTC stats: the selected candidate pair tells
// whether media flows directly on the LAN, through a NAT via STUN, or
// through a TURN relay (the server's or the user's own).

import { DEFAULT_LANG, translate, type Lang, type MessageKey } from "./i18n";

export type PathKind = "p2p" | "stun" | "turn" | "custom";

export interface CandidateInfo {
  candidateType?: string; // host | srflx | prflx | relay
  address?: string; // may be hidden by the browser
  url?: string; // relay URL, when the browser reports it
}

/** Private, link-local or loopback address: the peer sits on the same network. */
export function isLocalAddress(a: string | undefined): boolean {
  if (!a) return false;
  const v = a.toLowerCase();
  return (
    /^10\./.test(v) ||
    /^192\.168\./.test(v) ||
    /^172\.(1[6-9]|2\d|3[01])\./.test(v) ||
    /^169\.254\./.test(v) ||
    /^127\./.test(v) ||
    /^f[cd][0-9a-f]{2}:/.test(v) ||
    /^fe80:/.test(v) ||
    v === "::1"
  );
}

// A peer-reflexive candidate appears when the browser hides host addresses
// behind mDNS names; with a private address it is still a direct LAN path.
const direct = (c: CandidateInfo): boolean => c.candidateType === "host" || (c.candidateType === "prflx" && isLocalAddress(c.address));

const PATH_KEY: Record<PathKind, MessageKey> = {
  p2p: "pathP2p",
  stun: "pathStun",
  turn: "pathTurn",
  custom: "pathCustom",
};

export function pathLabel(kind: PathKind, lang: Lang = DEFAULT_LANG): string {
  return translate(lang, PATH_KEY[kind]);
}

export const PATH_LABEL: Record<PathKind, string> = {
  p2p: "Local P2P",
  stun: "STUN",
  turn: "Default TURN",
  custom: "Custom TURN",
};

/** Badge colour class per path (see .badge.is-* in app.css). */
export const PATH_TONE: Record<PathKind, "is-ok" | "is-info" | "is-warn" | "is-custom"> = {
  p2p: "is-ok",
  stun: "is-info",
  turn: "is-warn",
  custom: "is-custom",
};

const hostOf = (url: string): string => url.replace(/^turns?:/, "").replace(/\?.*$/, "").replace(/:\d+$/, "").replace(/^\[|\]$/g, "");

/**
 * classify decides the path of the selected pair.
 * customHosts lists the hosts of the user's own TURN servers; it is empty
 * when Custom TURN is off.
 */
export function classify(local: CandidateInfo, remote: CandidateInfo, customHosts: string[]): PathKind {
  if (local.candidateType === "relay") {
    if (customHosts.length === 0) return "turn";
    if (!local.url) return "custom";
    return customHosts.includes(hostOf(local.url)) ? "custom" : "turn";
  }
  if (remote.candidateType === "relay") return "turn";
  if (direct(local) && direct(remote)) return "p2p";
  return "stun";
}

export { hostOf as relayHost };

interface StatLike {
  id: string;
  type: string;
  [k: string]: unknown;
}

/** Finds the selected pair in an RTCStatsReport-like map and classifies it. */
export function pathFromStats(stats: Map<string, StatLike> | Iterable<[string, StatLike]>, customHosts: string[]): PathKind | null {
  const all = new Map(stats as Iterable<[string, StatLike]>);
  let pair: StatLike | undefined;
  for (const s of all.values()) {
    if (s.type === "transport" && typeof s.selectedCandidatePairId === "string") {
      pair = all.get(s.selectedCandidatePairId);
      break;
    }
  }
  if (!pair) {
    for (const s of all.values()) {
      if (s.type === "candidate-pair" && s.state === "succeeded" && (s.nominated === true || s.selected === true)) {
        pair = s;
        break;
      }
    }
  }
  if (!pair) return null;
  const local = all.get(pair.localCandidateId as string) as CandidateInfo | undefined;
  const remote = all.get(pair.remoteCandidateId as string) as CandidateInfo | undefined;
  if (!local || !remote) return null;
  return classify(local, remote, customHosts);
}
