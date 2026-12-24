import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { BACKGROUNDS, MODES, PALETTES, contrast, loadCss, over, resolveTokens, tokenRules } from "./contrast.mjs";
import { en } from "../src/i18n/en.ts";

const rules = tokenRules(loadCss());
const combos = MODES.flatMap((mode) => PALETTES.map((palette) => ({ mode, palette, tokens: resolveTokens(rules, palette, mode) })));

/** Every token UI copy is set in, including links, errors and warnings. */
const READABLE_TEXT = ["--text-primary", "--text-secondary", "--text-muted", "--accent", "--danger", "--warn"];

test("every palette x mode resolves the tokens the checks need", () => {
  assert.equal(combos.length, 21);
  for (const { mode, palette, tokens } of combos) {
    for (const key of [...BACKGROUNDS, ...READABLE_TEXT, "--accent-fg", "--danger-fg", "--control-bg", "--control-border"]) {
      assert.ok(tokens[key], `${palette} ${mode.name} has no ${key}`);
    }
  }
});

test("the resolver follows the cascade: palette, light palette and AMOLED overrides", () => {
  const pick = (palette, name) => combos.find((c) => c.palette === palette && c.mode.name === name).tokens;
  assert.equal(pick("OCEAN", "dark")["--bg-elevated"], "#1c2b3a");
  assert.equal(pick("OCEAN", "light")["--bg-elevated"], "#ffffff");
  assert.equal(pick("OCEAN", "amoled")["--bg-canvas"], "#000000");
  assert.equal(pick("GRIMOIRE", "amoled")["--text-secondary"], pick("GRIMOIRE", "dark")["--text-secondary"]);
});

test("readable text meets WCAG AA (4.5:1) on canvas, sidebar, surface, hover and popover backgrounds", () => {
  const failures = [];
  for (const { mode, palette, tokens } of combos) {
    for (const fg of READABLE_TEXT) {
      for (const bg of BACKGROUNDS) {
        const ratio = contrast(tokens[fg], tokens[bg]);
        if (ratio < 4.5) failures.push(`${palette} ${mode.name}: ${fg} on ${bg} is ${ratio.toFixed(2)}:1`);
      }
    }
  }
  assert.deepEqual(failures, []);
});

test("text on filled accent and destructive buttons meets WCAG AA", () => {
  for (const { mode, palette, tokens } of combos) {
    const label = `${palette} ${mode.name}`;
    assert.ok(contrast(tokens["--accent-fg"], tokens["--accent"]) >= 4.5, `${label}: --accent-fg on --accent`);
    assert.ok(contrast(tokens["--danger-fg"], tokens["--danger"]) >= 4.5, `${label}: --danger-fg on --danger`);
  }
});

test("the signed-in dot on the header's website button meets the 3:1 non-text minimum", () => {
  for (const { mode, palette, tokens } of combos) {
    const ratio = contrast(tokens["--accent"], tokens["--bg-canvas"]);
    assert.ok(ratio >= 3, `${palette} ${mode.name}: --accent on --bg-canvas is ${ratio.toFixed(2)}:1`);
  }
});

test("text keeps its hierarchy: primary > secondary > muted on every surface", () => {
  for (const { mode, palette, tokens } of combos) {
    for (const bg of BACKGROUNDS) {
      const [p, s, m] = ["--text-primary", "--text-secondary", "--text-muted"].map((k) => contrast(tokens[k], tokens[bg]));
      assert.ok(p > s && s > m, `${palette} ${mode.name} on ${bg}: ${p.toFixed(2)} / ${s.toFixed(2)} / ${m.toFixed(2)}`);
    }
  }
});

test("text on closed drop-downs and search fields meets WCAG AA, at rest and on hover", () => {
  const failures = [];
  for (const { mode, palette, tokens } of combos) {
    for (const bg of BACKGROUNDS) {
      for (const fill of ["--control-bg", "--control-bg-hover"]) {
        const surface = `rgb(${over(tokens[fill], tokens[bg]).join(", ")})`;
        // Label, chevron and direction icon.
        const onFill = ["--text-primary", "--text-secondary"];
        // The search field's placeholder. It never sits in a popover and keeps its fill on hover.
        if (fill === "--control-bg" && bg !== "--bg-elevated") onFill.push("--text-muted");
        for (const fg of onFill) {
          const ratio = contrast(tokens[fg], surface);
          if (ratio < 4.5) failures.push(`${palette} ${mode.name}: ${fg} on ${fill} over ${bg} is ${ratio.toFixed(2)}:1`);
        }
      }
    }
  }
  assert.deepEqual(failures, []);
});

test("closed drop-downs have a quiet edge: above the card hairline, below a hard outline, stronger on hover", () => {
  for (const { mode, palette, tokens } of combos) {
    for (const bg of ["--bg-canvas", "--bg-surface", "--bg-elevated"]) {
      const label = `${palette} ${mode.name} on ${bg}`;
      const [hairline, rest, hover] = ["--border-hairline", "--control-border", "--control-border-hover"].map((k) =>
        contrast(tokens[k], tokens[bg]),
      );
      assert.ok(rest > hairline, `${label}: --control-border ${rest.toFixed(2)} must be crisper than the hairline ${hairline.toFixed(2)}`);
      assert.ok(rest <= 1.45, `${label}: --control-border ${rest.toFixed(2)} reads as a hard outline`);
      assert.ok(hover > rest, `${label}: the edge must lift on hover`);
    }
  }
});

test("closed drop-downs share the control surface and one chevron", () => {
  const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");
  for (const path of ["src/components/ui/select.tsx", "src/components/SortTrigger.tsx"]) {
    const source = read(path);
    assert.match(source, /controlSurface|variant="control"/, `${path} must use the shared control surface`);
    assert.match(source, /<ChevronDown className=\{controlIndicator\}/, `${path} must use the shared indicator`);
    assert.doesNotMatch(source, /ChevronsUpDown/, `${path} must show a single chevron`);
  }
  const control = read("src/components/ui/control.ts");
  assert.match(control, /"rounded-lg [^"]*font-normal/, "drop-downs are 8px with normal-weight text");
  assert.doesNotMatch(control, /text-faint/, "the drop-down indicator must not use the faint tone");
  assert.match(read("src/components/SearchPill.tsx"), /flex h-8 items-center gap-2 rounded-lg border border-control-border/);
  assert.doesNotMatch(read("src/components/TaskMenu.tsx"), /text-\[var\(--text-muted\)\]|role="dialog"/, "TaskMenu is a Radix popover with readable labels");
});

test("every list's sort menu uses the shared trigger, with the direction as an icon and not in the text", () => {
  const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");
  for (const view of ["BookDetailView", "LibraryView", "NovelUpdatesView"]) {
    assert.match(read(`src/views/${view}.tsx`), /<DropdownMenuTrigger asChild>\s+<SortTrigger\s/, view);
  }
  for (const [key, value] of Object.entries(en)) {
    if (/sort/i.test(key)) assert.doesNotMatch(JSON.stringify(value), /[↑↓]/, key);
  }
});

test("the Locked and rating gold meets WCAG AA on its own soft fill", () => {
  for (const { mode, palette, tokens } of combos) {
    for (const bg of ["--bg-canvas", "--bg-elevated"]) {
      const fill = `rgb(${over(tokens["--premium-gold-soft"], tokens[bg]).join(", ")})`;
      const ratio = contrast(tokens["--premium-gold"], fill);
      assert.ok(ratio >= 4.5, `${palette} ${mode.name}: gold on its fill over ${bg} is ${ratio.toFixed(2)}:1`);
    }
  }
});

test("quiet text on every reading page meets WCAG AA", () => {
  const source = readFileSync(new URL("../src/views/ReaderView.tsx", import.meta.url), "utf8");
  const pages = [...source.matchAll(/^ {2}([A-Z]+): \{\s+bg: "(#\w{6})",\s+fg: "#\w{6}",\s+muted: "(#\w{6})"/gm)];
  assert.equal(pages.length, 4);
  for (const [, name, bg, muted] of pages) assert.ok(contrast(muted, bg) >= 4.5, `${name}: ${contrast(muted, bg).toFixed(2)}:1`);
});
