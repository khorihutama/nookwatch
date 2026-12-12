// Renders the PNG app icons from public/icons/icon.svg (the approved Gate 0.5
// favicon). Run with: pnpm icons  (needs Chrome installed).
import { chromium } from "@playwright/test";
import { readFile } from "node:fs/promises";

const svg = await readFile(new URL("../public/icons/icon.svg", import.meta.url), "utf8");
const data = "data:image/svg+xml;base64," + Buffer.from(svg).toString("base64");
const browser = await chromium.launch({ channel: "chrome" });
const page = await browser.newPage();

async function render(size, file, maskable) {
  await page.setViewportSize({ width: size, height: size });
  // Maskable icons keep the mark inside the central 80% safe zone.
  const inner = maskable ? Math.round(size * 0.72) : size;
  await page.setContent(
    `<html><body style="margin:0;background:${maskable ? "#0C1211" : "transparent"};display:grid;place-items:center;width:${size}px;height:${size}px">` +
      `<img src="${data}" width="${inner}" height="${inner}"></body></html>`,
  );
  await page.screenshot({ path: new URL(`../public/icons/${file}`, import.meta.url).pathname.replace(/^\/([A-Z]:)/, "$1"), omitBackground: !maskable });
}

await render(192, "icon-192.png", false);
await render(512, "icon-512.png", false);
await render(512, "icon-maskable-512.png", true);
await browser.close();
console.log("icons written");
