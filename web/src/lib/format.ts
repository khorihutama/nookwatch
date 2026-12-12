// Small display helpers.

import { DEFAULT_LANG, translate, type Lang } from "./i18n";

const timeFmt: Record<Lang, Intl.DateTimeFormat> = {
  en: new Intl.DateTimeFormat("en-GB", { hour: "2-digit", minute: "2-digit", hour12: false }),
  id: new Intl.DateTimeFormat("id-ID", { hour: "2-digit", minute: "2-digit", hour12: false }),
};
const dayFmt: Record<Lang, Intl.DateTimeFormat> = {
  en: new Intl.DateTimeFormat("en-GB", { day: "numeric", month: "short" }),
  id: new Intl.DateTimeFormat("id-ID", { day: "numeric", month: "short" }),
};

/** "21:14" for today, "11 Dec 21:14" (en) or "11 Des 21:14" (id) for older times. */
export function shortTime(iso: string | undefined, now = new Date(), lang: Lang = DEFAULT_LANG): string {
  if (!iso) return "";
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return "";
  const t = timeFmt[lang].format(d).replace(".", ":");
  return d.toDateString() === now.toDateString() ? t : `${dayFmt[lang].format(d)} ${t}`;
}

/**
 * Plain-language status of a paired device. The camera streams while anyone
 * watches, so its status follows the room's watcher count.
 */
export function deviceStatus(
  d: { role: string; online: boolean; watching: boolean; revoked_at?: string; last_seen_at?: string },
  roomWatching = 0,
  lang: Lang = DEFAULT_LANG,
): string {
  if (d.revoked_at) return translate(lang, "devRevokedAt", { time: shortTime(d.revoked_at, new Date(), lang) });
  if (d.role === "camera" && d.online) return translate(lang, roomWatching > 0 ? "devCamOnlineLive" : "devCamOnlineOff");
  if (d.watching) return translate(lang, "devWatching");
  if (d.online) return translate(lang, "devOnlineIdle");
  return d.last_seen_at ? translate(lang, "devLastSeen", { time: shortTime(d.last_seen_at, new Date(), lang) }) : translate(lang, "devNeverConnected");
}
