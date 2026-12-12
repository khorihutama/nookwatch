// One watch session on the viewer: asks the camera to start, answers its
// WebRTC offer, trickles ICE and reports the real media path from stats.
// The camera is always the offerer; the viewer only receives.

import type { Api } from "./api";
import { describeError } from "./api";
import { DEFAULT_LANG, translate, type Lang, type MessageKey } from "./i18n";
import { buildIce } from "./ice";
import { pathFromStats, type PathKind } from "./icePath";
import type { ServerMessage, SignalingClient } from "./signaling";
import type { NetworkSettings } from "./storage";

export type ViewerPhase = "standby" | "connecting" | "live" | "disconnected" | "revoked" | "busy" | "offline";

export type ViewerNotice =
  | { kind: "key"; key: MessageKey }
  | { kind: "api"; error: unknown }
  | { kind: "text"; text: string };

export function describeNotice(notice: ViewerNotice | null, lang: Lang = DEFAULT_LANG): string | null {
  if (!notice) return null;
  if (notice.kind === "key") return translate(lang, notice.key);
  if (notice.kind === "api") return describeError(notice.error, lang);
  return notice.text;
}

export interface ViewerSnapshot {
  phase: ViewerPhase;
  /** Connecting progress: 0 signaling, 1 media path, 2 camera and audio. */
  step: 0 | 1 | 2;
  path: PathKind | null;
  spec: string | null;
  muted: boolean;
  audioBlocked: boolean;
  notice: ViewerNotice | null;
  message: string | null;
  revokedBy: string | null;
}

export const INITIAL: ViewerSnapshot = {
  phase: "standby",
  step: 0,
  path: null,
  spec: null,
  muted: false,
  audioBlocked: false,
  notice: null,
  message: null,
  revokedBy: null,
};

const OFFER_TIMEOUT_MS = 20000;

export class ViewerSession {
  private snap: ViewerSnapshot = { ...INITIAL };
  private pc: RTCPeerConnection | null = null;
  private pending: RTCIceCandidateInit[] = [];
  private customHosts: string[] = [];
  private offerTimer: ReturnType<typeof setTimeout> | undefined;
  private statsTimer: ReturnType<typeof setInterval> | undefined;
  private unsub: Array<() => void> = [];
  private run = 0;

  constructor(
    private readonly sig: SignalingClient,
    private readonly api: Api,
    private readonly network: () => NetworkSettings,
    private readonly video: HTMLVideoElement,
    private readonly emit: (s: ViewerSnapshot) => void,
  ) {
    this.unsub.push(sig.onMessage((m) => this.onMessage(m)));
    this.unsub.push(
      sig.onStatus((s) => {
        if (s === "revoked") this.toRevoked(this.snap.revokedBy);
        else if (s === "offline" && (this.snap.phase === "live" || this.snap.phase === "connecting")) {
          this.fail("disconnected", { kind: "key", key: "viewerErrSigLost" });
        }
      }),
    );
  }

  private set(p: Partial<ViewerSnapshot>) {
    this.snap = { ...this.snap, ...p };
    this.emit(this.snap);
  }

  get snapshot(): ViewerSnapshot {
    return this.snap;
  }

  /** Must run inside the click handler of "Start Watching" (user gesture). */
  async start(): Promise<void> {
    if (this.snap.phase === "connecting" || this.snap.phase === "live" || this.snap.phase === "revoked") return;
    const run = ++this.run;
    // Unlock audio playback while we still hold the user gesture.
    this.video.muted = this.snap.muted;
    this.video.play().catch(() => undefined);

    this.set({ phase: "connecting", step: 0, path: null, spec: null, notice: null, message: null, audioBlocked: false });
    if (this.sig.status !== "online") {
      this.fail("disconnected", { kind: "key", key: "viewerErrSigOffline" });
      return;
    }
    let ice;
    try {
      ice = await this.api.iceConfig();
    } catch (e) {
      if (run === this.run) this.fail("disconnected", { kind: "api", error: e });
      return;
    }
    if (run !== this.run) return;
    const plan = buildIce(ice.ice_servers, this.network());
    this.customHosts = plan.customHosts;
    const pc = new RTCPeerConnection(plan.config);
    this.pc = pc;
    this.pending = [];
    pc.ontrack = (e) => {
      const stream = e.streams[0] ?? new MediaStream([e.track]);
      if (this.video.srcObject !== stream) this.video.srcObject = stream;
      this.play();
    };
    pc.onicecandidate = (e) => {
      this.sig.send({ type: "ice_candidate", candidate: e.candidate ? e.candidate.toJSON() : { candidate: "" } });
    };
    pc.onconnectionstatechange = () => {
      if (this.pc !== pc) return;
      if (pc.connectionState === "connected") {
        clearTimeout(this.offerTimer);
        this.set({ phase: "live", step: 2 });
        void this.sample();
        clearInterval(this.statsTimer);
        this.statsTimer = setInterval(() => void this.sample(), 2000);
      } else if (pc.connectionState === "failed") {
        this.fail("disconnected", { kind: "key", key: "viewerErrMediaFailed" });
      }
    };
    this.set({ step: 1 });
    this.offerTimer = setTimeout(() => {
      if (this.snap.phase === "connecting") this.fail("disconnected", { kind: "key", key: "viewerErrCamTimeout" });
    }, OFFER_TIMEOUT_MS);
    if (!this.sig.send({ type: "watch_start" })) this.fail("disconnected", { kind: "key", key: "viewerErrSigDroppedStart" });
  }

  /** Ends the session and tells the server so the camera can stop. */
  stop() {
    this.sig.send({ type: "watch_stop" });
    this.teardown();
    this.set({ ...INITIAL, muted: this.snap.muted });
  }

  /** Leaves an error or revoked screen and returns to standby. */
  reset() {
    this.teardown();
    this.set({ ...INITIAL, muted: this.snap.muted });
  }

  setMuted(muted: boolean) {
    this.video.muted = muted;
    if (!muted) this.play();
    this.set({ muted, audioBlocked: muted ? false : this.snap.audioBlocked });
  }

  /** Asks the active camera unit to flip between back and front lenses. */
  switchCamera(): boolean {
    if (this.snap.phase !== "live") return false;
    return this.sig.send({ type: "camera_switch" });
  }

  dispose() {
    this.teardown();
    this.unsub.forEach((u) => u());
  }

  private play() {
    this.video.play().then(
      () => this.set({ audioBlocked: false }),
      (err: unknown) => {
        // Autoplay with sound refused (iOS without a fresh gesture): play muted.
        if (err instanceof DOMException && err.name === "NotAllowedError" && !this.video.muted) {
          this.video.muted = true;
          this.video.play().catch(() => undefined);
          this.set({ audioBlocked: true, muted: true });
        }
      },
    );
  }

  private teardown() {
    this.run++;
    clearTimeout(this.offerTimer);
    clearInterval(this.statsTimer);
    const pc = this.pc;
    this.pc = null;
    pc?.close();
    this.pending = [];
    this.video.srcObject = null;
  }

  private fail(phase: ViewerPhase, notice: ViewerNotice) {
    this.teardown();
    this.set({ phase, notice, message: describeNotice(notice, DEFAULT_LANG), path: null, spec: null });
  }

  private toRevoked(by: string | null) {
    this.teardown();
    this.set({ ...INITIAL, phase: "revoked", revokedBy: by, muted: this.snap.muted });
  }

  private async onMessage(m: ServerMessage) {
    const pc = this.pc;
    switch (m.type) {
      case "session_revoked":
        this.toRevoked(m.by ?? null);
        return;
      case "camera_offline":
        if (this.snap.phase === "live" || this.snap.phase === "connecting") {
          this.fail("offline", { kind: "key", key: "viewerErrCamDisconnected" });
        }
        return;
      case "error":
        if (m.request_type !== "watch_start" && m.code !== "session_revoked") return;
        if (m.code === "viewer_limit_reached") this.fail("busy", { kind: "key", key: "viewerErrLimitReached" });
        else if (m.code === "camera_offline") this.fail("offline", { kind: "key", key: "viewerErrCamOffline" });
        else if (m.code === "session_revoked") this.toRevoked(null);
        else this.fail("disconnected", m.message ? { kind: "text", text: m.message } : { kind: "key", key: "viewerErrServerRejected" });
        return;
      case "offer":
        if (!pc || !m.sdp) return;
        try {
          await pc.setRemoteDescription({ type: "offer", sdp: m.sdp });
          for (const c of this.pending.splice(0)) await pc.addIceCandidate(c);
          const answer = await pc.createAnswer();
          await pc.setLocalDescription(answer);
          this.sig.send({ type: "answer", sdp: answer.sdp ?? "" });
          if (this.pc === pc) this.set({ step: 2 });
        } catch {
          if (this.pc === pc) this.fail("disconnected", { kind: "key", key: "viewerErrWebRtcFailed" });
        }
        return;
      case "ice_candidate":
        if (!pc || !m.candidate) return;
        if (!pc.remoteDescription) {
          this.pending.push(m.candidate);
          return;
        }
        await pc.addIceCandidate(m.candidate).catch(() => undefined);
        return;
    }
  }

  private async sample() {
    const pc = this.pc;
    if (!pc) return;
    const report = await pc.getStats().catch(() => null);
    if (!report || this.pc !== pc) return;
    const path = pathFromStats(report as unknown as Map<string, { id: string; type: string }>, this.customHosts);
    let spec: string | null = this.snap.spec;
    report.forEach((s: { type: string; kind?: string; frameHeight?: number; framesPerSecond?: number }) => {
      if (s.type === "inbound-rtp" && s.kind === "video" && s.frameHeight) {
        spec = `${s.frameHeight}p · ${Math.round(s.framesPerSecond ?? 0)} fps`;
      }
    });
    this.set({ path: path ?? this.snap.path, spec });
  }
}
