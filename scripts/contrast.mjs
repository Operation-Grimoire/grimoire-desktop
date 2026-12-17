// Resolves the theme tokens in src/index.css for every palette x mode and measures WCAG contrast.
// Shared by contrast.test.mjs; run directly (`node scripts/contrast.mjs`) to print the table.
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

export const PALETTES = ["DEFAULT", "GRIMOIRE", "OCEAN", "SUNSET", "FOREST", "ROSE", "MIDNIGHT"];
/** AMOLED only applies in dark mode, so it is a third mode rather than a flag on light. */
export const MODES = [
  { name: "dark", theme: "dark", amoled: false },
  { name: "light", theme: "light", amoled: false },
  { name: "amoled", theme: "dark", amoled: true },
];

/** The token rules of the `@layer base` block: selector lists made of `:root` and `[data-*]` only. */
export function tokenRules(css) {
  const start = css.indexOf("@layer base");
  if (start < 0) throw new Error("No @layer base block in index.css");
  const rules = [];
  const re = /([^{}]+)\{([^{}]*)\}/g;
  let order = 0;
  for (const m of css.slice(start + "@layer base {".length).matchAll(re)) {
    const selectors = m[1].replace(/\/\*[\s\S]*?\*\//g, "").split(",").map((s) => s.trim());
    if (!selectors.every((s) => /^(:root|(\[data-[a-z]+="[^"]+"\])+)$/.test(s))) continue;
    const decls = {};
    for (const d of m[2].replace(/\/\*[\s\S]*?\*\//g, "").matchAll(/(--[\w-]+)\s*:\s*([^;]+);/g)) decls[d[1]] = d[2].trim();
    for (const selector of selectors) {
      const attrs = Object.fromEntries([...selector.matchAll(/\[data-([a-z]+)="([^"]+)"\]/g)].map((a) => [a[1], a[2]]));
      rules.push({ selector, attrs, specificity: selector === ":root" ? 1 : Object.keys(attrs).length, order: order++, decls });
    }
  }
  return rules;
}

/** The custom properties `<html>` ends up with for one palette and mode, following the cascade. */
export function resolveTokens(rules, palette, mode) {
  const root = { theme: mode.theme, palette, ...(mode.amoled ? { amoled: "true" } : {}) };
  const tokens = {};
  rules
    .filter((r) => Object.entries(r.attrs).every(([k, v]) => root[k] === v))
    .sort((a, b) => a.specificity - b.specificity || a.order - b.order)
    .forEach((r) => Object.assign(tokens, r.decls));
  return tokens;
}

export function parseColor(value) {
  const hex = /^#([0-9a-f]{6})$/i.exec(value);
  if (hex) {
    const n = parseInt(hex[1], 16);
    return [(n >> 16) & 255, (n >> 8) & 255, n & 255, 1];
  }
  const rgba = /^rgba?\(\s*([\d.]+)\s*,\s*([\d.]+)\s*,\s*([\d.]+)\s*(?:,\s*([\d.]+)\s*)?\)$/.exec(value);
  if (rgba) return [+rgba[1], +rgba[2], +rgba[3], rgba[4] === undefined ? 1 : +rgba[4]];
  throw new Error(`Unsupported color: ${value}`);
}

/** A translucent color as painted over an opaque one. */
export function over(fg, bg) {
  const [r, g, b, a] = parseColor(fg);
  const [br, bgg, bb] = parseColor(bg);
  return [r * a + br * (1 - a), g * a + bgg * (1 - a), b * a + bb * (1 - a)];
}

function luminance([r, g, b]) {
  const lin = (c) => ((c /= 255) <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4);
  return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b);
}

/** WCAG 2 contrast ratio of a (possibly translucent) foreground on an opaque background. */
export function contrast(fg, bg) {
  const a = luminance(over(fg, bg));
  const b = luminance(parseColor(bg));
  return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
}

export const BACKGROUNDS = ["--bg-sidebar", "--bg-canvas", "--bg-surface", "--bg-surface-hover", "--bg-elevated"];
export const TEXT = ["--text-primary", "--text-secondary", "--text-muted", "--accent", "--danger", "--warn"];

export function loadCss() {
  return readFileSync(fileURLToPath(new URL("../src/index.css", import.meta.url)), "utf8");
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const rules = tokenRules(loadCss());
  for (const mode of MODES) {
    for (const palette of PALETTES) {
      const t = resolveTokens(rules, palette, mode);
      const row = [...TEXT, "--control-border", "--border-strong"]
        .filter((k) => t[k])
        .map((k) => `${k.replace(/^--(text-)?/, "")} ${Math.min(...BACKGROUNDS.map((bg) => contrast(t[k], t[bg]))).toFixed(2)}`);
      console.log(`${mode.name.padEnd(6)} ${palette.padEnd(8)} min: ${row.join("  ")}`);
    }
  }
}
