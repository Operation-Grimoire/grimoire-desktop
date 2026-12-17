import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { BACKGROUNDS, MODES, PALETTES, contrast, loadCss, resolveTokens, tokenRules } from "./contrast.mjs";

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

test("text keeps its hierarchy: primary > secondary > muted on every surface", () => {
  for (const { mode, palette, tokens } of combos) {
    for (const bg of BACKGROUNDS) {
      const [p, s, m] = ["--text-primary", "--text-secondary", "--text-muted"].map((k) => contrast(tokens[k], tokens[bg]));
      assert.ok(p > s && s > m, `${palette} ${mode.name} on ${bg}: ${p.toFixed(2)} / ${s.toFixed(2)} / ${m.toFixed(2)}`);
    }
  }
});

test("closed drop-down triggers stand apart from the card or popover behind them", () => {
  for (const { mode, palette, tokens } of combos) {
    for (const bg of ["--bg-canvas", "--bg-surface", "--bg-elevated"]) {
      const ratio = contrast(tokens["--control-border"], tokens[bg]);
      assert.ok(ratio >= 1.45, `${palette} ${mode.name}: --control-border on ${bg} is ${ratio.toFixed(2)}:1`);
      assert.ok(
        ratio > contrast(tokens["--border-hairline"], tokens[bg]),
        `${palette} ${mode.name}: --control-border must be crisper than the hairline on ${bg}`,
      );
    }
  }
});

test("closed drop-downs share the control surface and a readable indicator", () => {
  const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");
  for (const path of ["src/components/ui/select.tsx", "src/components/SourcePicker.tsx"]) {
    const source = read(path);
    assert.match(source, /controlSurface/, `${path} must use the shared control surface`);
    assert.match(source, /<ChevronsUpDown className=\{controlIndicator\}/, `${path} must use the shared indicator`);
  }
  assert.doesNotMatch(read("src/components/ui/control.ts"), /text-faint/, "the drop-down indicator must not use the faint tone");
  assert.doesNotMatch(read("src/components/TaskMenu.tsx"), /text-\[var\(--text-muted\)\]|role="dialog"/, "TaskMenu is a Radix popover with readable labels");
});
