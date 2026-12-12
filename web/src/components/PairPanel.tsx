import { useEffect, useId, useState, type FormEvent } from "react";
import { Api, describeError } from "../lib/api";
import { translate, type Lang } from "../lib/i18n";
import { useI18n } from "../lib/i18nContext";
import { parsePairHash, parsePairInput, type PairInput } from "../lib/pairing";
import type { Session } from "../lib/storage";
import { checkDeviceName } from "../lib/validate";
import { Icon } from "./Icons";
import { ScanDialog, scanSupported } from "./ScanDialog";

interface Props {
  /** Server origin from the network settings; "" means this page's origin. */
  server: string;
  onPaired: (s: Session) => void;
}

function defaultName(lang: Lang): string {
  const ua = typeof navigator !== "undefined" ? navigator.userAgent : "";
  const fallback = translate(lang, "defaultDeviceFallback");
  const device = /iPhone/.test(ua) ? "iPhone" : /iPad/.test(ua) ? "iPad" : /Android/.test(ua) ? "Android" : /Mac/.test(ua) ? "Mac" : /Windows/.test(ua) ? "PC" : fallback;
  const browser = /Edg\//.test(ua) ? "Edge" : /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome" : /Safari\//.test(ua) ? "Safari" : "Browser";
  return `${device} · ${browser}`;
}

export function PairPanel({ server, onPaired }: Props) {
  const { lang, t } = useI18n();
  const ids = { pair: useId(), pairHint: useId(), pairErr: useId(), name: useId(), nameHint: useId(), nameErr: useId() };
  const [input, setInput] = useState("");
  const [name, setName] = useState(() => defaultName(lang));
  const [inputTouched, setInputTouched] = useState(false);
  const [nameTouched, setNameTouched] = useState(false);
  const [formErrObj, setFormErrObj] = useState<unknown>(null);
  const [busy, setBusy] = useState(false);
  const [scanning, setScanning] = useState(false);
  const [fromLink, setFromLink] = useState(false);

  useEffect(() => {
    if (typeof window === "undefined") return;
    const h = parsePairHash(window.location.hash);
    if (!h) return;
    setInput(h.uri);
    setFromLink(true);
    window.history.replaceState(null, "", window.location.pathname + window.location.search);
  }, []);

  const parsed = input.trim() ? parsePairInput(input, lang) : null;
  const qrServer = parsed?.ok && parsed.value.kind === "qr" ? parsed.value.server : null;
  const target = qrServer ?? server;
  const inputError = inputTouched ? (() => { const p = parsePairInput(input, lang); return p.ok ? null : p.message; })() : null;
  const nameError = nameTouched ? (() => { const n = checkDeviceName(name, lang); return n.ok ? null : n.message; })() : null;
  const formError = formErrObj ? describeError(formErrObj, lang) : null;
  const hostDisplay = target ? new URL(target).host : typeof location !== "undefined" ? location.host : "localhost";

  async function submit(e: FormEvent) {
    e.preventDefault();
    setFormErrObj(null);
    setInputTouched(true);
    setNameTouched(true);
    const p = parsePairInput(input, lang);
    const n = checkDeviceName(name, lang);
    if (!p.ok || !n.ok) return;
    await redeem(p.value, n.name);
  }

  async function redeem(p: PairInput, deviceName: string) {
    const origin = p.kind === "qr" && p.server ? p.server : server;
    setBusy(true);
    try {
      const api = new Api(origin, null);
      const r =
        p.kind === "code"
          ? await api.redeem({ code: p.code, device_name: deviceName })
          : await api.redeem({ pairing_id: p.pairingId, secret: p.secret, device_name: deviceName });
      onPaired({ token: r.token, deviceId: r.device_id, deviceName, roomId: r.room_id, roomName: r.room_name, server: origin });
    } catch (err) {
      setFormErrObj(err);
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="panel" aria-labelledby="pair-title">
      <div className="panel__head">
        <p className="kicker">{t("pairKicker")}</p>
        <h2 id="pair-title">{t("pairTitle")}</h2>
        <p className="lede">{t("pairLede")}</p>
      </div>

      <div className="net-layout">
        <form className="sheet net-form" onSubmit={submit} noValidate aria-busy={busy}>
          <header className="sheet__head">
            <h3>{t("pairCardTitle")}</h3>
            <span className="tag">{t("pairTagOneTime")}</span>
          </header>

          <div className="field">
            <label htmlFor={ids.pair}>{t("pairInputLabel")}</label>
            <div className="field__with-button">
              <input
                id={ids.pair}
                name="pairInput"
                type="text"
                autoComplete="off"
                spellCheck={false}
                inputMode="text"
                placeholder={t("pairInputPlaceholder")}
                value={input}
                aria-invalid={inputError ? true : undefined}
                aria-describedby={`${ids.pairHint} ${ids.pairErr}`}
                onChange={(e) => setInput(e.target.value)}
                onBlur={() => input.trim() && setInputTouched(true)}
              />
              {scanSupported() && (
                <button type="button" className="btn btn--sm btn--ghost" onClick={() => setScanning(true)}>
                  <Icon name="scan" />
                  <span>{t("pairScanButton")}</span>
                </button>
              )}
            </div>
            <p className="field-hint" id={ids.pairHint}>
              {scanSupported()
                ? t("pairHintSupported")
                : typeof window !== "undefined" && !window.isSecureContext
                  ? t("pairHintLocalHttp")
                  : t("pairHintUnsupported")}
            </p>
            <p className="field-error" id={ids.pairErr} hidden={!inputError}>
              {inputError}
            </p>
          </div>

          <div className="field">
            <label htmlFor={ids.name}>{t("pairDeviceNameLabel")}</label>
            <input
              id={ids.name}
              name="deviceName"
              type="text"
              autoComplete="off"
              maxLength={60}
              value={name}
              aria-invalid={nameError ? true : undefined}
              aria-describedby={`${ids.nameHint} ${ids.nameErr}`}
              onChange={(e) => setName(e.target.value)}
              onBlur={() => setNameTouched(true)}
            />
            <p className="field-hint" id={ids.nameHint}>
              {t("pairDeviceNameHint")}
            </p>
            <p className="field-error" id={ids.nameErr} hidden={!nameError}>
              {nameError}
            </p>
          </div>

          <p className="form-help mono" data-testid="pair-server">
            {t("pairServerPrefix", { host: hostDisplay })}
            {qrServer && qrServer !== server ? t("pairServerFromQr") : ""}
          </p>

          <div className="form-actions">
            <button type="submit" className="btn btn--primary" disabled={busy}>
              {busy ? t("pairSubmitting") : t("pairSubmit")}
            </button>
          </div>
          <p className={formError ? "form-status is-warn" : "form-status"} role="status" aria-live="polite">
            {formError ?? (fromLink ? t("pairLinkPrefilled") : "")}
          </p>
        </form>

        <aside className="net-side">
          <section className="sheet sheet--quiet">
            <header className="sheet__head">
              <h3>{t("pairSideTitle")}</h3>
            </header>
            <ul className="checklist">
              <li>
                <Icon name="check" />
                <span>{t("pairSideCheck1")}</span>
              </li>
              <li>
                <Icon name="check" />
                <span>{t("pairSideCheck2")}</span>
              </li>
              <li>
                <Icon name="check" />
                <span>{t("pairSideCheck3")}</span>
              </li>
            </ul>
            <p className="note">{t("pairSideNote")}</p>
          </section>
        </aside>
      </div>

      {scanning && (
        <ScanDialog
          onClose={() => setScanning(false)}
          onResult={(text) => {
            setScanning(false);
            setInput(text);
            setInputTouched(true);
          }}
        />
      )}
    </section>
  );
}
