import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { ViewerPanel } from "../components/ViewerPanel";
import { Api } from "./api";
import { I18nProvider } from "./i18nContext";
import { SignalingClient, type SocketLike } from "./signaling";
import { DEFAULT_NETWORK, type KV } from "./storage";
import {
  computeRotatedVideoStyle,
  enterFullscreen,
  exitFullscreen,
  isFullscreenElement,
  isNativeFullscreenSupported,
  loadRotation,
  nextRotation,
  ROTATION_STORAGE_KEY,
  saveRotation,
  shouldExitFullscreenOnKey,
  type FullscreenDocument,
  type FullscreenTarget,
  type VideoRotation,
} from "./videoControls";
import { INITIAL, ViewerSession } from "./viewer";

function memoryKV(): KV & { data: Map<string, string> } {
  const data = new Map<string, string>();
  return {
    data,
    getItem: (k) => data.get(k) ?? null,
    setItem: (k, v) => void data.set(k, v),
    removeItem: (k) => void data.delete(k),
  };
}

class FakeSocket implements SocketLike {
  readyState = 0;
  sent: string[] = [];
  onopen: ((ev: Event) => void) | null = null;
  onmessage: ((ev: MessageEvent) => void) | null = null;
  onclose: ((ev: CloseEvent) => void) | null = null;
  send(d: string) {
    this.sent.push(d);
  }
  close() {
    this.readyState = 3;
  }
  open() {
    this.readyState = 1;
    this.onopen?.(new Event("open"));
  }
  receive(m: object) {
    this.onmessage?.({ data: JSON.stringify(m) } as MessageEvent);
  }
}

describe("video rotation and localStorage persistence", () => {
  it("cycles 0 -> 90 -> 180 -> 270 -> 0 and persists under nookwatch.rotation", () => {
    const kv = memoryKV();
    expect(loadRotation(kv)).toBe(0);

    let deg: VideoRotation = loadRotation(kv);
    const seq: VideoRotation[] = [];
    for (let i = 0; i < 4; i++) {
      deg = nextRotation(deg);
      saveRotation(kv, deg);
      seq.push(loadRotation(kv));
    }
    expect(seq).toEqual([90, 180, 270, 0]);
    expect(kv.data.get(ROTATION_STORAGE_KEY)).toBe("0");
  });

  it("rejects invalid stored rotation values safely", () => {
    const kv = memoryKV();
    for (const bad of ["", "45", "-90", "360", "abc", "90deg"]) {
      kv.setItem(ROTATION_STORAGE_KEY, bad);
      expect(loadRotation(kv)).toBe(0);
    }
    expect(loadRotation(null)).toBe(0);
  });

  it("computes exact swapped containment dimensions for 90 and 270 degrees", () => {
    expect(computeRotatedVideoStyle(0, { width: 640, height: 360 })).toEqual({});
    expect(computeRotatedVideoStyle(180, { width: 640, height: 360 })).toEqual({ transform: "rotate(180deg)" });
    expect(computeRotatedVideoStyle(90, { width: 640, height: 360 })).toEqual({
      top: "50%",
      left: "50%",
      right: "auto",
      bottom: "auto",
      width: "360px",
      height: "640px",
      transform: "translate(-50%, -50%) rotate(90deg)",
    });
    expect(computeRotatedVideoStyle(270, { width: 375, height: 740 })).toEqual({
      top: "50%",
      left: "50%",
      right: "auto",
      bottom: "auto",
      width: "740px",
      height: "375px",
      transform: "translate(-50%, -50%) rotate(270deg)",
    });
    expect(computeRotatedVideoStyle(90, { width: 0, height: 0 })).toEqual({ transform: "rotate(90deg)" });
  });
});

describe("fullscreen native API and CSS fallback", () => {
  it("uses native requestFullscreen when supported and exits cleanly", async () => {
    const req = vi.fn(async () => undefined);
    const exit = vi.fn(async () => undefined);
    const el: FullscreenTarget = { requestFullscreen: req };
    const doc: FullscreenDocument = {
      fullscreenEnabled: true,
      fullscreenElement: null,
      exitFullscreen: exit,
    };

    expect(isNativeFullscreenSupported(el, doc)).toBe(true);
    expect(await enterFullscreen(el, doc)).toBe("native");
    expect(req).toHaveBeenCalledTimes(1);

    doc.fullscreenElement = el as unknown as Element;
    expect(isFullscreenElement(el, doc)).toBe(true);
    expect(await exitFullscreen("native", doc)).toBe("none");
    expect(exit).toHaveBeenCalledTimes(1);
  });

  it("supports Safari webkitRequestFullscreen", async () => {
    const req = vi.fn(async () => undefined);
    const exit = vi.fn(async () => undefined);
    const el: FullscreenTarget = { webkitRequestFullscreen: req };
    const doc: FullscreenDocument = {
      webkitFullscreenEnabled: true,
      webkitFullscreenElement: el as unknown as Element,
      webkitExitFullscreen: exit,
    };

    expect(isNativeFullscreenSupported(el, doc)).toBe(true);
    expect(await enterFullscreen(el, doc)).toBe("native");
    expect(req).toHaveBeenCalledTimes(1);
    expect(await exitFullscreen("native", doc)).toBe("none");
    expect(exit).toHaveBeenCalledTimes(1);
  });

  it("falls back to CSS fullscreen when API is unavailable or rejected and handles Escape", async () => {
    const iosEl: FullscreenTarget = {};
    const iosDoc: FullscreenDocument = { fullscreenEnabled: false };
    expect(isNativeFullscreenSupported(iosEl, iosDoc)).toBe(false);
    expect(await enterFullscreen(iosEl, iosDoc)).toBe("css");

    const failingEl: FullscreenTarget = {
      requestFullscreen: async () => {
        throw new Error("denied");
      },
    };
    const doc: FullscreenDocument = { fullscreenEnabled: true };
    expect(await enterFullscreen(failingEl, doc)).toBe("css");

    expect(shouldExitFullscreenOnKey("css", "Escape")).toBe(true);
    expect(shouldExitFullscreenOnKey("css", "Enter")).toBe(false);
    expect(shouldExitFullscreenOnKey("native", "Escape")).toBe(false);
    expect(shouldExitFullscreenOnKey("none", "Escape")).toBe(false);
    expect(await exitFullscreen("css", iosDoc)).toBe("none");
  });
});

describe("ViewerSession switchCamera and live controls rendering", () => {
  it("sends camera_switch only while live", () => {
    let sock!: FakeSocket;
    const sig = new SignalingClient("wss://nook.example/api/v1/ws", "nw1.dev_a.s", () => {
      sock = new FakeSocket();
      return sock;
    });
    sig.connect();
    sock.open();
    sock.receive({ type: "auth_ok" });

    const fakeVideo = { muted: false, srcObject: null, play: () => Promise.resolve() } as unknown as HTMLVideoElement;
    const api = new Api("https://nook.example", "nw1.dev_a.s");
    const session = new ViewerSession(sig, api, () => DEFAULT_NETWORK, fakeVideo, () => undefined);

    expect(session.switchCamera()).toBe(false);
    expect(sock.sent.filter((s) => s.includes("camera_switch"))).toHaveLength(0);

    (session as unknown as { snap: { phase: string } }).snap = { ...INITIAL, phase: "live" };
    expect(session.switchCamera()).toBe(true);
    expect(JSON.parse(sock.sent[sock.sent.length - 1]!)).toEqual({ type: "camera_switch" });
    session.dispose();
    sig.close();
  });

  it("renders rotate, camera facing switch, and fullscreen controls in EN and ID", () => {
    const kv = memoryKV();
    saveRotation(kv, 90);
    const fakeClient = new SignalingClient("wss://nook.example/api/v1/ws", "nw1.dev.s");
    const fakeApi = new Api("https://nook.example", "nw1.dev.s");
    const session = { token: "nw1.dev.s", deviceId: "dev_v1", deviceName: "iPhone", roomId: "room_1", roomName: "Nursery", server: "https://nook.example" };
    const liveSnap = { ...INITIAL, phase: "live" as const, step: 2 as const };

    const htmlEn = renderToStaticMarkup(
      <I18nProvider initialLang="en" kv={null}>
        <ViewerPanel
          session={session}
          client={fakeClient}
          api={fakeApi}
          network={DEFAULT_NETWORK}
          link="online"
          room={{ camera_online: true, watching: 1, limit: 2, viewers_online: 1, you_watching: true, camera_facing: "back" }}
          onLeaveRevoked={() => undefined}
          onGoSettings={() => undefined}
          toast={() => undefined}
          kv={kv}
          initialSnap={liveSnap}
        />
      </I18nProvider>,
    );
    expect(htmlEn).toContain("Rotate 90°");
    expect(htmlEn).toContain("Camera: Back");
    expect(htmlEn).toContain("Fullscreen");
    expect(htmlEn).toContain('data-rotation="90"');

    const htmlId = renderToStaticMarkup(
      <I18nProvider initialLang="id" kv={null}>
        <ViewerPanel
          session={session}
          client={fakeClient}
          api={fakeApi}
          network={DEFAULT_NETWORK}
          link="online"
          room={{ camera_online: true, watching: 1, limit: 2, viewers_online: 1, you_watching: true, camera_facing: "front" }}
          onLeaveRevoked={() => undefined}
          onGoSettings={() => undefined}
          toast={() => undefined}
          kv={kv}
          initialSnap={liveSnap}
        />
      </I18nProvider>,
    );
    expect(htmlId).toContain("Putar 90°");
    expect(htmlId).toContain("Kamera: Depan");
    expect(htmlId).toContain("Layar penuh");
  });
});
