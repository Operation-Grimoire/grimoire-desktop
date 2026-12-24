// Regenerates the desktop icons in src-tauri/icons, and the in-app logo in src/assets, from icon.svg: `npm run icons`.
// The art is drawn in a 1024 space, centered, 772 tall, on a navy plate that fills the space.
import { spawnSync } from "node:child_process";
import { copyFileSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { appLogos } from "./logo.mjs";

const icons = fileURLToPath(new URL("../src-tauri/icons/", import.meta.url));
const assets = fileURLToPath(new URL("../src/assets/", import.meta.url));
const tauri = fileURLToPath(new URL("../node_modules/@tauri-apps/cli/tauri.js", import.meta.url));

/** Windows and Linux icons are the plate, edge to edge. The file's own viewBox is this one. */
const VIEW_BOX = 'viewBox="0 0 1024 1024"';
const PLATE = '<rect id="plate" width="1024" height="1024" rx="69"';
/**
 * macOS icons follow Apple's grid: an 824 square, 100 in from each edge, with corners of radius 185.
 * The wider viewBox shrinks the plate to 824 of 1024, and the plate's radius is in the same units.
 */
const MAC_VIEW_BOX = 'viewBox="-124.27 -124.27 1272.54 1272.54"';
const MAC_PLATE = '<rect id="plate" width="1024" height="1024" rx="230"';

const svg = readFileSync(join(icons, "icon.svg"), "utf8");
for (const part of [VIEW_BOX, PLATE]) {
  if (!svg.includes(part)) throw new Error(`icon.svg must have ${part}`);
}

const logos = appLogos(svg);

const work = mkdtempSync(join(tmpdir(), "grimoire-icons-"));
try {
  const generate = (name, source) => {
    const input = join(work, `${name}.svg`);
    const output = join(work, name);
    writeFileSync(input, source);
    const { status, error } = spawnSync(process.execPath, [tauri, "icon", input, "-o", output], { stdio: "inherit" });
    if (status !== 0) throw error ?? new Error(`tauri icon failed for ${name}`);
    return output;
  };

  // Both sets are generated before anything is copied, so a failure leaves the old icons as they were.
  const desktop = generate("desktop", svg);
  const mac = generate("mac", svg.replace(VIEW_BOX, MAC_VIEW_BOX).replace(PLATE, MAC_PLATE));

  // The android and ios folders are left alone: the app does not ship them, and they need other margins.
  for (const file of readdirSync(desktop)) {
    if (/\.(png|ico)$/.test(file)) copyFileSync(join(desktop, file), join(icons, file));
  }
  copyFileSync(join(mac, "icon.icns"), join(icons, "icon.icns"));
  for (const [file, source] of Object.entries(logos)) writeFileSync(join(assets, file), source);
} finally {
  rmSync(work, { recursive: true, force: true });
}
