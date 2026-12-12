import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from "react";
import { applyDocumentLang, DEFAULT_LANG, loadLang, saveLang, translate, type Lang, type MessageKey } from "./i18n";
import type { KV } from "./storage";

interface I18nValue {
  lang: Lang;
  setLang: (next: Lang) => void;
  t: (key: MessageKey, vars?: Record<string, string | number>) => string;
}

const I18nContext = createContext<I18nValue>({
  lang: DEFAULT_LANG,
  setLang: () => undefined,
  t: (key, vars) => translate(DEFAULT_LANG, key, vars),
});

interface ProviderProps {
  children: ReactNode;
  kv?: KV | null;
  initialLang?: Lang;
}

function defaultKV(): KV | null {
  return typeof window !== "undefined" && window.localStorage ? window.localStorage : null;
}

export function I18nProvider({ children, kv, initialLang }: ProviderProps) {
  const storage = kv === undefined ? defaultKV() : kv;
  const [lang, setLangState] = useState<Lang>(() => initialLang ?? loadLang(storage));

  useEffect(() => {
    applyDocumentLang(lang);
  }, [lang]);

  const setLang = useCallback(
    (next: Lang) => {
      setLangState(next);
      saveLang(storage, next);
      applyDocumentLang(next);
    },
    [storage],
  );

  const value = useMemo<I18nValue>(
    () => ({
      lang,
      setLang,
      t: (key, vars) => translate(lang, key, vars),
    }),
    [lang, setLang],
  );

  return <I18nContext.Provider value={value}>{children}</I18nContext.Provider>;
}

export function useI18n(): I18nValue {
  return useContext(I18nContext);
}
