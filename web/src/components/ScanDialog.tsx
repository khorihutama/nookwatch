import { useEffect, useRef, useState } from "react";
import { useI18n } from "../lib/i18nContext";
import { Icon } from "./Icons";

// BarcodeDetector is not in the TypeScript DOM library yet.
interface DetectedBarcode {
  rawValue: string;
}
interface BarcodeDetectorLike {
  detect(source: HTMLVideoElement): Promise<DetectedBarcode[]>;
}
type BarcodeDetectorCtor = new (opts: { formats: string[] }) => BarcodeDetectorLike;

const detectorCtor = (): BarcodeDetectorCtor | undefined =>
  (globalThis as unknown as { BarcodeDetector?: BarcodeDetectorCtor }).BarcodeDetector;

/** QR scanning needs BarcodeDetector and a camera (Chrome on Android, for example). */
export const scanSupported = (): boolean =>
  typeof navigator !== "undefined" && !!detectorCtor() && !!navigator.mediaDevices?.getUserMedia;

export function ScanDialog({ onResult, onClose }: { onResult: (text: string) => void; onClose: () => void }) {
  const { t } = useI18n();
  const dialog = useRef<HTMLDialogElement>(null);
  const video = useRef<HTMLVideoElement>(null);
  const [denied, setDenied] = useState(false);
  const result = useRef(onResult);
  result.current = onResult;

  useEffect(() => {
    if (dialog.current && !dialog.current.open) dialog.current.showModal();
    let stream: MediaStream | null = null;
    let timer: ReturnType<typeof setInterval> | undefined;
    let done = false;
    const Ctor = detectorCtor();
    (async () => {
      try {
        stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: "environment" }, audio: false });
      } catch {
        setDenied(true);
        return;
      }
      if (done || !video.current || !Ctor) return;
      video.current.srcObject = stream;
      await video.current.play().catch(() => undefined);
      const detector = new Ctor({ formats: ["qr_code"] });
      timer = setInterval(async () => {
        if (!video.current) return;
        const codes = await detector.detect(video.current).catch(() => []);
        const hit = codes.find((c) => c.rawValue.startsWith("nookwatch://pair?"));
        if (hit && !done) {
          done = true;
          result.current(hit.rawValue);
        }
      }, 300);
    })();
    return () => {
      done = true;
      clearInterval(timer);
      stream?.getTracks().forEach((tr) => tr.stop());
    };
  }, []);

  return (
    <dialog className="dialog" ref={dialog} aria-labelledby="scan-title" onClose={onClose}>
      <div className="dialog__head">
        <div>
          <p className="kicker">{t("pairKicker")}</p>
          <h2 id="scan-title">{t("scanTitle")}</h2>
        </div>
        <button type="button" className="icon-btn" aria-label={t("scanCloseAria")} onClick={() => dialog.current?.close()}>
          <Icon name="close" />
        </button>
      </div>
      <div className="scan">
        <video ref={video} className="scan__video" playsInline muted />
      </div>
      {denied ? <p className="form-status is-warn">{t("scanCameraDenied")}</p> : <p className="dialog__note">{t("scanPrivacyNote")}</p>}
    </dialog>
  );
}
