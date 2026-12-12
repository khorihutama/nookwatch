import { useId, useState, type FormEvent } from "react";
import { Api, describeError } from "../lib/api";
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

export function NetworkPanel({ network, paired, onSave, onReset }: Props) {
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
  const [errors, setErrors] = useState<Errors>({});
  const [showCred, setShowCred] = useState(false);
  const [status, setStatus] = useState<{ text: string; warn: boolean } | null>(null);
  const [probe, setProbe] = useState<{ text: string; warn: boolean } | null>(null);
  const [probing, setProbing] = useState(false);

  const set = <K extends keyof NetworkSettings>(k: K, v: NetworkSettings[K]) => setForm((f) => ({ ...f, [k]: v }));

  function validate(f: NetworkSettings): Errors {
    const e: Errors = checkTurnForm({ enabled: f.customTurn, urls: f.turnUrls, username: f.turnUsername, credential: f.turnCredential });
    if (f.signalingUrl.trim() !== "") {
      const c = checkSignalingUrl(f.signalingUrl);
      if (!c.ok) e.signaling = c.message;
    }
    return e;
  }

  // Validate one field on blur, keeping the other messages as they are.
  const blur = (k: keyof Errors) => () => setErrors((prev) => ({ ...prev, [k]: validate(form)[k] }));

  function submit(e: FormEvent) {
    e.preventDefault();
    const errs = validate(form);
    setErrors(errs);
    if (Object.values(errs).some(Boolean)) {
      setStatus({ text: "Periksa kolom yang ditandai sebelum menyimpan.", warn: true });
      return;
    }
    const sig = form.signalingUrl.trim() ? checkSignalingUrl(form.signalingUrl) : null;
    const clean: NetworkSettings = {
      ...form,
      turnUrls: form.customTurn ? form.turnUrls.trim() : "",
      turnUsername: form.customTurn ? form.turnUsername.trim() : "",
      turnCredential: form.customTurn ? form.turnCredential : "",
      signalingUrl: sig && sig.ok ? sig.origin : "",
    };
    setForm(clean);
    const note = onSave(clean);
    setStatus({ text: note ?? "Tersimpan di perangkat ini.", warn: !!note });
  }

  function reset() {
    onReset();
    setForm({ ...DEFAULT_NETWORK });
    setErrors({});
    setShowCred(false);
    setProbe(null);
    setStatus({ text: "Pengaturan dikembalikan ke default. Data lokal dihapus.", warn: false });
  }

  async function test() {
    let origin = "";
    if (form.signalingUrl.trim()) {
      const c = checkSignalingUrl(form.signalingUrl);
      if (!c.ok) {
        setErrors((prev) => ({ ...prev, signaling: c.message }));
        return;
      }
      origin = c.origin;
    }
    setProbing(true);
    setProbe(null);
    try {
      const h = await new Api(origin, null).health();
      setProbe(h.status === "ok" ? { text: `Server menjawab (${origin ? new URL(origin).host : location.host}).`, warn: false } : { text: "Server menjawab tanpa status ok.", warn: true });
    } catch (err) {
      setProbe({ text: describeError(err), warn: true });
    } finally {
      setProbing(false);
    }
  }

  const turnOff = !form.customTurn;

  return (
    <section className="panel" aria-labelledby="net-title">
      <div className="panel__head">
        <p className="kicker">Jaringan dan relay</p>
        <h2 id="net-title">Koneksi</h2>
        <p className="lede">Di Wi-Fi yang sama, video tetap langsung antar perangkat. Relay hanya dipakai saat jaringan memisahkan kalian.</p>
      </div>

      <div className="net-layout">
        <form className="sheet net-form" onSubmit={submit} noValidate>
          <header className="sheet__head">
            <h3>Pengaturan koneksi</h3>
            <span className="tag" data-testid="saved-tag">
              {isCustomised(network) ? "Kustom" : "Default"}
            </span>
          </header>

          <div className="switch-row">
            <div>
              <label className="switch-label" htmlFor={id.sw}>
                Gunakan Custom TURN sendiri
              </label>
              <p className="field-hint">Untuk pengguna yang ingin memakai server TURN sendiri. Kredensial tetap di perangkat ini.</p>
            </div>
            <input className="switch" type="checkbox" id={id.sw} checked={form.customTurn} onChange={(e) => set("customTurn", e.target.checked)} />
          </div>

          <div className={turnOff ? "turn-fields is-disabled" : "turn-fields"}>
            <div className="field">
              <label htmlFor={id.urls}>URL server TURN/STUN</label>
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
                Terima <span className="mono">stun:</span>, <span className="mono">stuns:</span>, <span className="mono">turn:</span>, <span className="mono">turns:</span>. Pisahkan beberapa URL dengan koma.
              </p>
              <p className="field-error" id={id.urlsErr} hidden={!errors.urls}>
                {errors.urls}
              </p>
            </div>

            <div className="field">
              <label htmlFor={id.user}>Username</label>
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
                Diperlukan untuk <span className="mono">turn:</span> dan <span className="mono">turns:</span>.
              </p>
              <p className="field-error" id={id.userErr} hidden={!errors.username}>
                {errors.username}
              </p>
            </div>

            <div className="field">
              <label htmlFor={id.cred}>Credential</label>
              <div className="field__with-button">
                <input
                  id={id.cred}
                  type={showCred ? "text" : "password"}
                  autoComplete="new-password"
                  spellCheck={false}
                  placeholder="Kredensial TURN"
                  disabled={turnOff}
                  value={form.turnCredential}
                  aria-invalid={errors.credential ? true : undefined}
                  aria-describedby={`${id.credHint} ${id.credErr}`}
                  onChange={(e) => set("turnCredential", e.target.value)}
                  onBlur={blur("credential")}
                />
                <button type="button" className="btn btn--sm btn--ghost" aria-pressed={showCred} disabled={turnOff} onClick={() => setShowCred((v) => !v)}>
                  {showCred ? "Sembunyikan" : "Lihat"}
                </button>
              </div>
              <p className="field-hint" id={id.credHint}>
                Hanya dipakai browser ini untuk membuat alokasi TURN. Tidak dikirim ke server Nookwatch dan tidak masuk log.
              </p>
              <p className="field-error" id={id.credErr} hidden={!errors.credential}>
                {errors.credential}
              </p>
            </div>
          </div>

          <div className="field">
            <label htmlFor={id.sig}>URL server signaling (opsional)</label>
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
                {probing ? "Menguji…" : "Uji koneksi"}
              </button>
            </div>
            <p className="field-hint" id={id.sigHint}>
              Harus <span className="mono">https://</span> atau <span className="mono">wss://</span>. Kosongkan untuk memakai server yang melayani halaman ini.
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
              <strong>Disimpan lokal di perangkat ini saja, tidak pernah dikirim ke server.</strong>
              <p>Kredensial dipakai browser untuk membuat koneksi TURN dan bisa dihapus kapan saja dengan Reset.</p>
            </div>
          </div>

          <div className="form-actions">
            <button type="submit" className="btn btn--primary">
              Simpan pengaturan
            </button>
            <button type="button" className="btn btn--ghost" onClick={reset}>
              Reset ke default
            </button>
          </div>
          {paired && <p className="form-help">Mengganti server signaling memutus pairing perangkat ini; pasangkan ulang setelahnya.</p>}
          <p className={`form-status${status?.warn ? " is-warn" : ""}`} role="status" aria-live="polite" data-testid="form-status">
            {status?.text}
          </p>
        </form>

        <aside className="net-side">
          <section className="sheet">
            <header className="sheet__head">
              <h3>Jalur yang dipakai</h3>
            </header>
            <ol className="path-list">
              <li>
                <span className="path-key">P2P lokal</span>
                <span>Wi-Fi yang sama</span>
                <span className="mono">0 GB relay</span>
              </li>
              <li>
                <span className="path-key">STUN</span>
                <span>NAT berbeda, masih langsung</span>
                <span className="mono">0 GB relay</span>
              </li>
              <li>
                <span className="path-key">TURN default</span>
                <span>Relay dari server Nookwatch</span>
                <span className="mono">kuota relay</span>
              </li>
              <li>
                <span className="path-key">Custom TURN</span>
                <span>Server pilihanmu</span>
                <span className="mono">di luar kuota</span>
              </li>
            </ol>
            <p className="note">Jalur dipilih otomatis oleh ICE dan dibaca dari statistik WebRTC. Mode STUN saja tidak menjamin koneksi di jaringan yang ketat.</p>
          </section>

          <section className="sheet">
            <header className="sheet__head">
              <h3>Batas MVP</h3>
            </header>
            <dl className="facts facts--compact">
              <div>
                <dt>Viewer</dt>
                <dd>
                  <strong>Maksimal 2</strong>
                  <span>Serentak</span>
                </dd>
              </div>
              <div>
                <dt>Media</dt>
                <dd>
                  <strong>DTLS-SRTP</strong>
                  <span>Wajib untuk semua jalur</span>
                </dd>
              </div>
              <div>
                <dt>Rekaman</dt>
                <dd>
                  <strong>Tidak ada</strong>
                  <span>Tidak disimpan di server</span>
                </dd>
              </div>
            </dl>
          </section>

          <section className="sheet sheet--quiet">
            <header className="sheet__head">
              <h3>Yang tidak dikirim</h3>
            </header>
            <p className="note">Isi video dan audio tetap di jalur DTLS-SRTP. Server signaling hanya melihat metadata sesi, bukan frame, suara, atau kredensial TURN milikmu.</p>
          </section>
        </aside>
      </div>
    </section>
  );
}
