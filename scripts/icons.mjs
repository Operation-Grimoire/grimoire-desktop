// Regenerates the desktop icons in src-tauri/icons from icon.svg: `npm run icons`.
// The art is drawn in a 1024 space, centered, 772 tall. The viewBox sets how much of the canvas it fills.
import { spawnSync } from "node:child_process";
import { copyFileSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";

const icons = fileURLToPath(new URL("../src-tauri/icons/", import.meta.url));
const tauri = fileURLToPath(new URL("../node_modules/@tauri-apps/cli/tauri.js", import.meta.url));

/** Windows and Linux icons fill the canvas. The file's own viewBox is this one. */
const VIEW_BOX = 'viewBox="102 102 820 820"';
/** macOS icons keep Apple's margin: the art spans about 824 of 1024. */
const MAC_VIEW_BOX = 'viewBox="32 32 960 960"';

const svg = readFileSync(join(icons, "icon.svg"), "utf8");
if (!svg.includes(VIEW_BOX)) throw new Error(`icon.svg must have ${VIEW_BOX}`);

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
  const mac = generate("mac", svg.replace(VIEW_BOX, MAC_VIEW_BOX));

  // The android and ios folders are left alone: the app does not ship them, and they need other margins.
  for (const file of readdirSync(desktop)) {
    if (/\.(png|ico)$/.test(file)) copyFileSync(join(desktop, file), join(icons, file));
  }
  copyFileSync(join(mac, "icon.icns"), join(icons, "icon.icns"));
} finally {
  rmSync(work, { recursive: true, force: true });
}
