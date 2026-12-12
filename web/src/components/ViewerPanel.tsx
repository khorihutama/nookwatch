import { useCallback, useEffect, useRef, useState } from "react";
import { describeError, type Api, type AuditEvent, type DeviceView } from "../lib/api";
import { deviceStatus, shortTime } from "../lib/format";
import { useI18n } from "../lib/i18nContext";
import { pathLabel, PATH_TONE } from "../lib/icePath";
import type { LinkStatus, RoomState, SignalingClient } from "../lib/signaling";
import type { NetworkSettings, Session } from "../lib/storage";
import { describeNotice, INITIAL, ViewerSession, type ViewerSnapshot } from "../lib/viewer";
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

function useClock(lang: "en" | "id"): string {
  const [now, setNow] = useState(() => new Date());
  useEffect(() => {
    const t = setInterval(() => setNow(new Date()), 15000);
    return () => clearInterval(t);
  }, []);
  return shortTime(now.toISOString(), now, lang);
}

export function ViewerPanel({ session, client, api, network, link, room, onLeaveRevoked, onGoSettings, toast }: Props) {
  const { lang, t } = useI18n();
  const video = useRef<HTMLVideoElement>(null);
  const viewer = useRef<ViewerSession | null>(null);
  const networkRef = useRef(network);
  networkRef.current = network;
  const [snap, setSnap] = useState<ViewerSnapshot>(INITIAL);
  const [devices, setDevices] = useState<DeviceView[]>([]);
  const [events, setEvents] = useState<AuditEvent[]>([]);
  const [listErrObj, setListErrObj] = useState<unknown>(null);
  const [confirm, setConfirm] = useState<Confirm>(null);
  const clock = useClock(lang);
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
      setListErrObj(null);
    } catch (e) {
      setListErrObj(e);
    }
  }, [api]);

  // Refresh lists when the room changes, and every 15 s while open.
  useEffect(() => {
    if (snap.phase === "revoked") return;
    void refresh();
    const tmr = setInterval(() => void refresh(), 15000);
    return () => clearInterval(tmr);
  }, [refresh, room?.watching, room?.camera_online, room?.viewers_online, snap.phase]);

  const revoked = snap.phase === "revoked" || link === "revoked" || link === "unauthorized";
  const phase = revoked ? "revoked" : snap.phase;
  const live = phase === "live";
  const listError = listErrObj ? describeError(listErrObj, lang) : null;
  const noticeText = describeNotice(snap.notice, lang) ?? snap.message;

  async function doRevoke(c: NonNullable<Confirm>) {
    try {
      if (c.kind === "all") {
        const r = await api.revokeAll();
        toast(t("revokedAllToast", { count: r.revoked }));
      } else {
        await api.revoke(c.device.id);
        toast(t("revokedOneToast", { name: c.device.name }));
      }
    } catch (e) {
      toast(describeError(e, lang));
    }
    void refresh();
  }

  const badge = (() => {
    if (live && snap.path) return { label: pathLabel(snap.path, lang), tone: PATH_TONE[snap.path] };
    switch (phase) {
      case "live":
        return { label: t("badgeCheckingPath"), tone: "" };
      case "connecting":
        return { label: t("badgePreparingPath"), tone: "" };
      case "disconnected":
        return { label: t("badgeDisconnected"), tone: "is-warn" };
      case "revoked":
        return { label: t("badgeRevoked"), tone: "is-warn" };
      case "busy":
        return { label: t("badgeViewerLimit"), tone: "is-warn" };
      case "offline":
        return { label: t("badgeCameraOffline"), tone: "is-warn" };
      default:
        return { label: t("badgePathInactive"), tone: "" };
    }
  })();

  const message = (() => {
    switch (phase) {
      case "disconnected":
        return { title: t("msgDisconnectedTitle"), desc: noticeText ?? t("msgDisconnectedDefault") };
      case "offline":
        return { title: t("msgOfflineTitle"), desc: noticeText ?? t("msgOfflineDefault") };
      case "busy":
        return { title: t("msgBusyTitle"), desc: noticeText ?? t("msgBusyDefault") };
      case "revoked":
        return {
          title: t("msgRevokedTitle"),
          desc:
            link === "unauthorized"
              ? t("msgRevokedUnauthorized")
              : snap.revokedBy
                ? t("msgRevokedBy", { by: snap.revokedBy })
                : t("msgRevokedGeneric"),
        };
      default:
        return null;
    }
  })();

  const wakeLabel = live
    ? wake === "on"
      ? t("wakeOn")
      : wake === "denied"
        ? t("wakeDenied")
        : wake === "unsupported"
          ? t("wakeUnsupportedLive")
          : t("wakeRequesting")
    : wake === "unsupported"
      ? t("wakeUnsupportedIdle")
      : t("wakeReadyIdle");

  const cameraLine = room ? (room.camera_online ? t("cameraOnlineLine") : t("cameraOfflineLine")) : t("cameraWaitingLine");

  const signalingStateLabel =
    link === "online" ? t("connSignalingOnline") : link === "connecting" ? t("connSignalingConnecting") : t("connSignalingOffline");

  return (
    <section className="panel" aria-labelledby="viewer-title" data-viewer-state={phase === "live" ? "live" : phase}>
      <div className="panel__head">
        <p className="kicker">{t("viewerKicker", { device: session.deviceName })}</p>
        <h2 id="viewer-title">{session.roomName}</h2>
        <p className="lede">{t("viewerLede")}</p>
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
                {live && <span className="badge badge--live">{t("viewerBadgeLive")}</span>}
                <span className="mono screen__time">{clock}</span>
              </span>
            </div>

            <div className="screen__body">
              <video ref={video} className="screen__video" playsInline hidden={!live} data-testid="live-video" aria-label={t("viewerVideoAria", { room: session.roomName })} />

              {phase === "standby" && (
                <div className="screen__standby">
                  <p className="kicker">{t("standbyKicker")}</p>
                  <h3>{t("standbyTitle")}</h3>
                  <p>{t("standbyBody")}</p>
                  <button type="button" className="btn btn--primary btn--lg" onClick={() => void viewer.current?.start()}>
                    <Icon name="play" />
                    <span>{t("startWatching")}</span>
                  </button>
                  <p className="screen__hint mono">{cameraLine}</p>
                </div>
              )}

              {phase === "connecting" && (
                <div className="screen__connecting" aria-live="polite">
                  <p className="kicker">{t("connectingKicker")}</p>
                  <h3>{t("connectingTitle")}</h3>
                  <p>{t("connectingBody")}</p>
                  <ol className="connect-steps">
                    {[t("connectStepSignaling"), t("connectStepMedia"), t("connectStepCamera")].map((label, i) => (
                      <li key={i} className={i < snap.step ? "is-done" : i === snap.step ? "is-active" : undefined}>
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
                          {t("btnBackToStandby")}
                        </button>
                        <button type="button" className="btn btn--ghost" onClick={() => onLeaveRevoked(true)}>
                          {t("btnOpenSettings")}
                        </button>
                      </>
                    ) : (
                      <>
                        <button type="button" className="btn btn--primary" onClick={() => void viewer.current?.start()}>
                          {phase === "disconnected" ? t("btnReconnect") : t("btnRetry")}
                        </button>
                        <button type="button" className="btn btn--ghost" onClick={() => viewer.current?.reset()}>
                          {t("btnBackToStandby")}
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
                  <span>{snap.muted ? (snap.audioBlocked ? t("btnTapUnmute") : t("btnUnmute")) : t("btnMute")}</span>
                </button>
                <span className="mono control__spec">{snap.spec ?? t("specMeasuring")}</span>
                <button type="button" className="control control--stop" onClick={() => viewer.current?.stop()}>
                  <Icon name="stop" />
                  <span>{t("btnStopWatching")}</span>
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
                {live
                  ? t("connLineLive", { path: snap.path ? pathLabel(snap.path, lang) : t("connLinePathChecking") })
                  : t("connLineSignaling", { state: signalingStateLabel })}
              </span>
            </div>
            {(wake === "unsupported" || wake === "denied") && (
              <details className="wake-help">
                <summary>{t("wakeHelpSummary")}</summary>
                <p>{t("wakeHelpBody")}</p>
              </details>
            )}
            <p className="disclaimer">{t("viewerDisclaimer")}</p>
          </div>

          <div className="viewer-actions">
            <button type="button" className="btn btn--ghost" onClick={onGoSettings}>
              {t("btnConfigureNetwork")}
            </button>
          </div>
        </div>

        <aside className="viewer-side">
          <section className="sheet" aria-labelledby="devices-title">
            <header className="sheet__head">
              <h3 id="devices-title">{t("devicesTitle")}</h3>
              <span className={`tag${room && room.watching > 0 ? " tag--live" : ""}`} data-testid="watch-count">
                {revoked ? t("watchCountNotConnected") : room ? t("watchCountActive", { watching: room.watching, limit: room.limit }) : "…"}
              </span>
            </header>
            <ul className="device-list" data-testid="device-list">
              {devices.map((d) => (
                <li key={d.id} className={d.revoked_at ? "is-revoked" : undefined} data-device={d.name}>
                  <div className="device__main">
                    <strong>
                      {d.name}
                      {d.you ? t("deviceThisDevice") : ""}
                    </strong>
                    <span>
                      {d.role === "camera" ? t("roleCamera") : t("roleViewer")} · {deviceStatus(d, room?.watching ?? 0, lang)}
                    </span>
                  </div>
                  {d.role === "viewer" && !d.revoked_at && !revoked && (
                    <button type="button" className="btn btn--sm btn--ghost" onClick={() => setConfirm({ kind: "one", device: d })}>
                      {t("btnRevokeAccess")}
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
                  <span>{t("btnRevokeAll")}</span>
                </button>
              </div>
            )}
            <p className="note">{t("devicesNote")}</p>
          </section>

          <section className="sheet" aria-labelledby="audit-title">
            <header className="sheet__head">
              <h3 id="audit-title">{t("auditTitle")}</h3>
              <span className="tag">{t("auditTag")}</span>
            </header>
            <ol className="audit" data-testid="audit-list">
              {events.map((e) => (
                <li key={e.id}>
                  <time dateTime={e.at}>{shortTime(e.at, new Date(), lang)}</time>
                  <span className="mono">{e.event}</span>
                  {e.detail && <p>{e.detail}</p>}
                </li>
              ))}
              {events.length === 0 && <li className="audit__empty">{t("auditEmpty")}</li>}
            </ol>
            <p className="note">{t("auditNote")}</p>
          </section>
        </aside>
      </div>

      {confirm && (
        <ConfirmDialog
          kicker={t("confirmRevokeKicker")}
          title={confirm.kind === "all" ? t("confirmRevokeAllTitle") : t("confirmRevokeOneTitle", { name: confirm.device.name })}
          body={confirm.kind === "all" ? t("confirmRevokeAllBody") : t("confirmRevokeOneBody")}
          action={confirm.kind === "all" ? t("confirmRevokeAllAction") : t("confirmRevokeOneAction")}
          onConfirm={() => void doRevoke(confirm)}
          onClose={() => setConfirm(null)}
        />
      )}
    </section>
  );
}
