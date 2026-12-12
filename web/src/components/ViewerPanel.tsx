import { useCallback, useEffect, useRef, useState } from "react";
import { describeError, type Api, type AuditEvent, type DeviceView } from "../lib/api";
import { deviceStatus, shortTime } from "../lib/format";
import { PATH_LABEL, PATH_TONE } from "../lib/icePath";
import type { LinkStatus, RoomState, SignalingClient } from "../lib/signaling";
import type { NetworkSettings, Session } from "../lib/storage";
import { INITIAL, ViewerSession, type ViewerSnapshot } from "../lib/viewer";
import { useWakeLock } from "../lib/wakeLock";
import { ConfirmDialog } from "./ConfirmDialog";
import { Icon } from "./Icons";

interface Props {
  session: Session;
  client: SignalingClient;
  api: Api;
  network: NetworkSettings;
  link: LinkStatus;
  room: RoomState | null;
  onLeaveRevoked: (thenSettings: boolean) => void;
  onGoSettings: () => void;
  toast: (msg: string) => void;
}

type Confirm = { kind: "one"; device: DeviceView } | { kind: "all" } | null;

function useClock(): string {
  const [now, setNow] = useState(() => new Date());
  useEffect(() => {
    const t = setInterval(() => setNow(new Date()), 15000);
    return () => clearInterval(t);
  }, []);
  return shortTime(now.toISOString(), now);
}

export function ViewerPanel({ session, client, api, network, link, room, onLeaveRevoked, onGoSettings, toast }: Props) {
  const video = useRef<HTMLVideoElement>(null);
  const viewer = useRef<ViewerSession | null>(null);
  const networkRef = useRef(network);
  networkRef.current = network;
  const [snap, setSnap] = useState<ViewerSnapshot>(INITIAL);
  const [devices, setDevices] = useState<DeviceView[]>([]);
  const [events, setEvents] = useState<AuditEvent[]>([]);
  const [listError, setListError] = useState<string | null>(null);
  const [confirm, setConfirm] = useState<Confirm>(null);
  const clock = useClock();
  const wake = useWakeLock(snap.phase === "live");

  useEffect(() => {
    if (!video.current) return;
    const v = new ViewerSession(client, api, () => networkRef.current, video.current, setSnap);
    viewer.current = v;
    return () => {
      v.dispose();
      viewer.current = null;
    };
  }, [client, api]);

  const refresh = useCallback(async () => {
    try {
      const [d, a] = await Promise.all([api.devices(), api.audit(20)]);
      setDevices(d.devices);
      setEvents(a.events);
      setListError(null);
    } catch (e) {
      setListError(describeError(e));
    }
  }, [api]);

  // Refresh lists when the room changes, and every 15 s while open.
  useEffect(() => {
    if (snap.phase === "revoked") return;
    void refresh();
    const t = setInterval(() => void refresh(), 15000);
    return () => clearInterval(t);
  }, [refresh, room?.watching, room?.camera_online, room?.viewers_online, snap.phase]);

  const revoked = snap.phase === "revoked" || link === "revoked" || link === "unauthorized";
  const phase = revoked ? "revoked" : snap.phase;
  const live = phase === "live";

  async function doRevoke(c: NonNullable<Confirm>) {
    try {
      if (c.kind === "all") {
        const r = await api.revokeAll();
        toast(`${r.revoked} sesi viewer dicabut.`);
      } else {
        await api.revoke(c.device.id);
        toast(`Akses ${c.device.name} dicabut.`);
      }
    } catch (e) {
      toast(describeError(e));
    }
    void refresh();
  }

  const badge = (() => {
    if (live && snap.path) return { label: PATH_LABEL[snap.path], tone: PATH_TONE[snap.path] };
    switch (phase) {
      case "live":
        return { label: "Memeriksa jalur", tone: "" };
      case "connecting":
        return { label: "Menyiapkan jalur", tone: "" };
      case "disconnected":
        return { label: "Terputus", tone: "is-warn" };
      case "revoked":
        return { label: "Sesi dicabut", tone: "is-warn" };
      case "busy":
        return { label: "Batas viewer", tone: "is-warn" };
      case "offline":
        return { label: "Kamera offline", tone: "is-warn" };
      default:
        return { label: "Jalur belum aktif", tone: "" };
    }
  })();

  const message = (() => {
    switch (phase) {
      case "disconnected":
        return { title: "Koneksi terputus", desc: snap.message ?? "Jaringan berpindah atau server signaling tidak merespons." };
      case "offline":
        return { title: "Kamera tidak tersambung", desc: snap.message ?? "HP kamera sedang offline." };
      case "busy":
        return { title: "Kamera sedang penuh", desc: snap.message ?? "Dua viewer sedang memantau." };
      case "revoked":
        return {
          title: "Sesi perangkat ini dicabut",
          desc:
            link === "unauthorized"
              ? "Token perangkat ini tidak berlaku lagi. Pasangkan ulang dengan kode baru dari HP kamera."
              : `Akses dicabut${snap.revokedBy ? ` oleh ${snap.revokedBy}` : ""}. Video dan audio sudah berhenti. Pasangkan ulang dengan kode baru bila perlu.`,
        };
      default:
        return null;
    }
  })();

  const wakeLabel = live
    ? wake === "on"
      ? "Layar tetap menyala"
      : wake === "denied"
        ? "Browser menolak Wake Lock"
        : wake === "unsupported"
          ? "Layar bisa tidur sendiri"
          : "Meminta Wake Lock"
    : wake === "unsupported"
      ? "Wake Lock tidak didukung di browser ini"
      : "Wake Lock aktif saat memantau";

  const cameraLine = room ? (room.camera_online ? "HP kamera tersambung ke server." : "HP kamera sedang offline.") : "Menunggu status kamera.";

  return (
    <section className="panel" aria-labelledby="viewer-title" data-viewer-state={phase === "live" ? "live" : phase}>
      <div className="panel__head">
        <p className="kicker">Viewer · {session.deviceName}</p>
        <h2 id="viewer-title">{session.roomName}</h2>
        <p className="lede">Pantau hanya saat perlu. Kamera menyala setelah kamu menekan Mulai Pantau, bukan sebelum itu.</p>
      </div>

      <div className="viewer-layout">
        <div className="viewer-main">
          <div className="screen">
            <div className="screen__top">
              <span className={`badge ${badge.tone}`} data-testid="path-badge">
                <span className="dot" aria-hidden="true" />
                <span>{badge.label}</span>
              </span>
              <span className="screen__top-right">
                {live && <span className="badge badge--live">LIVE</span>}
                <span className="mono screen__time">{clock}</span>
              </span>
            </div>

            <div className="screen__body">
              <video ref={video} className="screen__video" playsInline hidden={!live} data-testid="live-video" aria-label={`Video langsung ${session.roomName}`} />

              {phase === "standby" && (
                <div className="screen__standby">
                  <p className="kicker">Kamera siaga</p>
                  <h3>Kamera dan mikrofon sedang mati.</h3>
                  <p>Mulai pantau untuk menyalakan kamera. Audio baru aktif setelah kamu menekan tombol ini.</p>
                  <button type="button" className="btn btn--primary btn--lg" onClick={() => void viewer.current?.start()}>
                    <Icon name="play" />
                    <span>Mulai Pantau</span>
                  </button>
                  <p className="screen__hint mono">{cameraLine}</p>
                </div>
              )}

              {phase === "connecting" && (
                <div className="screen__connecting" aria-live="polite">
                  <p className="kicker">Menyambungkan</p>
                  <h3>Menyiapkan jalur aman.</h3>
                  <p>Kamera akan menyala setelah jalur media siap.</p>
                  <ol className="connect-steps">
                    {["Signaling WSS", "Jalur media", "Kamera dan audio"].map((label, i) => (
                      <li key={label} className={i < snap.step ? "is-done" : i === snap.step ? "is-active" : undefined}>
                        <span className="dot" aria-hidden="true" /> {label}
                      </li>
                    ))}
                  </ol>
                </div>
              )}

              {message && (
                <div className="screen__message" aria-live="polite" data-testid="screen-message">
                  <span className="message__icon">
                    <Icon name="alert" />
                  </span>
                  <h3>{message.title}</h3>
                  <p>{message.desc}</p>
                  <div className="actions">
                    {phase === "revoked" ? (
                      <>
                        <button type="button" className="btn btn--primary" onClick={() => onLeaveRevoked(false)}>
                          Kembali ke siaga
                        </button>
                        <button type="button" className="btn btn--ghost" onClick={() => onLeaveRevoked(true)}>
                          Buka pengaturan
                        </button>
                      </>
                    ) : (
                      <>
                        <button type="button" className="btn btn--primary" onClick={() => void viewer.current?.start()}>
                          {phase === "disconnected" ? "Coba sambung lagi" : "Coba lagi"}
                        </button>
                        <button type="button" className="btn btn--ghost" onClick={() => viewer.current?.reset()}>
                          Kembali ke siaga
                        </button>
                      </>
                    )}
                  </div>
                </div>
              )}
            </div>

            {live && (
              <div className="screen__controls">
                <button type="button" className="control" aria-pressed={snap.muted} onClick={() => viewer.current?.setMuted(!snap.muted)}>
                  <Icon name={snap.muted ? "mute" : "sound"} />
                  <span>{snap.muted ? (snap.audioBlocked ? "Ketuk untuk nyalakan audio" : "Nyalakan audio") : "Bisukan audio"}</span>
                </button>
                <span className="mono control__spec">{snap.spec ?? "Mengukur…"}</span>
                <button type="button" className="control control--stop" onClick={() => viewer.current?.stop()}>
                  <Icon name="stop" />
                  <span>Berhenti Pantau</span>
                </button>
              </div>
            )}
          </div>

          <div className="under-screen">
            <div className="statusline">
              <span className={`statusline__item${live && wake !== "on" ? " is-warn" : ""}`} data-testid="wake-status">
                <Icon name="lock" />
                <span>{wakeLabel}</span>
              </span>
              <span className="statusline__item mono" data-testid="connection-line">
                {live ? `WebRTC · DTLS-SRTP · ${snap.path ? PATH_LABEL[snap.path] : "jalur diperiksa"}` : `Signaling ${link === "online" ? "tersambung" : link === "connecting" ? "menyambung" : "terputus"}`}
              </span>
            </div>
            {(wake === "unsupported" || wake === "denied") && (
              <details className="wake-help">
                <summary>Layar bisa tidur sendiri. Apa yang bisa dilakukan?</summary>
                <p>iOS sebelum 18.4 belum menyediakan Wake Lock di mode PWA. Buka Nookwatch di tab Safari biasa, atau atur Auto-Lock perangkat lebih lama selama memantau.</p>
              </details>
            )}
            <p className="disclaimer">Alat pemantauan umum, bukan alat medis dan bukan pengganti pengawasan langsung. Jangan andalkan untuk keadaan darurat.</p>
          </div>

          <div className="viewer-actions">
            <button type="button" className="btn btn--ghost" onClick={onGoSettings}>
              Atur jaringan dan TURN
            </button>
          </div>
        </div>

        <aside className="viewer-side">
          <section className="sheet" aria-labelledby="devices-title">
            <header className="sheet__head">
              <h3 id="devices-title">Perangkat terpasang</h3>
              <span className={`tag${room && room.watching > 0 ? " tag--live" : ""}`} data-testid="watch-count">
                {revoked ? "Tidak tersambung" : room ? `${room.watching}/${room.limit} memantau` : "…"}
              </span>
            </header>
            <ul className="device-list" data-testid="device-list">
              {devices.map((d) => (
                <li key={d.id} className={d.revoked_at ? "is-revoked" : undefined} data-device={d.name}>
                  <div className="device__main">
                    <strong>
                      {d.name}
                      {d.you ? " · perangkat ini" : ""}
                    </strong>
                    <span>
                      {d.role === "camera" ? "Kamera" : "Viewer"} · {deviceStatus(d, room?.watching ?? 0)}
                    </span>
                  </div>
                  {d.role === "viewer" && !d.revoked_at && !revoked && (
                    <button type="button" className="btn btn--sm btn--ghost" onClick={() => setConfirm({ kind: "one", device: d })}>
                      Cabut akses
                    </button>
                  )}
                </li>
              ))}
            </ul>
            {listError && <p className="note is-warn">{listError}</p>}
            {!revoked && devices.some((d) => d.role === "viewer" && !d.revoked_at) && (
              <div className="rail-actions">
                <button type="button" className="btn btn--danger btn--block" onClick={() => setConfirm({ kind: "all" })}>
                  <Icon name="stop" />
                  <span>Cabut semua sesi viewer</span>
                </button>
              </div>
            )}
            <p className="note">Mencabut akses memutus sesi yang sedang berjalan dan membatalkan token perangkat itu.</p>
          </section>

          <section className="sheet" aria-labelledby="audit-title">
            <header className="sheet__head">
              <h3 id="audit-title">Audit ringkas</h3>
              <span className="tag">Append-only</span>
            </header>
            <ol className="audit" data-testid="audit-list">
              {events.map((e) => (
                <li key={e.id}>
                  <time dateTime={e.at}>{shortTime(e.at)}</time>
                  <span className="mono">{e.event}</span>
                  {e.detail && <p>{e.detail}</p>}
                </li>
              ))}
              {events.length === 0 && <li className="audit__empty">Belum ada peristiwa.</li>}
            </ol>
            <p className="note">Log mencatat peristiwa koneksi, bukan isi video atau audio.</p>
          </section>
        </aside>
      </div>

      {confirm && (
        <ConfirmDialog
          kicker="Cabut sesi"
          title={confirm.kind === "all" ? "Cabut semua sesi viewer?" : `Cabut akses ${confirm.device.name}?`}
          body={
            confirm.kind === "all"
              ? "Semua viewer, termasuk perangkat ini, langsung terputus. Kamera mati bila tidak ada lagi yang memantau."
              : "Perangkat ini langsung terputus dan tokennya tidak bisa dipakai lagi."
          }
          action={confirm.kind === "all" ? "Ya, cabut semua" : "Ya, cabut akses"}
          onConfirm={() => void doRevoke(confirm)}
          onClose={() => setConfirm(null)}
        />
      )}
    </section>
  );
}
