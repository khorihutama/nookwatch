// Builds the RTCConfiguration on the client. With Custom TURN on, the
// user's own servers (kept in localStorage) are added here, in the browser.
// The server only ever supplies its own list.

import type { IceServer } from "./api";
import { relayHost } from "./icePath";
import type { NetworkSettings } from "./storage";
import { isTurnUri, splitList } from "./validate";

export interface IcePlan {
  config: RTCConfiguration;
  /** Hosts of the user's TURN servers, for naming the path. */
  customHosts: string[];
}

export function buildIce(server: IceServer[], net: NetworkSettings): IcePlan {
  if (!net.customTurn) {
    return { config: { iceServers: server }, customHosts: [] };
  }
  const urls = splitList(net.turnUrls);
  const turn = urls.filter(isTurnUri);
  const stun = urls.filter((u) => !isTurnUri(u));
  const own: RTCIceServer[] = [];
  if (stun.length) own.push({ urls: stun });
  if (turn.length) own.push({ urls: turn, username: net.turnUsername, credential: net.turnCredential });
  // Keep the server's STUN entries: they cost nothing and help direct paths.
  const serverStun = server.filter((s) => !s.urls.some(isTurnUri)).map((s) => ({ urls: s.urls }));
  return { config: { iceServers: [...serverStun, ...own] }, customHosts: turn.map(relayHost) };
}
