// Everything the viewer keeps lives in localStorage on this device only.
// Two separate records:
//  - the paired session (device token, room, server)
//  - the network settings (BYO-TURN and the optional signaling URL)
// The network settings are read only to build RTCPeerConnection and to pick
// the server address. They are never put into a request body, header or
// WebSocket message.

export interface Session {
  token: string;
  deviceId: string;
  deviceName: string;
  roomId: string;
  roomName: string;
  /** Server origin the token belongs to; "" means this page's origin. */
  server: string;
}

export interface NetworkSettings {
  customTurn: boolean;
  turnUrls: string;
  turnUsername: string;
  turnCredential: string;
  /** Signaling server origin; "" means this page's origin. */
  signalingUrl: string;
}

export const DEFAULT_NETWORK: NetworkSettings = {
  customTurn: false,
  turnUrls: "",
  turnUsername: "",
  turnCredential: "",
  signalingUrl: "",
};

const SESSION_KEY = "nookwatch.session.v1";
const NETWORK_KEY = "nookwatch.network.v1";

export interface KV {
  getItem(k: string): string | null;
  setItem(k: string, v: string): void;
  removeItem(k: string): void;
}

const str = (v: unknown): v is string => typeof v === "string";

function read(kv: KV, key: string): Record<string, unknown> | null {
  try {
    const v = JSON.parse(kv.getItem(key) ?? "null");
    return v && typeof v === "object" ? (v as Record<string, unknown>) : null;
  } catch {
    return null;
  }
}

export function loadSession(kv: KV): Session | null {
  const v = read(kv, SESSION_KEY);
  if (!v || !str(v.token) || !str(v.deviceId) || !str(v.deviceName) || !str(v.roomId) || !str(v.roomName) || !str(v.server)) {
    return null;
  }
  return { token: v.token, deviceId: v.deviceId, deviceName: v.deviceName, roomId: v.roomId, roomName: v.roomName, server: v.server };
}

export const saveSession = (kv: KV, s: Session): void => kv.setItem(SESSION_KEY, JSON.stringify(s));
export const clearSession = (kv: KV): void => kv.removeItem(SESSION_KEY);

export function loadNetwork(kv: KV): NetworkSettings {
  const v = read(kv, NETWORK_KEY);
  if (!v) return { ...DEFAULT_NETWORK };
  return {
    customTurn: v.customTurn === true,
    turnUrls: str(v.turnUrls) ? v.turnUrls : "",
    turnUsername: str(v.turnUsername) ? v.turnUsername : "",
    turnCredential: str(v.turnCredential) ? v.turnCredential : "",
    signalingUrl: str(v.signalingUrl) ? v.signalingUrl : "",
  };
}

export const saveNetwork = (kv: KV, n: NetworkSettings): void => kv.setItem(NETWORK_KEY, JSON.stringify(n));
export const resetNetwork = (kv: KV): void => kv.removeItem(NETWORK_KEY);

/** True when settings differ from the defaults. */
export const isCustomised = (n: NetworkSettings): boolean => n.customTurn || n.signalingUrl !== "";
