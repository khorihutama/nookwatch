// Small display helpers.

const timeFmt = new Intl.DateTimeFormat("id-ID", { hour: "2-digit", minute: "2-digit", hour12: false });
const dayFmt = new Intl.DateTimeFormat("id-ID", { day: "numeric", month: "short" });

/** "21:14" for today, "11 Des 21:14" for older times. */
export function shortTime(iso: string | undefined, now = new Date()): string {
  if (!iso) return "";
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return "";
  const t = timeFmt.format(d).replace(".", ":");
  return d.toDateString() === now.toDateString() ? t : `${dayFmt.format(d)} ${t}`;
}

/**
 * Plain-language status of a paired device. The camera streams while anyone
 * watches, so its status follows the room's watcher count.
 */
export function deviceStatus(
  d: { role: string; online: boolean; watching: boolean; revoked_at?: string; last_seen_at?: string },
  roomWatching = 0,
): string {
  if (d.revoked_at) return `Dicabut ${shortTime(d.revoked_at)}`;
  if (d.role === "camera" && d.online) return roomWatching > 0 ? "Tersambung, kamera menyala" : "Tersambung, kamera mati";
  if (d.watching) return "Sedang memantau";
  if (d.online) return "Terbuka, tidak memantau";
  return d.last_seen_at ? `Terakhir aktif ${shortTime(d.last_seen_at)}` : "Belum pernah tersambung";
}
