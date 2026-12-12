// Camera simulator for end-to-end tests only. It is never built into the PWA
// and never served by the Go server: Playwright serves it through page.route.
// It plays the Android camera's role with real WebRTC, using Chrome's fake
// camera and microphone: register, open a pairing, answer stream_start with
// an offer per viewer, and stop the "encoder" when the last viewer leaves.

const state = {
  online: false,
  cameraOn: false,
  tracksLive: 0,
  viewers: [],
  started: [],
  stopped: [],
  errors: [],
};
let token = "";
let ws = null;
let media = null;
const pcs = new Map();

function render() {
  state.viewers = [...pcs.keys()];
  state.tracksLive = media ? media.getTracks().filter((t) => t.readyState === "live").length : 0;
  document.getElementById("state").textContent = JSON.stringify(state, null, 2);
}

async function api(method, path, body, headers = {}) {
  const res = await fetch(path, {
    method,
    headers: { ...(body ? { "Content-Type": "application/json" } : {}), ...(token ? { Authorization: "Bearer " + token } : {}), ...headers },
    body: body ? JSON.stringify(body) : undefined,
  });
  const data = await res.json();
  if (!res.ok) throw new Error(`${method} ${path}: ${res.status} ${JSON.stringify(data)}`);
  return data;
}

function send(m) {
  ws.send(JSON.stringify(m));
}

async function startViewer(viewerId) {
  if (!media) {
    media = await navigator.mediaDevices.getUserMedia({ video: { width: 640, height: 360 }, audio: true });
    state.cameraOn = true;
  }
  const ice = await api("GET", "/api/v1/ice-config");
  const pc = new RTCPeerConnection({ iceServers: ice.ice_servers });
  pcs.set(viewerId, pc);
  media.getTracks().forEach((t) => pc.addTrack(t, media));
  pc.onicecandidate = (e) => send({ type: "ice_candidate", to: viewerId, candidate: e.candidate ? e.candidate.toJSON() : { candidate: "" } });
  const offer = await pc.createOffer();
  await pc.setLocalDescription(offer);
  send({ type: "offer", to: viewerId, sdp: offer.sdp });
  render();
}

function stopViewer(viewerId, last) {
  pcs.get(viewerId)?.close();
  pcs.delete(viewerId);
  if (last && media) {
    media.getTracks().forEach((t) => t.stop());
    media = null;
    state.cameraOn = false;
  }
  render();
}

async function onMessage(m) {
  switch (m.type) {
    case "auth_ok":
      state.online = true;
      break;
    case "stream_start":
      state.started.push(m.viewer_id);
      await startViewer(m.viewer_id);
      break;
    case "stream_stop":
      state.stopped.push({ viewer: m.viewer_id, last: !!m.last, reason: m.reason });
      stopViewer(m.viewer_id, m.last);
      break;
    case "answer":
      await pcs.get(m.from)?.setRemoteDescription({ type: "answer", sdp: m.sdp });
      break;
    case "ice_candidate":
      if (m.candidate && m.candidate.candidate) await pcs.get(m.from)?.addIceCandidate(m.candidate).catch(() => undefined);
      break;
    case "error":
      state.errors.push(m.code);
      break;
  }
  render();
}

window.cam = {
  state,
  async register(enroll) {
    const r = await api("POST", "/api/v1/cameras", { room_name: "Kamar bayi", device_name: "HP kamera (simulator)" }, { "X-Nookwatch-Enroll": enroll });
    token = r.token;
    return { deviceId: r.device_id, roomId: r.room_id };
  },
  token: () => token,
  openPairing: () => api("POST", "/api/v1/pairings", {}),
  connect() {
    return new Promise((resolve) => {
      ws = new WebSocket(location.origin.replace(/^http/, "ws") + "/api/v1/ws");
      ws.onopen = () => send({ type: "auth", token });
      ws.onmessage = (ev) => {
        const m = JSON.parse(ev.data);
        void onMessage(m);
        if (m.type === "auth_ok") resolve(true);
      };
      ws.onclose = () => {
        state.online = false;
        render();
      };
    });
  },
};
render();
