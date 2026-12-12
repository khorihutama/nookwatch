// REST client for the Nookwatch server. Requests carry only what each
// endpoint needs: the device token in the Authorization header and the JSON
// body of the call. Network settings (BYO-TURN) are not an input here.

import { DEFAULT_LANG, translate, type Lang } from "./i18n";

export interface ApiErrorBody {
  code: string;
  message: string;
}

export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
  ) {
    super(message);
  }
}

export interface DeviceView {
  id: string;
  role: "camera" | "viewer";
  name: string;
  created_at: string;
  last_seen_at?: string;
  revoked_at?: string;
  online: boolean;
  watching: boolean;
  you: boolean;
}

export interface AuditEvent {
  id: number;
  at: string;
  device_id?: string;
  event: string;
  detail?: string;
}

export interface IceServer {
  urls: string[];
  username?: string;
  credential?: string;
}

export interface IceConfig {
  ice_servers: IceServer[];
  provider: string;
  ttl_seconds: number;
}

export interface Redeemed {
  device_id: string;
  room_id: string;
  room_name: string;
  role: string;
  token: string;
}

export type RedeemRequest =
  | { code: string; device_name: string }
  | { pairing_id: string; secret: string; device_name: string };

type Fetch = typeof fetch;

export class Api {
  constructor(
    private readonly origin: string,
    private readonly token: string | null,
    private readonly fetchFn: Fetch = (...a) => fetch(...a),
  ) {}

  private async call<T>(method: string, path: string, body?: unknown): Promise<T> {
    const headers: Record<string, string> = {};
    if (this.token) headers.Authorization = `Bearer ${this.token}`;
    if (body !== undefined) headers["Content-Type"] = "application/json";
    let res: Response;
    try {
      res = await this.fetchFn(this.origin + path, {
        method,
        headers,
        body: body === undefined ? undefined : JSON.stringify(body),
        cache: "no-store",
        credentials: "omit",
        referrerPolicy: "no-referrer",
      });
    } catch {
      throw new ApiError(0, "network", "Unable to reach server.");
    }
    const data = (await res.json().catch(() => null)) as { error?: ApiErrorBody } | null;
    if (!res.ok) {
      const e = data?.error;
      throw new ApiError(res.status, e?.code ?? "http_" + res.status, e?.message ?? res.statusText);
    }
    return data as T;
  }

  health = () => this.call<{ status: string; service?: string }>("GET", "/healthz");
  redeem = (r: RedeemRequest) => this.call<Redeemed>("POST", "/api/v1/pairings/redeem", r);
  me = () => this.call<{ device: { id: string; role: string; name: string }; room: { id: string; name: string } }>("GET", "/api/v1/me");
  devices = () => this.call<{ devices: DeviceView[]; limit: number }>("GET", "/api/v1/devices");
  revoke = (id: string) => this.call<{ revoked: number }>("DELETE", `/api/v1/devices/${encodeURIComponent(id)}`);
  revokeAll = () => this.call<{ revoked: number }>("POST", "/api/v1/devices/revoke-all", {});
  audit = (limit = 30) => this.call<{ events: AuditEvent[] }>("GET", `/api/v1/audit?limit=${limit}`);
  iceConfig = () => this.call<IceConfig>("GET", "/api/v1/ice-config");
}

/** Localised text for API error codes shown to the user. */
export function describeError(e: unknown, lang: Lang = DEFAULT_LANG): string {
  if (!(e instanceof ApiError)) return translate(lang, "apiErrGeneric");
  switch (e.code) {
    case "network":
      return translate(lang, "apiErrNetwork");
    case "pairing_invalid":
      return translate(lang, "apiErrPairingInvalid");
    case "pairing_expired":
      return translate(lang, "apiErrPairingExpired");
    case "pairing_used":
      return translate(lang, "apiErrPairingUsed");
    case "rate_limited":
      return translate(lang, "apiErrRateLimited");
    case "bad_name":
      return translate(lang, "apiErrBadName");
    case "session_revoked":
      return translate(lang, "apiErrSessionRevoked");
    case "unauthorized":
      return translate(lang, "apiErrUnauthorized");
    case "origin_not_allowed":
      return translate(lang, "apiErrOriginNotAllowed");
    case "ice_unavailable":
      return translate(lang, "apiErrIceUnavailable");
    case "forbidden":
      return translate(lang, "apiErrForbidden");
    case "not_found":
      return translate(lang, "apiErrNotFound");
    default:
      return translate(lang, "apiErrUnknown", {
        status: e.status || translate(lang, "apiErrFallbackStatus"),
        message: e.message,
      });
  }
}
