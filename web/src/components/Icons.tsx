// Icon sprite from the Gate 0.5 prototype. Stroke icons, drawn for this
// product: play, stop, sound, mute, lock, alert, check, close, shutter, shield.

export type IconName = "play" | "stop" | "sound" | "mute" | "lock" | "alert" | "check" | "close" | "shutter" | "shield" | "scan" | "rotate" | "flip" | "expand" | "compress";

export function IconSprite() {
  return (
    <svg className="sprite" aria-hidden="true" focusable="false" xmlns="http://www.w3.org/2000/svg">
      <symbol id="i-play" viewBox="0 0 24 24"><path d="M8 5.5v13l10-6.5z" fill="currentColor" stroke="none" /></symbol>
      <symbol id="i-stop" viewBox="0 0 24 24"><rect x="6.5" y="6.5" width="11" height="11" rx="1.5" fill="currentColor" stroke="none" /></symbol>
      <symbol id="i-sound" viewBox="0 0 24 24"><path d="M4 9.5h3.5L12 6v12l-4.5-3.5H4z" /><path d="M15.5 9a4.5 4.5 0 0 1 0 6" /><path d="M18 6.5a8 8 0 0 1 0 11" /></symbol>
      <symbol id="i-mute" viewBox="0 0 24 24"><path d="M4 9.5h3.5L12 6v12l-4.5-3.5H4z" /><path d="M16 9.5l5 5" /><path d="M21 9.5l-5 5" /></symbol>
      <symbol id="i-lock" viewBox="0 0 24 24"><rect x="5" y="10" width="14" height="10" rx="2" /><path d="M8 10V7.5a4 4 0 0 1 8 0V10" /></symbol>
      <symbol id="i-alert" viewBox="0 0 24 24"><path d="M12 3.5 21 20H3z" /><path d="M12 9v5" /><path d="M12 17.2v.1" /></symbol>
      <symbol id="i-check" viewBox="0 0 24 24"><path d="m4.5 12.5 5 5 10-11" /></symbol>
      <symbol id="i-close" viewBox="0 0 24 24"><path d="m6 6 12 12" /><path d="m18 6-12 12" /></symbol>
      <symbol id="i-shutter" viewBox="0 0 24 24"><circle cx="12" cy="12" r="8.5" /><path d="M5.5 12h13" /></symbol>
      <symbol id="i-shield" viewBox="0 0 24 24"><path d="M12 3.5 19 6v6c0 4.2-3 7.4-7 8.5-4-1.1-7-4.3-7-8.5V6z" /><path d="m8.8 12 2.2 2.2 4.2-4.4" /></symbol>
      <symbol id="i-scan" viewBox="0 0 24 24"><path d="M4 8V5.5A1.5 1.5 0 0 1 5.5 4H8" /><path d="M16 4h2.5A1.5 1.5 0 0 1 20 5.5V8" /><path d="M20 16v2.5a1.5 1.5 0 0 1-1.5 1.5H16" /><path d="M8 20H5.5A1.5 1.5 0 0 1 4 18.5V16" /><path d="M4 12h16" /></symbol>
      <symbol id="i-rotate" viewBox="0 0 24 24"><path d="M20 12a8 8 0 1 1-2.3-5.6" /><path d="M20 4.5v4.5h-4.5" /></symbol>
      <symbol id="i-flip" viewBox="0 0 24 24"><path d="M4 8.5A2.5 2.5 0 0 1 6.5 6h2l1.5-2h4l1.5 2h2A2.5 2.5 0 0 1 20 8.5v9a2.5 2.5 0 0 1-2.5 2.5h-11A2.5 2.5 0 0 1 4 17.5z" /><path d="M9 12a3 3 0 0 1 5.2-2" /><path d="M14.5 8.2V10.5H12.2" /><path d="M15 14a3 3 0 0 1-5.2 2" /><path d="M9.5 17.8v-2.3h2.3" /></symbol>
      <symbol id="i-expand" viewBox="0 0 24 24"><path d="M4 9V4h5" /><path d="M20 9V4h-5" /><path d="M4 15v5h5" /><path d="M20 15v5h-5" /></symbol>
      <symbol id="i-compress" viewBox="0 0 24 24"><path d="M9 4v5H4" /><path d="M15 4v5h5" /><path d="M9 20v-5H4" /><path d="M15 20v-5h5" /></symbol>
    </svg>
  );
}

export function Icon({ name }: { name: IconName }) {
  return (
    <svg className="icon" aria-hidden="true">
      <use href={`#i-${name}`} />
    </svg>
  );
}
