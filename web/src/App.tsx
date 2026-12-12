import { useCallback, useEffect, useMemo, useRef, useState, type KeyboardEvent } from "react";
import { NetworkPanel } from "./components/NetworkPanel";
import { PairPanel } from "./components/PairPanel";
import { ViewerPanel } from "./components/ViewerPanel";
import { IconSprite } from "./components/Icons";
import { Api } from "./lib/api";
import type { Lang } from "./lib/i18n";
import { I18nProvider, useI18n } from "./lib/i18nContext";
import { SignalingClient, type LinkStatus, type RoomState } from "./lib/signaling";
import { clearSession, loadNetwork, loadSession, resetNetwork, saveNetwork, saveSession, type KV, type NetworkSettings, type Session } from "./lib/storage";
import { wsUrl } from "./lib/validate";

type Tab = "viewer" | "network";
const TAB_IDS: Tab[] = ["viewer", "network"];

const defaultKv: KV | null = typeof window !== "undefined" ? window.localStorage : null;

/** Keeps one signaling connection per paired session. */
function useSignaling(session: Session | null) {
  const [link, setLink] = useState<LinkStatus>("offline");
  const [room, setRoom] = useState<RoomState | null>(null);
  const client = useMemo(
    () => (session ? new SignalingClient(wsUrl(session.server || (typeof location !== "undefined" ? location.origin : "http://127.0.0.1")), session.token) : null),
    [session],
  );

  useEffect(() => {
    if (!client) return;
    const offStatus = client.onStatus(setLink);
    const offMsg = client.onMessage((m) => {
      if (m.type === "state" && m.state) setRoom(m.state);
      if (m.type === "camera_offline") setRoom((r) => (r ? { ...r, camera_online: false, watching: 0, you_watching: false, camera_facing: undefined } : r));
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

function AppShell({ kv }: { kv: KV | null }) {
  const { lang, setLang, t } = useI18n();
  const [session, setSession] = useState<Session | null>(() => (kv ? loadSession(kv) : null));
  const [network, setNetwork] = useState<NetworkSettings>(() => (kv ? loadNetwork(kv) : { customTurn: false, turnUrls: "", turnUsername: "", turnCredential: "", signalingUrl: "" }));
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
    if (kv) saveSession(kv, s);
    if (s.server !== network.signalingUrl) {
      const n = { ...network, signalingUrl: s.server };
      if (kv) saveNetwork(kv, n);
      setNetwork(n);
      setNetVersion((v) => v + 1);
    }
    setSession(s);
    showToast(t("pairedToast", { room: s.roomName }));
  }

  function leaveRevoked(thenSettings: boolean) {
    if (kv) clearSession(kv);
    setSession(null);
    if (thenSettings) setTab("network");
  }

  function saveNet(n: NetworkSettings): string | null {
    if (kv) saveNetwork(kv, n);
    setNetwork(n);
    if (session && session.server !== n.signalingUrl) {
      if (kv) clearSession(kv);
      setSession(null);
      return t("serverChangedResetPairing");
    }
    return null;
  }

  function resetNet() {
    if (kv) resetNetwork(kv);
    setNetwork(kv ? loadNetwork(kv) : { customTurn: false, turnUrls: "", turnUsername: "", turnCredential: "", signalingUrl: "" });
    setNetVersion((v) => v + 1);
    if (session && session.server !== "") {
      if (kv) clearSession(kv);
      setSession(null);
    }
  }

  function onTabKey(e: KeyboardEvent<HTMLDivElement>) {
    const i = TAB_IDS.indexOf(tab);
    let next = i;
    if (e.key === "ArrowRight") next = (i + 1) % TAB_IDS.length;
    else if (e.key === "ArrowLeft") next = (i - 1 + TAB_IDS.length) % TAB_IDS.length;
    else if (e.key === "Home") next = 0;
    else if (e.key === "End") next = TAB_IDS.length - 1;
    else return;
    e.preventDefault();
    const nextTab = TAB_IDS[next]!;
    setTab(nextTab);
    tabRefs.current[nextTab]?.focus();
  }

  const tabs: { id: Tab; label: string }[] = [
    { id: "viewer", label: t("tabViewer") },
    { id: "network", label: t("tabNetwork") },
  ];

  const status = !session
    ? { state: "off", label: t("statusNotPaired") }
    : link === "online"
      ? { state: room?.you_watching ? "live" : "off", label: t("statusWssConnected") }
      : link === "connecting"
        ? { state: "off", label: t("statusWssConnecting") }
        : { state: "error", label: link === "revoked" ? t("statusSessionRevoked") : t("statusWssDisconnected") };

  return (
    <>
      <a className="skip-link" href="#main">
        {t("skipToContent")}
      </a>
      <IconSprite />

      <header className="topbar">
        <div className="shell topbar__inner">
          <a className="wordmark" href="#main">
            Nookwatch
          </a>
          <div className="topbar__right">
            <div className="lang-toggle" role="group" aria-label={t("langSwitcherLabel")} data-testid="lang-toggle">
              <button
                type="button"
                className={`lang-toggle__btn${lang === "en" ? " is-active" : ""}`}
                aria-pressed={lang === "en"}
                aria-label={t("langEnLabel")}
                onClick={() => setLang("en")}
              >
                EN
              </button>
              <button
                type="button"
                className={`lang-toggle__btn${lang === "id" ? " is-active" : ""}`}
                aria-pressed={lang === "id"}
                aria-label={t("langIdLabel")}
                onClick={() => setLang("id")}
              >
                ID
              </button>
            </div>
            <p className="topbar__status" data-global-state={status.state} data-testid="link-status">
              <span className="dot" aria-hidden="true" />
              <span>{status.label}</span>
            </p>
          </div>
        </div>
      </header>

      <nav className="shell tabs" aria-label={t("navAriaLabel")}>
        <div className="tabs__list" role="tablist" aria-label={t("tablistAriaLabel")} onKeyDown={onTabKey}>
          {tabs.map((item) => (
            <button
              key={item.id}
              ref={(el) => {
                tabRefs.current[item.id] = el;
              }}
              className="tab"
              id={`tab-${item.id}`}
              role="tab"
              aria-selected={tab === item.id}
              aria-controls={`panel-${item.id}`}
              tabIndex={tab === item.id ? 0 : -1}
              onClick={() => setTab(item.id)}
            >
              {item.label}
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
            <strong>{t("footerTitle")}</strong> {t("footerDisclaimer")}
          </p>
          <p className="footer__note">{t("footerNote")}</p>
        </div>
      </footer>

      <div className="toast" role="status" aria-live="polite" hidden={!toast}>
        {toast}
      </div>
    </>
  );
}

export function App({ initialLang, kv }: { initialLang?: Lang; kv?: KV | null } = {}) {
  const storage = kv === undefined ? defaultKv : kv;
  return (
    <I18nProvider initialLang={initialLang} kv={storage}>
      <AppShell kv={storage} />
    </I18nProvider>
  );
}
