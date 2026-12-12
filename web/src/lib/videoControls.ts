import type { CSSProperties } from "react";
import type { KV } from "./storage";

export type VideoRotation = 0 | 90 | 180 | 270;
export type FullscreenMode = "none" | "native" | "css";

export const ROTATION_STORAGE_KEY = "nookwatch.rotation";
export const CAMERA_SWITCH_COOLDOWN_MS = 1200;

export function parseRotation(raw: string | null | undefined): VideoRotation {
  switch (raw) {
    case "90":
      return 90;
    case "180":
      return 180;
    case "270":
      return 270;
    default:
      return 0;
  }
}

export function loadRotation(kv: KV | null): VideoRotation {
  if (!kv) return 0;
  try {
    return parseRotation(kv.getItem(ROTATION_STORAGE_KEY));
  } catch {
    return 0;
  }
}

export function saveRotation(kv: KV | null, deg: VideoRotation): void {
  if (!kv) return;
  try {
    kv.setItem(ROTATION_STORAGE_KEY, String(deg));
  } catch {
    // Ignore storage quota or private-mode errors.
  }
}

export function nextRotation(deg: VideoRotation): VideoRotation {
  return ((deg + 90) % 360) as VideoRotation;
}

/**
 * Computes exact inline styles for a rotated <video> inside its stage box.
 * For 90 and 270 degrees, swapping the element box to (stageHeight x stageWidth)
 * centered at 50%/50% lets native object-fit:contain fill the stage without
 * clipping or overflowing for any video or viewport aspect ratio.
 */
export function computeRotatedVideoStyle(
  rotation: VideoRotation,
  stage: { width: number; height: number },
): CSSProperties {
  if (rotation === 0) return {};
  if (rotation === 180) {
    return { transform: "rotate(180deg)" };
  }
  if (stage.width > 0 && stage.height > 0) {
    return {
      top: "50%",
      left: "50%",
      right: "auto",
      bottom: "auto",
      width: `${stage.height}px`,
      height: `${stage.width}px`,
      transform: `translate(-50%, -50%) rotate(${rotation}deg)`,
    };
  }
  return { transform: `rotate(${rotation}deg)` };
}

export interface FullscreenTarget {
  requestFullscreen?: () => Promise<void> | void;
  webkitRequestFullscreen?: () => Promise<void> | void;
}

export interface FullscreenDocument {
  fullscreenEnabled?: boolean;
  webkitFullscreenEnabled?: boolean;
  fullscreenElement?: Element | null;
  webkitFullscreenElement?: Element | null;
  exitFullscreen?: () => Promise<void> | void;
  webkitExitFullscreen?: () => Promise<void> | void;
}

export function isNativeFullscreenSupported(
  el: FullscreenTarget | null,
  doc: FullscreenDocument | null,
): boolean {
  if (!el || !doc) return false;
  if (typeof el.requestFullscreen === "function" && doc.fullscreenEnabled !== false) return true;
  if (typeof el.webkitRequestFullscreen === "function" && doc.webkitFullscreenEnabled !== false) return true;
  return false;
}

export function isFullscreenElement(
  el: Element | FullscreenTarget | null,
  doc: FullscreenDocument | null,
): boolean {
  if (!el || !doc) return false;
  return doc.fullscreenElement === el || doc.webkitFullscreenElement === el;
}

/**
 * Enters native Fullscreen API when available and accepted, otherwise falls
 * back to CSS viewport fullscreen (used on iOS Safari and unsupported browsers).
 */
export async function enterFullscreen(
  el: FullscreenTarget | null,
  doc: FullscreenDocument | null,
): Promise<FullscreenMode> {
  if (isNativeFullscreenSupported(el, doc) && el) {
    try {
      if (typeof el.requestFullscreen === "function") {
        await el.requestFullscreen();
        return "native";
      }
      if (typeof el.webkitRequestFullscreen === "function") {
        await el.webkitRequestFullscreen();
        return "native";
      }
    } catch {
      return "css";
    }
  }
  return "css";
}

export async function exitFullscreen(
  mode: FullscreenMode,
  doc: FullscreenDocument | null,
): Promise<FullscreenMode> {
  if (mode === "native" && doc) {
    try {
      if (doc.fullscreenElement && typeof doc.exitFullscreen === "function") {
        await doc.exitFullscreen();
      } else if (doc.webkitFullscreenElement && typeof doc.webkitExitFullscreen === "function") {
        await doc.webkitExitFullscreen();
      }
    } catch {
      // Ignore exit errors if already exited.
    }
  }
  return "none";
}

export function shouldExitFullscreenOnKey(mode: FullscreenMode, key: string): boolean {
  return mode === "css" && key === "Escape";
}
