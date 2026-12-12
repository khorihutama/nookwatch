// Parses what the viewer types or scans on the pairing screen: either the
// six-digit backup code or the QR URI nookwatch://pair?v=1&id=...&k=...&s=...

import { DEFAULT_LANG, translate, type Lang } from "./i18n";
import { checkSignalingUrl } from "./validate";

export type PairInput =
  | { kind: "code"; code: string }
  | { kind: "qr"; pairingId: string; secret: string; server: string | null };

export type PairParse = { ok: true; value: PairInput } | { ok: false; message: string };

export function parsePairInput(raw: string, lang: Lang = DEFAULT_LANG): PairParse {
  const s = raw.trim();
  if (s === "") return { ok: false, message: translate(lang, "pairErrEmpty") };

  const digits = s.replace(/[\s-]/g, "");
  if (/^[0-9]+$/.test(digits)) {
    if (digits.length !== 6) return { ok: false, message: translate(lang, "pairErrSixDigits") };
    return { ok: true, value: { kind: "code", code: digits } };
  }

  if (!s.startsWith("nookwatch://pair?")) {
    return { ok: false, message: translate(lang, "pairErrUnrecognized") };
  }
  const q = new URLSearchParams(s.slice("nookwatch://pair?".length));
  const id = q.get("id") ?? "";
  const k = q.get("k") ?? "";
  if (q.get("v") !== "1" || !/^pair_[0-9a-f]{32}$/.test(id) || !/^[A-Za-z0-9_-]{43}$/.test(k)) {
    return { ok: false, message: translate(lang, "pairErrCorrupt") };
  }
  let server: string | null = null;
  const sv = q.get("s");
  if (sv) {
    const c = checkSignalingUrl(sv, lang);
    if (!c.ok) return { ok: false, message: translate(lang, "pairErrServerRejected", { reason: c.message }) };
    server = c.origin;
  }
  return { ok: true, value: { kind: "qr", pairingId: id, secret: k, server } };
}

/** Formats a code as "482 913" for reading aloud. */
export const formatCode = (code: string): string => `${code.slice(0, 3)} ${code.slice(3)}`;

/**
 * Parses a same-origin LAN pairing fragment opened from a phone's built-in
 * camera QR scanner: #pair=v1&id=pair_...&k=...
 * Uses the URL fragment so the pairing secret is never sent in HTTP requests.
 */
export function parsePairHash(hash: string): { pairingId: string; secret: string; uri: string } | null {
  const s = hash.startsWith("#") ? hash.slice(1) : hash;
  if (!s.startsWith("pair=")) return null;
  const q = new URLSearchParams(s);
  const id = q.get("id") ?? "";
  const k = q.get("k") ?? "";
  if (q.get("pair") !== "v1" || !/^pair_[0-9a-f]{32}$/.test(id) || !/^[A-Za-z0-9_-]{43}$/.test(k)) {
    return null;
  }
  return { pairingId: id, secret: k, uri: `nookwatch://pair?v=1&id=${id}&k=${k}` };
}