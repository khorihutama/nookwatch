import { expect, test, type Browser, type BrowserContext, type Page } from "@playwright/test";
import { readFile } from "node:fs/promises";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { BASE, ENROLL, serverOccurrences } from "./server";

const here = path.dirname(fileURLToPath(import.meta.url));
const EVIDENCE = path.join(here, "..", "test-results", "evidence");

interface CamState {
  online: boolean;
  cameraOn: boolean;
  tracksLive: number;
  viewers: string[];
  started: string[];
  stopped: { viewer: string; last: boolean; reason: string }[];
  errors: string[];
}

/** Opens the dev-only camera simulator, registered and connected. */
async function openCamera(browser: Browser) {
  // The harness document comes from page.route, not from the loopback server,
  // so Chrome's Local Network Access check treats it as a public page. Only
  // this test-only context gets the permission; the PWA contexts do not.
  const context = await browser.newContext({ permissions: ["local-network-access"] });
  const page = await context.newPage();
  await page.route(`${BASE}/__harness/**`, async (route) => {
    const name = new URL(route.request().url()).pathname.replace("/__harness/", "");
    if (!/^camera-sim\.(html|js)$/.test(name)) return route.fulfill({ status: 404 });
    const body = await readFile(path.join(here, "harness", name), "utf8");
    await route.fulfill({ status: 200, contentType: name.endsWith(".js") ? "text/javascript" : "text/html", body });
  });
  await page.goto(`${BASE}/__harness/camera-sim.html`);
  await page.waitForFunction(() => "cam" in window);
  const ids = await page.evaluate((enroll) => (window as unknown as { cam: { register(e: string): Promise<{ deviceId: string }> } }).cam.register(enroll), ENROLL);
  await page.evaluate(() => (window as unknown as { cam: { connect(): Promise<boolean> } }).cam.connect());
  const cam = {
    page,
    context,
    deviceId: ids.deviceId,
    state: () => page.evaluate(() => (window as unknown as { cam: { state: CamState } }).cam.state),
    token: () => page.evaluate(() => (window as unknown as { cam: { token(): string } }).cam.token()),
    pairing: () =>
      page.evaluate(() => (window as unknown as { cam: { openPairing(): Promise<{ code: string; qr_uri: string }> } }).cam.openPairing()),
  };
  return cam;
}

interface Viewer {
  page: Page;
  context: BrowserContext;
  sent: string[];
  consoleErrors: string[];
  token: () => Promise<string>;
}

/** Opens the PWA and records everything it sends: requests and WebSocket frames. */
async function openViewer(browser: Browser, viewport = { width: 1280, height: 860 }): Promise<Viewer> {
  const context = await browser.newContext({ viewport });
  const page = await context.newPage();
  const sent: string[] = [];
  const consoleErrors: string[] = [];
  page.on("request", (r) => sent.push(`${r.method()} ${r.url()}\n${JSON.stringify(r.headers())}\n${r.postData() ?? ""}`));
  page.on("websocket", (ws) => ws.on("framesent", (f) => sent.push(`WS ${ws.url()}\n${String(f.payload)}`)));
  page.on("console", (m) => m.type() === "error" && consoleErrors.push(m.text()));
  page.on("pageerror", (e) => consoleErrors.push(`pageerror: ${e.message}`));
  await page.goto(BASE + "/");
  return {
    page,
    context,
    sent,
    consoleErrors,
    token: () => page.evaluate(() => JSON.parse(localStorage.getItem("nookwatch.session.v1") ?? "{}").token as string),
  };
}

async function pair(v: Viewer, input: string, name: string) {
  await v.page.getByLabel("Isi QR atau kode 6 digit").fill(input);
  await v.page.getByLabel("Nama perangkat viewer").fill(name);
  await v.page.getByRole("button", { name: "Pasangkan perangkat" }).click();
  await expect(v.page.getByRole("heading", { level: 2, name: "Kamar bayi" })).toBeVisible();
  await expect(v.page.getByTestId("link-status")).toHaveText("WSS tersambung");
}

async function videoPlaying(page: Page) {
  await expect
    .poll(() => page.evaluate(() => (document.querySelector("[data-testid=live-video]") as HTMLVideoElement).videoWidth), { timeout: 20000 })
    .toBeGreaterThan(0);
  const t0 = await page.evaluate(() => (document.querySelector("[data-testid=live-video]") as HTMLVideoElement).currentTime);
  await expect
    .poll(() => page.evaluate(() => (document.querySelector("[data-testid=live-video]") as HTMLVideoElement).currentTime))
    .toBeGreaterThan(t0);
}

/** Full-page evidence screenshot, taken from the top so sticky parts sit right. */
async function shot(page: Page, name: string) {
  await page.evaluate(() => window.scrollTo(0, 0));
  await page.screenshot({ path: path.join(EVIDENCE, name), fullPage: true });
}

async function hasNoHorizontalOverflow(page: Page) {
  return page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth);
}

test("one camera, two viewers, third refused, revoke, camera stops when the last viewer leaves", async ({ browser }) => {
  const cam = await openCamera(browser);
  const v1 = await openViewer(browser);
  const v2 = await openViewer(browser, { width: 390, height: 844 });
  const v3 = await openViewer(browser);

  await test.step("pair viewer 1 with the code and viewer 2 with the QR URI", async () => {
    const p1 = await cam.pairing();
    await pair(v1, `${p1.code.slice(0, 3)} ${p1.code.slice(3)}`, "Viewer Satu");
    const p2 = await cam.pairing();
    await pair(v2, p2.qr_uri, "Viewer Dua");
    const p3 = await cam.pairing();
    await pair(v3, p3.code, "Viewer Tiga");
    expect((await cam.state()).cameraOn).toBe(false);
  });

  await test.step("viewer 1 starts watching: real WebRTC, local P2P path from stats", async () => {
    await v1.page.getByRole("button", { name: "Mulai Pantau" }).click();
    await videoPlaying(v1.page);
    await expect(v1.page.getByTestId("path-badge")).toHaveText("P2P lokal");
    await expect(v1.page.getByText("LIVE", { exact: true })).toBeVisible();
    await expect(v1.page.getByTestId("connection-line")).toContainText("DTLS-SRTP · P2P lokal");
    await expect(v1.page.getByTestId("wake-status")).toHaveText(/Layar tetap menyala|Browser menolak Wake Lock|Layar bisa tidur sendiri/);
    const s = await cam.state();
    expect(s.cameraOn).toBe(true);
    expect(s.tracksLive).toBe(2);
    await shot(v1.page, "01-viewer-live-p2p.png");
  });

  await test.step("viewer 2 watches too; the third viewer is refused", async () => {
    await v2.page.getByRole("button", { name: "Mulai Pantau" }).click();
    await videoPlaying(v2.page);
    await expect(v1.page.getByTestId("watch-count")).toHaveText("2/2 memantau");
    await expect(v1.page.locator("[data-device='HP kamera (simulator)']")).toContainText("kamera menyala");
    expect(await hasNoHorizontalOverflow(v2.page)).toBe(true);
    await shot(v2.page, "02-viewer2-live-390.png");

    await v3.page.getByRole("button", { name: "Mulai Pantau" }).click();
    await expect(v3.page.getByTestId("screen-message")).toContainText("Kamera sedang penuh");
    await expect(v3.page.getByTestId("path-badge")).toHaveText("Batas viewer");
    await shot(v3.page, "03-viewer3-limit.png");
    expect((await cam.state()).viewers).toHaveLength(2);
  });

  const v2Token = await v2.token();

  await test.step("viewer 1 revokes viewer 2: socket cut, message held, token dead", async () => {
    const row = v1.page.locator("[data-device='Viewer Dua']");
    await row.getByRole("button", { name: "Cabut akses" }).click();
    await v1.page.getByRole("button", { name: "Ya, cabut akses" }).click();
    await expect(v2.page.getByTestId("screen-message")).toContainText("Sesi perangkat ini dicabut");
    await expect(v2.page.getByTestId("screen-message")).toContainText("oleh Viewer Satu");
    await expect(v2.page.getByTestId("link-status")).toHaveText("Sesi dicabut");
    await v2.page.waitForTimeout(3000);
    await expect(v2.page.getByTestId("screen-message")).toContainText("Sesi perangkat ini dicabut");
    expect(await v2.page.evaluate(() => (document.querySelector("[data-testid=live-video]") as HTMLVideoElement).srcObject)).toBeNull();
    await shot(v2.page, "04-viewer2-revoked.png");

    const s = await cam.state();
    expect(s.stopped.some((x) => x.reason === "viewer_revoked" && !x.last)).toBe(true);
    expect(s.cameraOn).toBe(true); // viewer 1 still watches

    const me = await v1.context.request.get(`${BASE}/api/v1/me`, { headers: { Authorization: `Bearer ${v2Token}` } });
    expect(me.status()).toBe(401);
    expect((await me.json()).error.code).toBe("session_revoked");

    await v2.page.getByRole("button", { name: "Kembali ke siaga" }).click();
    await expect(v2.page.getByRole("heading", { name: "Pasangkan viewer ini" })).toBeVisible();
  });

  await test.step("the freed slot lets viewer 3 in", async () => {
    await v3.page.getByRole("button", { name: "Coba lagi" }).click();
    await videoPlaying(v3.page);
  });

  await test.step("mute toggles audio on the element", async () => {
    await v1.page.getByRole("button", { name: "Bisukan audio" }).click();
    expect(await v1.page.evaluate(() => (document.querySelector("[data-testid=live-video]") as HTMLVideoElement).muted)).toBe(true);
    await v1.page.getByRole("button", { name: "Nyalakan audio" }).click();
    expect(await v1.page.evaluate(() => (document.querySelector("[data-testid=live-video]") as HTMLVideoElement).muted)).toBe(false);
  });

  await test.step("when the last viewer stops, the camera releases camera and microphone", async () => {
    await v1.page.getByRole("button", { name: "Berhenti Pantau" }).click();
    await expect(v1.page.getByRole("button", { name: "Mulai Pantau" })).toBeVisible();
    expect((await cam.state()).cameraOn).toBe(true);
    await v3.page.getByRole("button", { name: "Berhenti Pantau" }).click();
    await expect.poll(async () => (await cam.state()).cameraOn).toBe(false);
    const s = await cam.state();
    expect(s.tracksLive).toBe(0);
    expect(s.stopped.at(-1)?.last).toBe(true);
  });

  await test.step("audit shows the session history", async () => {
    await v1.page.reload();
    const audit = v1.page.getByTestId("audit-list");
    for (const ev of ["session_revoked", "stream_stopped", "watch_stopped"]) await expect(audit).toContainText(ev);
    await shot(v1.page, "05-viewer1-audit.png");

    const res = await v1.context.request.get(`${BASE}/api/v1/audit?limit=200`, { headers: { Authorization: `Bearer ${await v1.token()}` } });
    const names = ((await res.json()).events as { event: string }[]).map((e) => e.event);
    for (const ev of ["pair_created", "viewer_connected", "stream_started", "stream_stopped", "session_revoked", "viewer_limit_reached"]) {
      expect(names, ev).toContain(ev);
    }
  });

  for (const v of [v1, v2, v3]) expect(v.consoleErrors, "console errors").toEqual([]);
  await Promise.all([cam.context.close(), v1.context.close(), v2.context.close(), v3.context.close()]);
});

test("BYO-TURN stays on the device: never in requests, frames, server DB or log", async ({ browser }) => {
  const cam = await openCamera(browser);
  const v = await openViewer(browser);
  const p = await cam.pairing();
  await pair(v, p.code, "Viewer BYO");

  const user = "byo-user-canary-41f0";
  const cred = "byo-cred-canary-9a7d";
  const host = "turn.byo-canary.invalid";

  await test.step("form validation follows the spec", async () => {
    await v.page.getByRole("tab", { name: "Jaringan" }).click();
    await v.page.getByLabel("Gunakan Custom TURN sendiri").check();
    await v.page.getByRole("button", { name: "Simpan pengaturan" }).click();
    await expect(v.page.getByText("URL TURN wajib diisi saat Custom TURN aktif.")).toBeVisible();
    const url = v.page.getByLabel("URL server TURN/STUN");
    await url.fill("http://turn.example.com");
    await url.blur();
    await expect(v.page.getByText(/Skema "http:" tidak diterima/)).toBeVisible();
    await url.fill("turn: host");
    await url.blur();
    await expect(v.page.getByText(/tidak boleh memuat spasi/)).toBeVisible();
    const sig = v.page.getByLabel("URL server signaling (opsional)");
    await sig.fill("ws://signal.example.com");
    await sig.blur();
    await expect(v.page.getByText(/Pakai wss:\/\/ atau https:\/\//)).toBeVisible();
    await sig.fill("");
    await v.page.getByRole("button", { name: "Uji koneksi" }).click();
    await expect(v.page.getByTestId("probe-status")).toContainText("Server menjawab");
    await shot(v.page, "06-network-errors.png");
  });

  await test.step("save BYO-TURN locally and watch with it", async () => {
    await v.page.getByLabel("URL server TURN/STUN").fill(`turn:${host}:3478?transport=udp`);
    await v.page.getByLabel("Username").fill(user);
    await v.page.getByLabel("Credential", { exact: true }).fill(cred);
    await v.page.getByRole("button", { name: "Lihat" }).click();
    await expect(v.page.getByLabel("Credential", { exact: true })).toHaveAttribute("type", "text");
    await v.page.getByRole("button", { name: "Sembunyikan" }).click();
    await v.page.getByRole("button", { name: "Simpan pengaturan" }).click();
    await expect(v.page.getByTestId("form-status")).toHaveText("Tersimpan di perangkat ini.");
    await expect(v.page.getByTestId("saved-tag")).toHaveText("Kustom");
    await v.page.reload();
    await v.page.getByRole("tab", { name: "Jaringan" }).click();
    await expect(v.page.getByLabel("Username")).toHaveValue(user);

    await v.page.getByRole("tab", { name: "Viewer" }).click();
    await v.page.getByRole("button", { name: "Mulai Pantau" }).click();
    await videoPlaying(v.page);
    await expect(v.page.getByTestId("path-badge")).toHaveText("P2P lokal");
    await v.page.getByRole("button", { name: "Berhenti Pantau" }).click();
  });

  await test.step("nothing the PWA sent contains the BYO values", async () => {
    const all = v.sent.join("\n---\n");
    expect(v.sent.length).toBeGreaterThan(5);
    expect(all).toContain("/api/v1/ice-config"); // the capture saw real traffic
    expect(all).toContain('"type":"answer"');
    for (const canary of [user, cred, host]) expect(all).not.toContain(canary);
  });

  await test.step("the server DB and log hold no BYO values and no tokens", async () => {
    const counts = serverOccurrences([user, cred, host, await v.token(), await cam.token(), "Viewer BYO"]);
    expect(counts.slice(0, 5)).toEqual([0, 0, 0, 0, 0]);
    expect(counts[5]).toBeGreaterThan(0); // the search itself works
  });

  await test.step("reset wipes the local copy", async () => {
    await v.page.getByRole("tab", { name: "Jaringan" }).click();
    await v.page.getByRole("button", { name: "Reset ke default" }).click();
    await expect(v.page.getByTestId("saved-tag")).toHaveText("Default");
    const stored = await v.page.evaluate(() => JSON.stringify({ ...localStorage }));
    for (const canary of [user, cred, host]) expect(stored).not.toContain(canary);
  });

  expect(v.consoleErrors, "console errors").toEqual([]);
  await Promise.all([cam.context.close(), v.context.close()]);
});

test("PWA shell: manifest, service worker, fonts, keyboard, small screens", async ({ browser }) => {
  const context = await browser.newContext({ serviceWorkers: "allow", viewport: { width: 1280, height: 860 } });
  const page = await context.newPage();
  const errors: string[] = [];
  page.on("console", (m) => m.type() === "error" && errors.push(m.text()));
  page.on("pageerror", (e) => errors.push(e.message));
  await page.goto(BASE + "/");

  const manifest = await (await context.request.get(`${BASE}/manifest.webmanifest`)).json();
  expect(manifest.display).toBe("standalone");
  expect(manifest.icons.map((i: { sizes: string }) => i.sizes)).toEqual(expect.arrayContaining(["192x192", "512x512"]));
  for (const icon of manifest.icons) expect((await context.request.get(BASE + icon.src)).status()).toBe(200);

  const scope = await page.evaluate(async () => (await navigator.serviceWorker.ready).scope);
  expect(scope).toBe(BASE + "/");
  const loaded = await page.evaluate(async () => {
    await document.fonts.ready;
    return [...document.fonts].filter((f) => f.status === "loaded").map((f) => f.family.replace(/"/g, ""));
  });
  expect(loaded).toEqual(expect.arrayContaining(["Atkinson Hyperlegible", "IBM Plex Mono"]));
  const headers = (await context.request.get(BASE + "/")).headers();
  expect(headers["content-security-policy"]).toContain("default-src 'self'");

  // Keyboard: skip link first, visible 3 px focus ring, arrow keys move tabs.
  await page.keyboard.press("Tab");
  await expect(page.getByRole("link", { name: "Lewati ke konten" })).toBeFocused();
  const outline = await page.evaluate(() => getComputedStyle(document.activeElement!).outlineWidth);
  expect(outline).toBe("3px");
  await page.getByRole("tab", { name: "Viewer" }).focus();
  await page.keyboard.press("ArrowRight");
  await expect(page.getByRole("tab", { name: "Jaringan" })).toBeFocused();
  await expect(page.getByRole("tab", { name: "Jaringan" })).toHaveAttribute("aria-selected", "true");
  await page.keyboard.press("Home");
  await expect(page.getByRole("tab", { name: "Viewer" })).toHaveAttribute("aria-selected", "true");

  for (const width of [390, 360]) {
    await page.setViewportSize({ width, height: 800 });
    for (const tab of ["Viewer", "Jaringan"]) {
      await page.getByRole("tab", { name: tab }).click();
      expect(await hasNoHorizontalOverflow(page), `${tab} at ${width}px`).toBe(true);
    }
  }
  await shot(page, "07-network-360.png");
  await page.getByRole("tab", { name: "Viewer" }).click();
  await shot(page, "08-pairing-360.png");

  // Offline: the cached shell still opens.
  await context.setOffline(true);
  await page.reload();
  await expect(page.getByRole("link", { name: "Nookwatch" })).toBeVisible();
  await context.setOffline(false);

  expect(errors.filter((e) => !e.includes("ERR_INTERNET_DISCONNECTED"))).toEqual([]);
  await context.close();
});

test("pairing negatives: replay, expiry, brute force", async ({ browser }) => {
  const cam = await openCamera(browser);
  const first = await openViewer(browser);
  const p = await cam.pairing();
  await pair(first, p.qr_uri, "Pertama");

  const other = await openViewer(browser);
  const form = (input: string) => ({
    input: () => other.page.getByLabel("Isi QR atau kode 6 digit").fill(input),
    submit: () => other.page.getByRole("button", { name: "Pasangkan perangkat" }).click(),
  });
  await other.page.getByLabel("Nama perangkat viewer").fill("Kedua");

  await test.step("a used QR and a used code are refused", async () => {
    const qr = form(p.qr_uri);
    await qr.input();
    await qr.submit();
    await expect(other.page.getByRole("status").filter({ hasText: "sudah dipakai" })).toBeVisible();
    const code = form(p.code);
    await code.input();
    await code.submit();
    await expect(other.page.getByRole("status").filter({ hasText: "sudah dipakai" })).toBeVisible();
  });

  await test.step("a code past its 30 s TTL is refused", async () => {
    const late = await cam.pairing();
    await other.page.waitForTimeout(31000);
    const f = form(late.code);
    await f.input();
    await f.submit();
    await expect(other.page.getByRole("status").filter({ hasText: "kedaluwarsa" })).toBeVisible();
    await shot(other.page, "09-pairing-expired.png");
  });

  await test.step("wrong codes lock the IP out, even for the right code", async () => {
    const live = await cam.pairing();
    const wrong = live.code === "000000" ? "000001" : "000000";
    // Two failures were already counted above (used code, expired code).
    for (let i = 0; i < 3; i++) {
      const f = form(wrong);
      await f.input();
      await f.submit();
      await expect(other.page.getByRole("status").filter({ hasText: /Kode tidak cocok|Terlalu banyak/ })).toBeVisible();
    }
    const right = form(live.code);
    await right.input();
    await right.submit();
    await expect(other.page.getByRole("status").filter({ hasText: "Terlalu banyak percobaan" })).toBeVisible();
    await shot(other.page, "10-pairing-rate-limited.png");
  });

  // Refused pairings answer 4xx; Chrome logs each as a failed resource load.
  const unexpected = other.consoleErrors.filter((e) => !/status of (400|410|429)/.test(e));
  expect(unexpected).toEqual([]);
  expect(first.consoleErrors).toEqual([]);
  await Promise.all([cam.context.close(), first.context.close(), other.context.close()]);
});
