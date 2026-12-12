import { useId, useState, type FormEvent } from "react";
import { Api, describeError } from "../lib/api";
import { useI18n } from "../lib/i18nContext";
import { DEFAULT_NETWORK, isCustomised, type NetworkSettings } from "../lib/storage";
import { checkSignalingUrl, checkTurnForm, type TurnErrors } from "../lib/validate";
import { Icon } from "./Icons";

interface Props {
  network: NetworkSettings;
  paired: boolean;
  /** Saves locally. Returns a note to show (for example, that pairing is needed again). */
  onSave: (n: NetworkSettings) => string | null;
  onReset: () => void;
}

type Errors = TurnErrors & { signaling?: string };
type FieldKey = keyof Errors;
type ProbeState = { kind: "ok"; host: string } | { kind: "not_ok" } | { kind: "err"; error: unknown } | null;
type StatusState = { kind: "check_fields" } | { kind: "saved" } | { kind: "reset" } | { kind: "custom"; text: string; warn: boolean } | null;

export function NetworkPanel({ network, paired, onSave, onReset }: Props) {
  const { lang, t } = useI18n();
  const id = {
    sw: useId(),
    urls: useId(),
    urlsHint: useId(),
    urlsErr: useId(),
    user: useId(),
    userErr: useId(),
    cred: useId(),
    credHint: useId(),
    credErr: useId(),
    sig: useId(),
    sigHint: useId(),
    sigErr: useId(),
  };
  const [form, setForm] = useState<NetworkSettings>(network);
  const [touched, setTouched] = useState<Partial<Record<FieldKey, boolean>>>({});
  const [showCred, setShowCred] = useState(false);
  const [statusState, setStatusState] = useState<StatusState>(null);
  const [probeState, setProbeState] = useState<ProbeState>(null);
  const [probing, setProbing] = useState(false);

  const set = <K extends keyof NetworkSettings>(k: K, v: NetworkSettings[K]) => setForm((f) => ({ ...f, [k]: v }));

  function validate(f: NetworkSettings): Errors {
    const e: Errors = checkTurnForm({ enabled: f.customTurn, urls: f.turnUrls, username: f.turnUsername, credential: f.turnCredential }, lang);
    if (f.signalingUrl.trim() !== "") {
      const c = checkSignalingUrl(f.signalingUrl, lang);
      if (!c.ok) e.signaling = c.message;
    }
    return e;
  }

  const allErrors = validate(form);
  const errors: Errors = {
    urls: touched.urls ? allErrors.urls : undefined,
    username: touched.username ? allErrors.username : undefined,
    credential: touched.credential ? allErrors.credential : undefined,
    signaling: touched.signaling ? allErrors.signaling : undefined,
  };

  const blur = (k: FieldKey) => () => setTouched((prev) => ({ ...prev, [k]: true }));

  function submit(e: FormEvent) {
    e.preventDefault();
    setTouched({ urls: true, username: true, credential: true, signaling: true });
    const errs = validate(form);
    if (Object.values(errs).some(Boolean)) {
      setStatusState({ kind: "check_fields" });
      return;
    }
    const sig = form.signalingUrl.trim() ? checkSignalingUrl(form.signalingUrl, lang) : null;
    const clean: NetworkSettings = {
      ...form,
      turnUrls: form.customTurn ? form.turnUrls.trim() : "",
      turnUsername: form.customTurn ? form.turnUsername.trim() : "",
      turnCredential: form.customTurn ? form.turnCredential : "",
      signalingUrl: sig && sig.ok ? sig.origin : "",
    };
    setForm(clean);
    const note = onSave(clean);
    setStatusState(note ? { kind: "custom", text: note, warn: true } : { kind: "saved" });
  }

  function reset() {
    onReset();
    setForm({ ...DEFAULT_NETWORK });
    setTouched({});
    setShowCred(false);
    setProbeState(null);
    setStatusState({ kind: "reset" });
  }

  async function test() {
    let origin = "";
    if (form.signalingUrl.trim()) {
      const c = checkSignalingUrl(form.signalingUrl, lang);
      if (!c.ok) {
        setTouched((prev) => ({ ...prev, signaling: true }));
        return;
      }
      origin = c.origin;
    }
    setProbing(true);
    setProbeState(null);
    try {
      const h = await new Api(origin, null).health();
      const host = origin ? new URL(origin).host : typeof location !== "undefined" ? location.host : "localhost";
      setProbeState(h.status === "ok" ? { kind: "ok", host } : { kind: "not_ok" });
    } catch (err) {
      setProbeState({ kind: "err", error: err });
    } finally {
      setProbing(false);
    }
  }

  const probe =
    probeState === null
      ? null
      : probeState.kind === "ok"
        ? { text: t("netProbeOk", { host: probeState.host }), warn: false }
        : probeState.kind === "not_ok"
          ? { text: t("netProbeNotOk"), warn: true }
          : { text: describeError(probeState.error, lang), warn: true };

  const status =
    statusState === null
      ? null
      : statusState.kind === "check_fields"
        ? { text: t("netStatusCheckFields"), warn: true }
        : statusState.kind === "saved"
          ? { text: t("netStatusSaved"), warn: false }
          : statusState.kind === "reset"
            ? { text: t("netStatusReset"), warn: false }
            : { text: statusState.text, warn: statusState.warn };

  const turnOff = !form.customTurn;

  return (
    <section className="panel" aria-labelledby="net-title">
      <div className="panel__head">
        <p className="kicker">{t("netKicker")}</p>
        <h2 id="net-title">{t("netTitle")}</h2>
        <p className="lede">{t("netLede")}</p>
      </div>

      <div className="net-layout">
        <form className="sheet net-form" onSubmit={submit} noValidate>
          <header className="sheet__head">
            <h3>{t("netCardTitle")}</h3>
            <span className="tag" data-testid="saved-tag">
              {isCustomised(network) ? t("tagCustom") : t("tagDefault")}
            </span>
          </header>

          <div className="switch-row">
            <div>
              <label className="switch-label" htmlFor={id.sw}>
                {t("netTurnSwitchLabel")}
              </label>
              <p className="field-hint">{t("netTurnSwitchHint")}</p>
            </div>
            <input className="switch" type="checkbox" id={id.sw} checked={form.customTurn} onChange={(e) => set("customTurn", e.target.checked)} />
          </div>

          <div className={turnOff ? "turn-fields is-disabled" : "turn-fields"}>
            <div className="field">
              <label htmlFor={id.urls}>{t("netTurnUrlsLabel")}</label>
              <input
                id={id.urls}
                type="text"
                inputMode="url"
                autoComplete="off"
                spellCheck={false}
                placeholder="turn:turn.example.com:3478?transport=udp"
                disabled={turnOff}
                value={form.turnUrls}
                aria-invalid={errors.urls ? true : undefined}
                aria-describedby={`${id.urlsHint} ${id.urlsErr}`}
                onChange={(e) => set("turnUrls", e.target.value)}
                onBlur={blur("urls")}
              />
              <p className="field-hint" id={id.urlsHint}>
                {t("netTurnUrlsHintPrefix")}
                <span className="mono">stun:</span>, <span className="mono">stuns:</span>, <span className="mono">turn:</span>, <span className="mono">turns:</span>
                {t("netTurnUrlsHintSuffix")}
              </p>
              <p className="field-error" id={id.urlsErr} hidden={!errors.urls}>
                {errors.urls}
              </p>
            </div>

            <div className="field">
              <label htmlFor={id.user}>{t("netUsernameLabel")}</label>
              <input
                id={id.user}
                type="text"
                autoComplete="off"
                spellCheck={false}
                placeholder="nookwatch"
                disabled={turnOff}
                value={form.turnUsername}
                aria-invalid={errors.username ? true : undefined}
                aria-describedby={id.userErr}
                onChange={(e) => set("turnUsername", e.target.value)}
                onBlur={blur("username")}
              />
              <p className="field-hint">
                {t("netUsernameHintPrefix")}
                <span className="mono">turn:</span>
                {t("netUsernameHintJoin")}
                <span className="mono">turns:</span>.
              </p>
              <p className="field-error" id={id.userErr} hidden={!errors.username}>
                {errors.username}
              </p>
            </div>

            <div className="field">
              <label htmlFor={id.cred}>{t("netCredentialLabel")}</label>
              <div className="field__with-button">
                <input
                  id={id.cred}
                  type={showCred ? "text" : "password"}
                  autoComplete="new-password"
                  spellCheck={false}
                  placeholder={t("netCredentialPlaceholder")}
                  disabled={turnOff}
                  value={form.turnCredential}
                  aria-invalid={errors.credential ? true : undefined}
                  aria-describedby={`${id.credHint} ${id.credErr}`}
                  onChange={(e) => set("turnCredential", e.target.value)}
                  onBlur={blur("credential")}
                />
                <button type="button" className="btn btn--sm btn--ghost" aria-pressed={showCred} disabled={turnOff} onClick={() => setShowCred((v) => !v)}>
                  {showCred ? t("netBtnHide") : t("netBtnShow")}
                </button>
              </div>
              <p className="field-hint" id={id.credHint}>
                {t("netCredentialHint")}
              </p>
              <p className="field-error" id={id.credErr} hidden={!errors.credential}>
                {errors.credential}
              </p>
            </div>
          </div>

          <div className="field">
            <label htmlFor={id.sig}>{t("netSigUrlLabel")}</label>
            <div className="field__with-button">
              <input
                id={id.sig}
                type="text"
                inputMode="url"
                autoComplete="off"
                spellCheck={false}
                placeholder="https://signal.example.com"
                value={form.signalingUrl}
                aria-invalid={errors.signaling ? true : undefined}
                aria-describedby={`${id.sigHint} ${id.sigErr}`}
                onChange={(e) => set("signalingUrl", e.target.value)}
                onBlur={blur("signaling")}
              />
              <button type="button" className="btn btn--sm btn--ghost" onClick={() => void test()} disabled={probing}>
                {probing ? t("netBtnTesting") : t("netBtnTest")}
              </button>
            </div>
            <p className="field-hint" id={id.sigHint}>
              {t("netSigUrlHintPrefix")}
              <span className="mono">https://</span>
              {t("netSigUrlHintOr")}
              <span className="mono">wss://</span>
              {t("netSigUrlHintSuffix")}
            </p>
            <p className="field-error" id={id.sigErr} hidden={!errors.signaling}>
              {errors.signaling}
            </p>
            {probe && (
              <p className={`form-status${probe.warn ? " is-warn" : ""}`} role="status" data-testid="probe-status">
                {probe.text}
              </p>
            )}
          </div>

          <div className="callout">
            <Icon name="lock" />
            <div>
              <strong>{t("netCalloutTitle")}</strong>
              <p>{t("netCalloutBody")}</p>
            </div>
          </div>

          <div className="form-actions">
            <button type="submit" className="btn btn--primary">
              {t("netBtnSave")}
            </button>
            <button type="button" className="btn btn--ghost" onClick={reset}>
              {t("netBtnReset")}
            </button>
          </div>
          {paired && <p className="form-help">{t("netPairedServerHint")}</p>}
          <p className={`form-status${status?.warn ? " is-warn" : ""}`} role="status" aria-live="polite" data-testid="form-status">
            {status?.text}
          </p>
        </form>

        <aside className="net-side">
          <section className="sheet">
            <header className="sheet__head">
              <h3>{t("netPathsTitle")}</h3>
            </header>
            <ol className="path-list">
              <li>
                <span className="path-key">{t("pathP2p")}</span>
                <span>{t("netPathLocalDesc")}</span>
                <span className="mono">{t("netPathLocalQuota")}</span>
              </li>
              <li>
                <span className="path-key">{t("pathStun")}</span>
                <span>{t("netPathStunDesc")}</span>
                <span className="mono">{t("netPathLocalQuota")}</span>
              </li>
              <li>
                <span className="path-key">{t("pathTurn")}</span>
                <span>{t("netPathTurnDesc")}</span>
                <span className="mono">{t("netPathTurnQuota")}</span>
              </li>
              <li>
                <span className="path-key">{t("pathCustom")}</span>
                <span>{t("netPathCustomDesc")}</span>
                <span className="mono">{t("netPathCustomQuota")}</span>
              </li>
            </ol>
            <p className="note">{t("netPathsNote")}</p>
          </section>

          <section className="sheet">
            <header className="sheet__head">
              <h3>{t("netLimitsTitle")}</h3>
            </header>
            <dl className="facts facts--compact">
              <div>
                <dt>{t("netLimitViewerTerm")}</dt>
                <dd>
                  <strong>{t("netLimitViewerVal")}</strong>
                  <span>{t("netLimitViewerSub")}</span>
                </dd>
              </div>
              <div>
                <dt>{t("netLimitMediaTerm")}</dt>
                <dd>
                  <strong>{t("netLimitMediaVal")}</strong>
                  <span>{t("netLimitMediaSub")}</span>
                </dd>
              </div>
              <div>
                <dt>{t("netLimitRecordingTerm")}</dt>
                <dd>
                  <strong>{t("netLimitRecordingVal")}</strong>
                  <span>{t("netLimitRecordingSub")}</span>
                </dd>
              </div>
            </dl>
          </section>

          <section className="sheet sheet--quiet">
            <header className="sheet__head">
              <h3>{t("netNotSentTitle")}</h3>
            </header>
            <p className="note">{t("netNotSentNote")}</p>
          </section>
        </aside>
      </div>
    </section>
  );
}
