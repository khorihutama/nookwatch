import { useEffect, useId, useState, type FormEvent } from "react";
import { Api, describeError } from "../lib/api";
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

function defaultName(): string {
  const ua = navigator.userAgent;
  const device = /iPhone/.test(ua) ? "iPhone" : /iPad/.test(ua) ? "iPad" : /Android/.test(ua) ? "Android" : /Mac/.test(ua) ? "Mac" : /Windows/.test(ua) ? "PC" : "Perangkat";
  const browser = /Edg\//.test(ua) ? "Edge" : /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome" : /Safari\//.test(ua) ? "Safari" : "Browser";
  return `${device} · ${browser}`;
}

export function PairPanel({ server, onPaired }: Props) {
  const ids = { pair: useId(), pairHint: useId(), pairErr: useId(), name: useId(), nameHint: useId(), nameErr: useId() };
  const [input, setInput] = useState("");
  const [name, setName] = useState(defaultName);
  const [inputError, setInputError] = useState<string | null>(null);
  const [nameError, setNameError] = useState<string | null>(null);
  const [formError, setFormError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [scanning, setScanning] = useState(false);
  const [fromLink, setFromLink] = useState(false);

  useEffect(() => {
    const h = parsePairHash(window.location.hash);
    if (!h) return;
    setInput(h.uri);
    setFromLink(true);
    window.history.replaceState(null, "", window.location.pathname + window.location.search);
  }, []);

  const parsed = input.trim() ? parsePairInput(input) : null;
  const qrServer = parsed?.ok && parsed.value.kind === "qr" ? parsed.value.server : null;
  const target = qrServer ?? server;

  async function submit(e: FormEvent) {
    e.preventDefault();
    setFormError(null);
    const p = parsePairInput(input);
    const n = checkDeviceName(name);
    setInputError(p.ok ? null : p.message);
    setNameError(n.ok ? null : n.message);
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
      setFormError(describeError(err));
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="panel" aria-labelledby="pair-title">
      <div className="panel__head">
        <p className="kicker">Pairing perangkat</p>
        <h2 id="pair-title">Pasangkan viewer ini</h2>
        <p className="lede">Buka QR pairing di HP kamera, lalu pindai atau tempel isinya di sini. Kode berlaku sekali pakai dan cepat kedaluwarsa.</p>
      </div>

      <div className="net-layout">
        <form className="sheet net-form" onSubmit={submit} noValidate aria-busy={busy}>
          <header className="sheet__head">
            <h3>Kode dari HP kamera</h3>
            <span className="tag">Sekali pakai</span>
          </header>

          <div className="field">
            <label htmlFor={ids.pair}>Isi QR atau kode 6 digit</label>
            <div className="field__with-button">
              <input
                id={ids.pair}
                name="pairInput"
                type="text"
                autoComplete="off"
                spellCheck={false}
                inputMode="text"
                placeholder="482 913 atau nookwatch://pair?..."
                value={input}
                aria-invalid={inputError ? true : undefined}
                aria-describedby={`${ids.pairHint} ${ids.pairErr}`}
                onChange={(e) => setInput(e.target.value)}
                onBlur={() => input.trim() && setInputError(parsed && !parsed.ok ? parsed.message : null)}
              />
              {scanSupported() && (
                <button type="button" className="btn btn--sm btn--ghost" onClick={() => setScanning(true)}>
                  <Icon name="scan" />
                  <span>Pindai QR</span>
                </button>
              )}
            </div>
            <p className="field-hint" id={ids.pairHint}>
              {scanSupported()
                ? "Pindai QR dengan kamera perangkat ini, atau ketik kode cadangan."
                : typeof window !== "undefined" && !window.isSecureContext ? "Di alamat HTTP lokal, pindai QR memakai kamera bawaan HP atau ketik kode cadangan 6 digit." : "Browser ini belum bisa memindai QR. Ketik kode cadangan 6 digit atau tempel isi QR."}
            </p>
            <p className="field-error" id={ids.pairErr} hidden={!inputError}>
              {inputError}
            </p>
          </div>

          <div className="field">
            <label htmlFor={ids.name}>Nama perangkat viewer</label>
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
              onBlur={() => {
                const n = checkDeviceName(name);
                setNameError(n.ok ? null : n.message);
              }}
            />
            <p className="field-hint" id={ids.nameHint}>
              Nama ini muncul di daftar sesi dan audit.
            </p>
            <p className="field-error" id={ids.nameErr} hidden={!nameError}>
              {nameError}
            </p>
          </div>

          <p className="form-help mono" data-testid="pair-server">
            Server: {target ? new URL(target).host : location.host}
            {qrServer && qrServer !== server ? " · dari QR" : ""}
          </p>

          <div className="form-actions">
            <button type="submit" className="btn btn--primary" disabled={busy}>
              {busy ? "Memasangkan…" : "Pasangkan perangkat"}
            </button>
          </div>
          <p className={formError ? "form-status is-warn" : "form-status"} role="status" aria-live="polite">
            {formError ?? (fromLink ? "Kode QR dari tautan sudah terisi. Ketuk Pasangkan perangkat." : "")}
          </p>
        </form>

        <aside className="net-side">
          <section className="sheet sheet--quiet">
            <header className="sheet__head">
              <h3>Yang terjadi saat pairing</h3>
            </header>
            <ul className="checklist">
              <li>
                <Icon name="check" />
                <span>Server memberi perangkat ini token acak yang hanya berlaku di ruang kamera ini.</span>
              </li>
              <li>
                <Icon name="check" />
                <span>Kode dan QR langsung hangus setelah dipakai atau setelah waktunya habis.</span>
              </li>
              <li>
                <Icon name="check" />
                <span>Kamera tetap mati sampai kamu menekan Mulai Pantau.</span>
              </li>
            </ul>
            <p className="note">Token disimpan di browser ini. Pengaturan TURN pribadimu tidak ikut dikirim.</p>
          </section>
        </aside>
      </div>

      {scanning && (
        <ScanDialog
          onClose={() => setScanning(false)}
          onResult={(text) => {
            setScanning(false);
            setInput(text);
            const p = parsePairInput(text);
            setInputError(p.ok ? null : p.message);
          }}
        />
      )}
    </section>
  );
}
