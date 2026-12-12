// WebSocket client for the signaling route. The device token goes in the
// first message, never in the URL, so it cannot land in proxy logs.

export type CameraFacing = "back" | "front";

export interface RoomState {
  camera_online: boolean;
  watching: number;
  limit: number;
  viewers_online: number;
  you_watching: boolean;
  camera_facing?: CameraFacing;
}

export interface ServerMessage {
  type: string;
  code?: string;
  message?: string;
  request_type?: string;
  from?: string;
  sdp?: string;
  candidate?: RTCIceCandidateInit;
  viewer_id?: string;
  reason?: string;
  by?: string;
  state?: RoomState;
  device?: { id: string; role: string; name: string; room_id: string };
}

export type ClientMessage =
  | { type: "ping" }
  | { type: "watch_start" }
  | { type: "watch_stop" }
  | { type: "camera_switch" }
  | { type: "answer"; sdp: string }
  | { type: "ice_candidate"; candidate: RTCIceCandidateInit }
  | { type: "revoke"; device_id: string }
  | { type: "revoke_all" };

export type LinkStatus = "connecting" | "online" | "offline" | "revoked" | "unauthorized";

// Close codes set by the server (server/internal/signal/hub.go).
const CLOSE_UNAUTHORIZED = 4401;
const CLOSE_REVOKED = 4403;
const CLOSE_REPLACED = 4409;

const BACKOFF = [1000, 2000, 5000, 10000];

type Listener = (m: ServerMessage) => void;
type StatusListener = (s: LinkStatus) => void;

/** Minimal WebSocket surface, so tests can pass a fake. */
export interface SocketLike {
  readyState: number;
  onopen: ((ev: Event) => void) | null;
  onmessage: ((ev: MessageEvent) => void) | null;
  onclose: ((ev: CloseEvent) => void) | null;
  send(data: string): void;
  close(code?: number, reason?: string): void;
}

export class SignalingClient {
  private ws: SocketLike | null = null;
  private listeners = new Set<Listener>();
  private statusListeners = new Set<StatusListener>();
  private ping: ReturnType<typeof setInterval> | undefined;
  private retry: ReturnType<typeof setTimeout> | undefined;
  private attempt = 0;
  private stopped = false;
  status: LinkStatus = "offline";

  constructor(
    private readonly url: string,
    private readonly token: string,
    private readonly open: (url: string) => SocketLike = (u) => new WebSocket(u),
  ) {}

  onMessage(fn: Listener): () => void {
    this.listeners.add(fn);
    return () => this.listeners.delete(fn);
  }

  onStatus(fn: StatusListener): () => void {
    this.statusListeners.add(fn);
    return () => this.statusListeners.delete(fn);
  }

  private setStatus(s: LinkStatus) {
    this.status = s;
    this.statusListeners.forEach((fn) => fn(s));
  }

  connect() {
    this.stopped = false;
    clearTimeout(this.retry);
    this.setStatus("connecting");
    const ws = this.open(this.url);
    this.ws = ws;
    ws.onopen = () => ws.send(JSON.stringify({ type: "auth", token: this.token }));
    ws.onmessage = (ev) => {
      let m: ServerMessage;
      try {
        m = JSON.parse(String(ev.data)) as ServerMessage;
      } catch {
        return;
      }
      if (m.type === "auth_ok") {
        this.attempt = 0;
        this.setStatus("online");
        clearInterval(this.ping);
        this.ping = setInterval(() => this.send({ type: "ping" }), 25000);
      }
      if (m.type === "session_revoked") this.stopped = true;
      this.listeners.forEach((fn) => fn(m));
    };
    ws.onclose = (ev) => {
      clearInterval(this.ping);
      if (this.ws !== ws) return;
      this.ws = null;
      if (ev.code === CLOSE_REVOKED) {
        this.stopped = true;
        this.setStatus("revoked");
        return;
      }
      if (ev.code === CLOSE_UNAUTHORIZED) {
        this.stopped = true;
        this.setStatus("unauthorized");
        return;
      }
      this.setStatus("offline");
      if (this.stopped || ev.code === CLOSE_REPLACED) return;
      const wait = BACKOFF[Math.min(this.attempt, BACKOFF.length - 1)] ?? 10000;
      this.attempt++;
      this.retry = setTimeout(() => this.connect(), wait);
    };
  }

  send(m: ClientMessage): boolean {
    if (!this.ws || this.ws.readyState !== 1 || this.status !== "online") return false;
    this.ws.send(JSON.stringify(m));
    return true;
  }

  close() {
    this.stopped = true;
    clearTimeout(this.retry);
    clearInterval(this.ping);
    const ws = this.ws;
    this.ws = null;
    ws?.close(1000, "bye");
    this.setStatus("offline");
  }
}
