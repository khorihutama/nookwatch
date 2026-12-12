import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { App } from "../App";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { NetworkPanel } from "../components/NetworkPanel";
import { PairPanel } from "../components/PairPanel";
import { ViewerPanel } from "../components/ViewerPanel";
import { Api } from "./api";
import { SignalingClient } from "./signaling";
import { applyDocumentLang, DEFAULT_LANG, LANG_STORAGE_KEY, loadLang, MESSAGES, saveLang, translate, type MessageKey } from "./i18n";
import { I18nProvider } from "./i18nContext";
import { DEFAULT_NETWORK, type KV } from "./storage";

function memoryKV(): KV & { data: Map<string, string> } {
  const data = new Map<string, string>();
  return {
    data,
    getItem: (k) => data.get(k) ?? null,
    setItem: (k, v) => void data.set(k, v),
    removeItem: (k) => void data.delete(k),
  };
}

function placeholders(text: string): string[] {
  return [...text.matchAll(/\{([a-zA-Z0-9_]+)\}/g)].map((m) => m[1]!).sort();
}

describe("i18n core", () => {
  it("defaults to English when localStorage has no preference or an invalid value", () => {
    const kv = memoryKV();
    expect(DEFAULT_LANG).toBe("en");
    expect(loadLang(kv)).toBe("en");
    kv.setItem(LANG_STORAGE_KEY, "fr");
    expect(loadLang(kv)).toBe("en");
    expect(loadLang(null)).toBe("en");
  });

  it("persists switching between en and id in localStorage under nookwatch.lang", () => {
    const kv = memoryKV();
    saveLang(kv, "id");
    expect(kv.data.get(LANG_STORAGE_KEY)).toBe("id");
    expect(loadLang(kv)).toBe("id");

    saveLang(kv, "en");
    expect(kv.data.get(LANG_STORAGE_KEY)).toBe("en");
    expect(loadLang(kv)).toBe("en");
  });

  it("updates document.documentElement.lang dynamically", () => {
    const fakeDoc = { documentElement: { lang: "en" } };
    applyDocumentLang("id", fakeDoc);
    expect(fakeDoc.documentElement.lang).toBe("id");
    applyDocumentLang("en", fakeDoc);
    expect(fakeDoc.documentElement.lang).toBe("en");
  });

  it("maintains 100% key parity, non-empty strings, matching placeholders, and no mojibake or em dashes", () => {
    const enKeys = Object.keys(MESSAGES.en).sort() as MessageKey[];
    const idKeys = Object.keys(MESSAGES.id).sort() as MessageKey[];
    expect(idKeys).toEqual(enKeys);
    expect(enKeys.length).toBeGreaterThan(100);

    for (const key of enKeys) {
      const enVal = MESSAGES.en[key];
      const idVal = MESSAGES.id[key];
      expect(enVal.trim().length, `en.${key} empty`).toBeGreaterThan(0);
      expect(idVal.trim().length, `id.${key} empty`).toBeGreaterThan(0);
      expect(placeholders(idVal), `placeholder mismatch on ${key}`).toEqual(placeholders(enVal));
      expect(enVal, `mojibake in en.${key}`).not.toMatch(/\u00e2\u20ac|\u00c3/);
      expect(idVal, `mojibake in id.${key}`).not.toMatch(/\u00e2\u20ac|\u00c3/);
      expect(enVal, `em dash in en.${key}`).not.toContain("—");
      expect(idVal, `em dash in id.${key}`).not.toContain("—");
    }
  });

  it("interpolates template variables", () => {
    expect(translate("en", "pairedToast", { room: "Nursery" })).toBe("Device paired to Nursery.");
    expect(translate("id", "pairedToast", { room: "Kamar bayi" })).toBe("Perangkat terpasang ke Kamar bayi.");
  });
});

describe("bilingual UI rendering", () => {
  it("renders App shell in English by default with EN|ID toggle and switches cleanly to Indonesian", () => {
    const kv = memoryKV();
    const htmlEn = renderToStaticMarkup(<App kv={kv} />);
    expect(htmlEn).toContain("Skip to content");
    expect(htmlEn).toContain("Not paired");
    expect(htmlEn).toContain("Network");
    expect(htmlEn).toContain("Pair this viewer");
    expect(htmlEn).toContain("data-testid=\"lang-toggle\"");
    expect(htmlEn).not.toContain("Pasangkan viewer ini");
    expect(htmlEn).not.toContain("Belum terpasang");

    saveLang(kv, "id");
    const htmlId = renderToStaticMarkup(<App kv={kv} />);
    expect(htmlId).toContain("Lewati ke konten");
    expect(htmlId).toContain("Belum terpasang");
    expect(htmlId).toContain("Jaringan");
    expect(htmlId).toContain("Pasangkan viewer ini");
  });

  it("renders PairPanel, NetworkPanel, and ConfirmDialog in both EN and ID", () => {
    const pairEn = renderToStaticMarkup(
      <I18nProvider initialLang="en" kv={null}>
        <PairPanel server="" onPaired={() => undefined} />
      </I18nProvider>,
    );
    expect(pairEn).toContain("QR content or 6-digit code");
    expect(pairEn).toContain("Pair device");
    expect(pairEn).not.toContain("Isi QR atau kode 6 digit");

    const pairId = renderToStaticMarkup(
      <I18nProvider initialLang="id" kv={null}>
        <PairPanel server="" onPaired={() => undefined} />
      </I18nProvider>,
    );
    expect(pairId).toContain("Isi QR atau kode 6 digit");
    expect(pairId).toContain("Pasangkan perangkat");

    const netEn = renderToStaticMarkup(
      <I18nProvider initialLang="en" kv={null}>
        <NetworkPanel network={DEFAULT_NETWORK} paired={false} onSave={() => null} onReset={() => undefined} />
      </I18nProvider>,
    );
    expect(netEn).toContain("Use your own Custom TURN");
    expect(netEn).toContain("Save settings");
    expect(netEn).not.toContain("Simpan pengaturan");

    const netId = renderToStaticMarkup(
      <I18nProvider initialLang="id" kv={null}>
        <NetworkPanel network={DEFAULT_NETWORK} paired={false} onSave={() => null} onReset={() => undefined} />
      </I18nProvider>,
    );
    expect(netId).toContain("Gunakan Custom TURN sendiri");
    expect(netId).toContain("Simpan pengaturan");

    const confirmEn = renderToStaticMarkup(
      <I18nProvider initialLang="en" kv={null}>
        <ConfirmDialog kicker="Revoke" title="Revoke?" body="Gone." action="Yes" onConfirm={() => undefined} onClose={() => undefined} />
      </I18nProvider>,
    );
    expect(confirmEn).toContain("Cancel");
    expect(confirmEn).toContain("This action is recorded in the audit log.");

    const confirmId = renderToStaticMarkup(
      <I18nProvider initialLang="id" kv={null}>
        <ConfirmDialog kicker="Cabut" title="Cabut?" body="Putus." action="Ya" onConfirm={() => undefined} onClose={() => undefined} />
      </I18nProvider>,
    );
    expect(confirmId).toContain("Batal");
    expect(confirmId).toContain("Tindakan ini tercatat di audit.");

    const fakeClient = new SignalingClient("wss://nook.example/api/v1/ws", "nw1.dev.s");
    const fakeApi = new Api("https://nook.example", "nw1.dev.s");
    const session = { token: "nw1.dev.s", deviceId: "dev_v1", deviceName: "iPhone", roomId: "room_1", roomName: "Nursery", server: "https://nook.example" };
    const room = { camera_online: true, watching: 0, limit: 2, viewers_online: 1, you_watching: false };

    const viewerEn = renderToStaticMarkup(
      <I18nProvider initialLang="en" kv={null}>
        <ViewerPanel
          session={session}
          client={fakeClient}
          api={fakeApi}
          network={DEFAULT_NETWORK}
          link="online"
          room={room}
          onLeaveRevoked={() => undefined}
          onGoSettings={() => undefined}
          toast={() => undefined}
        />
      </I18nProvider>,
    );
    expect(viewerEn).toContain("Start Watching");
    expect(viewerEn).toContain("Camera and microphone are off.");
    expect(viewerEn).toContain("Paired devices");
    expect(viewerEn).toContain("Audit summary");
    expect(viewerEn).not.toContain("Mulai Pantau");

    const viewerId = renderToStaticMarkup(
      <I18nProvider initialLang="id" kv={null}>
        <ViewerPanel
          session={session}
          client={fakeClient}
          api={fakeApi}
          network={DEFAULT_NETWORK}
          link="online"
          room={room}
          onLeaveRevoked={() => undefined}
          onGoSettings={() => undefined}
          toast={() => undefined}
        />
      </I18nProvider>,
    );
    expect(viewerId).toContain("Mulai Pantau");
    expect(viewerId).toContain("Kamera dan mikrofon sedang mati.");
    expect(viewerId).toContain("Perangkat terpasang");
    expect(viewerId).toContain("Audit ringkas");
  });
});
