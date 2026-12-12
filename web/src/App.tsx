import { useCallback, useEffect, useMemo, useRef, useState, type KeyboardEvent } from "react";
import { NetworkPanel } from "./components/NetworkPanel";
import { PairPanel } from "./components/PairPanel";
import { ViewerPanel } from "./components/ViewerPanel";
import { IconSprite } from "./components/Icons";
import { Api } from "./lib/api";
import { SignalingClient, type LinkStatus, type RoomState } from "./lib/signaling";
import { clearSession, loadNetwork, loadSession, resetNetwork, saveNetwork, saveSession, type NetworkSettings, type Session } from "./lib/storage";
import { wsUrl } from "./lib/validate";

type Tab = "viewer" | "network";
const TABS: { id: Tab; label: string }[] = [
  { id: "viewer", label: "Viewer" },
  { id: "network", label: "Jaringan" },
];

const kv = window.localStorage;

/** Keeps one signaling connection per paired session. */
function useSignaling(session: Session | null) {
  const [link, setLink] = useState<LinkStatus>("offline");
  const [room, setRoom] = useState<RoomState | null>(null);
  const client = useMemo(() => (session ? new SignalingClient(wsUrl(session.server || location.origin), session.token) : null), [session]);

  useEffect(() => {
    if (!client) return;
    const offStatus = client.onStatus(setLink);
    const offMsg = client.onMessage((m) => {
      if (m.type === "state" && m.state) setRoom(m.state);
      if (m.type === "camera_offline") setRoom((r) => (r ? { ...r, camera_online: false, watching: 0, you_watching: false } : r));
    });
    client.connect();
    return () => {
      offStatus();
      offMsg();
      client.close();
      setRoom(null);
    };
  }, [client]);
  return { client, link, room };
}

export function App() {
  const [session, setSession] = useState<Session | null>(() => loadSession(kv));
  const [network, setNetwork] = useState<NetworkSettings>(() => loadNetwork(kv));
  const [tab, setTab] = useState<Tab>("viewer");
  const [toast, setToast] = useState<string | null>(null);
  // Bumped when settings change outside the form, so the form reloads them.
  const [netVersion, setNetVersion] = useState(0);
  const toastTimer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const tabRefs = useRef<Record<Tab, HTMLButtonElement | null>>({ viewer: null, network: null });

  const { client, link, room } = useSignaling(session);
  const api = useMemo(() => (session ? new Api(session.server, session.token) : null), [session]);

  const showToast = useCallback((msg: string) => {
    setToast(msg);
    clearTimeout(toastTimer.current);
    toastTimer.current = setTimeout(() => setToast(null), 4200);
  }, []);

  function paired(s: Session) {
    saveSession(kv, s);
    if (s.server !== network.signalingUrl) {
      const n = { ...network, signalingUrl: s.server };
      saveNetwork(kv, n);
      setNetwork(n);
      setNetVersion((v) => v + 1);
    }
    setSession(s);
    showToast(`Perangkat terpasang ke ${s.roomName}.`);
  }

  function leaveRevoked(thenSettings: boolean) {
    clearSession(kv);
    setSession(null);
    if (thenSettings) setTab("network");
  }

  function saveNet(n: NetworkSettings): string | null {
    saveNetwork(kv, n);
    setNetwork(n);
    if (session && session.server !== n.signalingUrl) {
      clearSession(kv);
      setSession(null);
      return "Tersimpan. Server berganti, jadi pairing perangkat ini dihapus; pasangkan ulang.";
    }
    return null;
  }

  function resetNet() {
    resetNetwork(kv);
    setNetwork(loadNetwork(kv));
    setNetVersion((v) => v + 1);
    if (session && session.server !== "") {
      clearSession(kv);
      setSession(null);
    }
  }

  function onTabKey(e: KeyboardEvent<HTMLDivElement>) {
    const i = TABS.findIndex((t) => t.id === tab);
    let next = i;
    if (e.key === "ArrowRight") next = (i + 1) % TABS.length;
    else if (e.key === "ArrowLeft") next = (i - 1 + TABS.length) % TABS.length;
    else if (e.key === "Home") next = 0;
    else if (e.key === "End") next = TABS.length - 1;
    else return;
    e.preventDefault();
    const t = TABS[next]!.id;
    setTab(t);
    tabRefs.current[t]?.focus();
  }

  const status = !session
    ? { state: "off", label: "Belum terpasang" }
    : link === "online"
      ? { state: room?.you_watching ? "live" : "off", label: "WSS tersambung" }
      : link === "connecting"
        ? { state: "off", label: "Menyambung WSS" }
        : { state: "error", label: link === "revoked" ? "Sesi dicabut" : "WSS terputus" };

  return (
    <>
      <a className="skip-link" href="#main">
        Lewati ke konten
      </a>
      <IconSprite />

      <header className="topbar">
        <div className="shell topbar__inner">
          <a className="wordmark" href="#main">
            Nookwatch
          </a>
          <div className="topbar__right">
            <p className="topbar__status" data-global-state={status.state} data-testid="link-status">
              <span className="dot" aria-hidden="true" />
              <span>{status.label}</span>
            </p>
          </div>
        </div>
      </header>

      <nav className="shell tabs" aria-label="Ruang Nookwatch">
        <div className="tabs__list" role="tablist" aria-label="Pilih ruang" onKeyDown={onTabKey}>
          {TABS.map((t) => (
            <button
              key={t.id}
              ref={(el) => {
                tabRefs.current[t.id] = el;
              }}
              className="tab"
              id={`tab-${t.id}`}
              role="tab"
              aria-selected={tab === t.id}
              aria-controls={`panel-${t.id}`}
              tabIndex={tab === t.id ? 0 : -1}
              onClick={() => setTab(t.id)}
            >
              {t.label}
            </button>
          ))}
        </div>
      </nav>

      <main id="main" className="shell main">
        <div id="panel-viewer" role="tabpanel" aria-labelledby="tab-viewer" hidden={tab !== "viewer"}>
          {session && client && api ? (
            <ViewerPanel
              session={session}
              client={client}
              api={api}
              network={network}
              link={link}
              room={room}
              onLeaveRevoked={leaveRevoked}
              onGoSettings={() => setTab("network")}
              toast={showToast}
            />
          ) : (
            <PairPanel server={network.signalingUrl} onPaired={paired} />
          )}
        </div>
        <div id="panel-network" role="tabpanel" aria-labelledby="tab-network" hidden={tab !== "network"}>
          <NetworkPanel key={netVersion} network={network} paired={!!session} onSave={saveNet} onReset={resetNet} />
        </div>
      </main>

      <footer className="footer">
        <div className="shell footer__inner">
          <p>
            <strong>Nookwatch</strong> adalah alat pemantauan umum, bukan alat medis dan bukan pengganti pengawasan langsung.
          </p>
          <p className="footer__note">Video dan audio mengalir langsung antar perangkat lewat WebRTC terenkripsi. Tidak ada rekaman yang disimpan.</p>
        </div>
      </footer>

      <div className="toast" role="status" aria-live="polite" hidden={!toast}>
        {toast}
      </div>
    </>
  );
}
