// Input validation for the network form and pairing. The TURN rules mirror
// the server's allowlist (server/internal/turn/uri.go) so both sides agree.

import { DEFAULT_LANG, translate, type Lang } from "./i18n";

export type Check = { ok: true } | { ok: false; message: string };

const ok: Check = { ok: true };
const fail = (message: string): Check => ({ ok: false, message });

const SCHEMES = ["stun", "stuns", "turn", "turns"] as const;

function validHostname(h: string): boolean {
  if (h === "" || h.length > 253) return false;
  return h.split(".").every((label) => /^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?$/.test(label));
}

function validIPv6(h: string): boolean {
  // Loose shape check; the browser does the exact parse when it uses it.
  return /^[0-9A-Fa-f:.]+$/.test(h) && h.includes(":") && !/^[0-9.]+$/.test(h);
}

/** Validates one ICE server URI (RFC 7064 / RFC 7065). */
export function checkIceUri(uri: string, lang: Lang = DEFAULT_LANG): Check {
  const schemes = translate(lang, "valSchemeList");
  if (uri === "") return fail(translate(lang, "valIceEmpty"));
  if (uri.length > 512) return fail(translate(lang, "valIceTooLong"));
  if (/[\s\u0000-\u001f\u007f]/.test(uri)) return fail(translate(lang, "valIceSpace", { uri }));
  if (/[^\x21-\x7e]/.test(uri)) return fail(translate(lang, "valIceUnsupportedChars", { uri }));
  const colon = uri.indexOf(":");
  if (colon < 0) return fail(translate(lang, "valIceNoScheme", { uri, schemes }));
  const scheme = uri.slice(0, colon);
  if (!(SCHEMES as readonly string[]).includes(scheme)) {
    return fail(translate(lang, "valIceBadScheme", { scheme, schemes }));
  }
  const isTurn = scheme === "turn" || scheme === "turns";
  const rest = uri.slice(colon + 1);
  const [hostport = "", query, extra] = rest.split("?");
  if (extra !== undefined) return fail(translate(lang, "valIceMultiQuery", { uri }));
  if (query !== undefined) {
    if (!isTurn) return fail(translate(lang, "valIceStunParams", { scheme }));
    if (query !== "transport=udp" && query !== "transport=tcp") {
      return fail(translate(lang, "valIceBadTransport"));
    }
  }
  if (hostport === "") return fail(translate(lang, "valIceHostEmpty", { scheme }));
  if (hostport.startsWith("//") || /[@/#]/.test(hostport)) {
    return fail(translate(lang, "valIceBadHostChars", { scheme }));
  }
  let host = hostport;
  let port = "";
  if (hostport.startsWith("[")) {
    const end = hostport.indexOf("]");
    if (end < 0) return fail(translate(lang, "valIceIpv6Unclosed"));
    host = hostport.slice(1, end);
    if (!validIPv6(host)) return fail(translate(lang, "valIceIpv6Invalid"));
    const tail = hostport.slice(end + 1);
    if (tail !== "") {
      if (!tail.startsWith(":") || tail.length === 1) return fail(translate(lang, "valIceIpv6BadPort"));
      port = tail.slice(1);
    }
  } else {
    const i = hostport.indexOf(":");
    if (i >= 0) {
      host = hostport.slice(0, i);
      port = hostport.slice(i + 1);
      if (port === "") return fail(translate(lang, "valIcePortEmpty"));
    }
    if (!validHostname(host)) return fail(translate(lang, "valIceBadHost", { host }));
  }
  if (port !== "") {
    const n = Number(port);
    if (!/^[1-9][0-9]{0,4}$/.test(port) || n > 65535) return fail(translate(lang, "valIceBadPort"));
  }
  return ok;
}

export const isTurnUri = (u: string): boolean => u.startsWith("turn:") || u.startsWith("turns:");

/** Splits a comma-separated list and drops blanks. */
export function splitList(s: string): string[] {
  return s
    .split(",")
    .map((p) => p.trim())
    .filter((p) => p !== "");
}

export interface TurnForm {
  enabled: boolean;
  urls: string;
  username: string;
  credential: string;
}

export interface TurnErrors {
  urls?: string;
  username?: string;
  credential?: string;
}

/** Validates the BYO-TURN part of the network form. */
export function checkTurnForm(f: TurnForm, lang: Lang = DEFAULT_LANG): TurnErrors {
  if (!f.enabled) return {};
  const errors: TurnErrors = {};
  const urls = splitList(f.urls);
  if (urls.length === 0) {
    errors.urls = translate(lang, "valTurnUrlsRequired");
    return errors;
  }
  for (const u of urls) {
    const c = checkIceUri(u, lang);
    if (!c.ok) {
      errors.urls = c.message;
      return errors;
    }
  }
  if (urls.some(isTurnUri)) {
    if (f.username.trim() === "") errors.username = translate(lang, "valTurnUserRequired");
    else if (f.username.length > 256) errors.username = translate(lang, "valTurnUserTooLong");
    if (f.credential === "") errors.credential = translate(lang, "valTurnCredRequired");
    else if (f.credential.length > 512) errors.credential = translate(lang, "valTurnCredTooLong");
  }
  return errors;
}

const LOOPBACK = new Set(["localhost", "127.0.0.1", "[::1]"]);

/**
 * Validates the optional signaling URL and returns its normalised origin.
 * https:// and wss:// are accepted; http:// and ws:// only for loopback.
 */
export function checkSignalingUrl(raw: string, lang: Lang = DEFAULT_LANG): { ok: true; origin: string } | { ok: false; message: string } {
  const s = raw.trim();
  let u: URL;
  try {
    u = new URL(s);
  } catch {
    return { ok: false, message: translate(lang, "valSigInvalid") };
  }
  const local = LOOPBACK.has(u.hostname);
  if (u.protocol === "ws:" && !local) return { ok: false, message: translate(lang, "valSigWsPlain") };
  if (u.protocol === "http:" && !local) return { ok: false, message: translate(lang, "valSigHttpPlain") };
  if (!["https:", "wss:", "http:", "ws:"].includes(u.protocol)) {
    return { ok: false, message: translate(lang, "valSigBadScheme") };
  }
  if (u.username || u.password || (u.pathname !== "/" && u.pathname !== "") || u.search || u.hash) {
    return { ok: false, message: translate(lang, "valSigExtraParts") };
  }
  if (/[\s]/.test(s)) return { ok: false, message: translate(lang, "valSigSpace") };
  const scheme = u.protocol === "wss:" || u.protocol === "https:" ? "https:" : "http:";
  return { ok: true, origin: `${scheme}//${u.host}` };
}

/** Converts an http(s) origin into the WebSocket URL of the signaling route. */
export function wsUrl(origin: string): string {
  return origin.replace(/^http/, "ws") + "/api/v1/ws";
}

/** Normalises a device name like the server does (1 to 40 characters). */
export function checkDeviceName(raw: string, lang: Lang = DEFAULT_LANG): { ok: true; name: string } | { ok: false; message: string } {
  const name = raw.trim();
  const n = [...name].length;
  if (n === 0) return { ok: false, message: translate(lang, "valDeviceNameEmpty") };
  if (n > 40) return { ok: false, message: translate(lang, "valDeviceNameTooLong") };
  if (/[\u0000-\u001f\u007f-\u009f\u200b-\u200f\u202a-\u202e\u2060-\u2064\ufeff]/.test(name)) {
    return { ok: false, message: translate(lang, "valDeviceNameUnsupported") };
  }
  return { ok: true, name };
}
