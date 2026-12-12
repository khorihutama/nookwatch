import { useCallback, useEffect, useRef, useState } from "react";
import { describeError, type Api, type AuditEvent, type DeviceView } from "../lib/api";
import { deviceStatus, shortTime } from "../lib/format";
import { useI18n } from "../lib/i18nContext";
import { pathLabel, PATH_TONE } from "../lib/icePath";
import type { LinkStatus, RoomState, SignalingClient } from "../lib/signaling";
import type { KV, NetworkSettings, Session } from "../lib/storage";
import {
  CAMERA_SWITCH_COOLDOWN_MS,
  computeRotatedVideoStyle,
  enterFullscreen,
  exitFullscreen,
  isFullscreenElement,
  loadRotation,
  nextRotation,
  saveRotation,
  shouldExitFullscreenOnKey,
  type FullscreenDocument,
  type FullscreenMode,
  type FullscreenTarget,
  type VideoRotation,
} from "../lib/videoControls";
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
  kv?: KV | null;
  initialSnap?: ViewerSnapshot;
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

export function ViewerPanel({
  session,
  client,
  api,
  network,
  link,
  room,
  onLeaveRevoked,
  onGoSettings,
  toast,
  kv = typeof localStorage !== "undefined" ? localStorage : null,
  initialSnap = INITIAL,
}: Props) {
  const { lang, t } = useI18n();
  const screenRef = useRef<HTMLDivElement>(null);
  const stageRef = useRef<HTMLDivElement>(null);
  const video = useRef<HTMLVideoElement>(null);
  const viewer = useRef<ViewerSession | null>(null);
  const networkRef = useRef(network);
  networkRef.current = network;
  const switchTimerRef = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const [snap, setSnap] = useState<ViewerSnapshot>(initialSnap);
  const [rotation, setRotation] = useState<VideoRotation>(() => loadRotation(kv));
  const [stageSize, setStageSize] = useState<{ width: number; height: number }>({ width: 0, height: 0 });
  const [fsMode, setFsMode] = useState<FullscreenMode>("none");
  const [switchingCamera, setSwitchingCamera] = useState(false);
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
  const isFullscreen = fsMode !== "none";
  const listError = listErrObj ? describeError(listErrObj, lang) : null;
  const noticeText = describeNotice(snap.notice, lang) ?? snap.message;

  const measureStage = useCallback(() => {
    const el = stageRef.current;
    if (!el) return;
    const rect = el.getBoundingClientRect();
    const w = Math.round(rect.width);
    const h = Math.round(rect.height);
    setStageSize((prev) => (prev.width === w && prev.height === h ? prev : { width: w, height: h }));
  }, []);

  useEffect(() => {
    if (!live) return;
    measureStage();
    const el = stageRef.current;
    let ro: ResizeObserver | null = null;
    if (el && typeof ResizeObserver !== "undefined") {
      ro = new ResizeObserver(() => measureStage());
      ro.observe(el);
    }
    const onResize = () => measureStage();
    window.addEventListener("resize", onResize);
    window.addEventListener("orientationchange", onResize);
    return () => {
      ro?.disconnect();
      window.removeEventListener("resize", onResize);
      window.removeEventListener("orientationchange", onResize);
    };
  }, [live, fsMode, rotation, measureStage]);

  useEffect(() => {
    const doc = typeof document !== "undefined" ? (document as unknown as FullscreenDocument) : null;
    const onFsChange = () => {
      const active = isFullscreenElement(screenRef.current, doc);
      setFsMode((prev) => {
        if (active) return "native";
        return prev === "native" ? "none" : prev;
      });
      measureStage();
    };
    document.addEventListener("fullscreenchange", onFsChange);
    document.addEventListener("webkitfullscreenchange", onFsChange);
    return () => {
      document.removeEventListener("fullscreenchange", onFsChange);
      document.removeEventListener("webkitfullscreenchange", onFsChange);
    };
  }, [measureStage]);

  useEffect(() => {
    if (fsMode !== "css") return;
    const prevOverflow = document.body.style.overflow;
    document.body.style.overflow = "hidden";
    const onKeyDown = (ev: KeyboardEvent) => {
      if (shouldExitFullscreenOnKey(fsMode, ev.key)) {
        setFsMode("none");
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => {
      document.body.style.overflow = prevOverflow;
      window.removeEventListener("keydown", onKeyDown);
    };
  }, [fsMode]);

  useEffect(() => {
    if (live) return;
    clearTimeout(switchTimerRef.current);
    setSwitchingCamera(false);
    if (fsMode !== "none") {
      const doc = typeof document !== "undefined" ? (document as unknown as FullscreenDocument) : null;
      void exitFullscreen(fsMode, doc).then(setFsMode);
    }
  }, [live, fsMode]);

  useEffect(() => {
    return () => {
      clearTimeout(switchTimerRef.current);
      const doc = typeof document !== "undefined" ? (document as unknown as FullscreenDocument) : null;
      if (isFullscreenElement(screenRef.current, doc)) {
        void exitFullscreen("native", doc);
      }
    };
  }, []);

  useEffect(() => {
    clearTimeout(switchTimerRef.current);
    setSwitchingCamera(false);
  }, [room?.camera_facing]);

  function handleRotate() {
    setRotation((prev) => {
      const next = nextRotation(prev);
      saveRotation(kv, next);
      return next;
    });
  }

  function handleSwitchCamera() {
    if (switchingCamera) return;
    if (!viewer.current?.switchCamera()) return;
    setSwitchingCamera(true);
    clearTimeout(switchTimerRef.current);
    switchTimerRef.current = setTimeout(() => setSwitchingCamera(false), CAMERA_SWITCH_COOLDOWN_MS);
  }

  async function handleToggleFullscreen() {
    const doc = typeof document !== "undefined" ? (document as unknown as FullscreenDocument) : null;
    if (fsMode !== "none") {
      const next = await exitFullscreen(fsMode, doc);
      setFsMode(next);
      return;
    }
    const target = screenRef.current as unknown as FullscreenTarget | null;
    const next = await enterFullscreen(target, doc);
    setFsMode(next);
  }

  const videoStyle = computeRotatedVideoStyle(rotation, stageSize);
  const rotateLabel = rotation === 0 ? t("btnRotate") : t("btnRotateDeg", { deg: rotation });
  const switchCameraLabel = switchingCamera
    ? t("btnSwitchCameraBusy")
    : room?.camera_facing === "back"
      ? t("btnSwitchCameraBack")
      : room?.camera_facing === "front"
        ? t("btnSwitchCameraFront")
        : t("btnSwitchCamera");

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
          <div ref={screenRef} className={`screen${fsMode === "css" ? " screen--css-fullscreen" : ""}`} data-fullscreen={fsMode}>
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

            <div ref={stageRef} className="screen__body">
              <video
                ref={video}
                className="screen__video"
                style={videoStyle}
                playsInline
                hidden={!live}
                data-testid="live-video"
                data-rotation={rotation}
                aria-label={t("viewerVideoAria", { room: session.roomName })}
              />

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
                <div className="screen__controls-group">
                  <button type="button" className="control" aria-pressed={snap.muted} onClick={() => viewer.current?.setMuted(!snap.muted)}>
                    <Icon name={snap.muted ? "mute" : "sound"} />
                    <span>{snap.muted ? (snap.audioBlocked ? t("btnTapUnmute") : t("btnUnmute")) : t("btnMute")}</span>
                  </button>
                  <button
                    type="button"
                    className="control"
                    data-testid="btn-rotate"
                    aria-label={t("btnRotateAria", { deg: rotation })}
                    onClick={handleRotate}
                  >
                    <Icon name="rotate" />
                    <span>{rotateLabel}</span>
                  </button>
                  <button
                    type="button"
                    className="control"
                    data-testid="btn-switch-camera"
                    disabled={switchingCamera}
                    aria-label={t("btnSwitchCameraAria")}
                    onClick={handleSwitchCamera}
                  >
                    <Icon name="flip" />
                    <span>{switchCameraLabel}</span>
                  </button>
                  <button
                    type="button"
                    className="control"
                    data-testid="btn-fullscreen"
                    aria-pressed={isFullscreen}
                    aria-label={isFullscreen ? t("btnExitFullscreenAria") : t("btnFullscreenAria")}
                    onClick={() => void handleToggleFullscreen()}
                  >
                    <Icon name={isFullscreen ? "compress" : "expand"} />
                    <span>{isFullscreen ? t("btnExitFullscreen") : t("btnFullscreen")}</span>
                  </button>
                </div>
                <div className="screen__controls-tail">
                  <span className="mono control__spec">{snap.spec ?? t("specMeasuring")}</span>
                  <button type="button" className="control control--stop" onClick={() => viewer.current?.stop()}>
                    <Icon name="stop" />
                    <span>{t("btnStopWatching")}</span>
                  </button>
                </div>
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
