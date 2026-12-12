import { useEffect, useRef } from "react";
import { useI18n } from "../lib/i18nContext";
import { Icon } from "./Icons";

interface Props {
  kicker: string;
  title: string;
  body: string;
  action: string;
  onConfirm: () => void;
  onClose: () => void;
}

/** Native <dialog>: the browser traps focus and Escape closes it. */
export function ConfirmDialog({ kicker, title, body, action, onConfirm, onClose }: Props) {
  const { t } = useI18n();
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    if (ref.current && !ref.current.open) ref.current.showModal();
  }, []);
  return (
    <dialog className="dialog dialog--confirm" ref={ref} aria-labelledby="confirm-title" onClose={onClose}>
      <div className="dialog__head">
        <div>
          <p className="kicker">{kicker}</p>
          <h2 id="confirm-title">{title}</h2>
        </div>
        <button type="button" className="icon-btn" aria-label={t("confirmCloseAria")} onClick={() => ref.current?.close()}>
          <Icon name="close" />
        </button>
      </div>
      <p className="confirm__body">{body}</p>
      <div className="confirm__actions">
        <button
          type="button"
          className="btn btn--danger"
          onClick={() => {
            onConfirm();
            ref.current?.close();
          }}
        >
          {action}
        </button>
        <button type="button" className="btn btn--ghost" onClick={() => ref.current?.close()}>
          {t("confirmCancel")}
        </button>
      </div>
      <p className="dialog__note">{t("confirmAuditNote")}</p>
    </dialog>
  );
}
