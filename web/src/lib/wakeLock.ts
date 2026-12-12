import { useEffect, useState } from "react";

export type WakeState = "idle" | "on" | "unsupported" | "denied";

/** Keeps the screen on while active, when the browser supports Wake Lock. */
export function useWakeLock(active: boolean): WakeState {
  const supported = typeof navigator !== "undefined" && "wakeLock" in navigator;
  const [state, setState] = useState<WakeState>(supported ? "idle" : "unsupported");

  useEffect(() => {
    if (!supported || !active) {
      setState(supported ? "idle" : "unsupported");
      return;
    }
    let sentinel: WakeLockSentinel | null = null;
    let cancelled = false;
    const acquire = async () => {
      try {
        const s = await navigator.wakeLock.request("screen");
        if (cancelled) {
          void s.release();
          return;
        }
        sentinel = s;
        setState("on");
      } catch {
        if (!cancelled) setState("denied");
      }
    };
    // The lock drops when the page is hidden; take it again on return.
    const onVisible = () => {
      if (document.visibilityState === "visible" && (!sentinel || sentinel.released)) void acquire();
    };
    void acquire();
    document.addEventListener("visibilitychange", onVisible);
    return () => {
      cancelled = true;
      document.removeEventListener("visibilitychange", onVisible);
      void sentinel?.release();
    };
  }, [active, supported]);

  return state;
}
