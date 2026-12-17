import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { test } from "node:test";
import { cn } from "../src/lib/utils.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");
const css = read("src/index.css");

/** `--name: value;` pairs inside the first block that starts with [header]. */
function block(header) {
  const start = css.indexOf(header);
  assert.notEqual(start, -1, `${header} is missing from index.css`);
  const open = css.indexOf("{", start);
  const close = css.indexOf("}", open);
  return Object.fromEntries(
    [...css.slice(open + 1, close).matchAll(/(--[\w-]+)\s*:\s*([^;]+);/g)].map((m) => [m[1], m[2].trim()]),
  );
}

const theme = block("@theme inline");
const dark = block(":root,\n  [data-theme=\"dark\"]");
const light = block("[data-theme=\"light\"] {");
/** What a dark DEFAULT-palette window resolves; App.tsx always sets a data-palette. */
const darkDefault = { ...dark, ...block('[data-palette="DEFAULT"] {') };
const PALETTES = ["DEFAULT", "GRIMOIRE", "OCEAN", "SUNSET", "FOREST", "ROSE", "MIDNIGHT"];

test("cn joins conditionals and lets the later utility win", () => {
  assert.equal(cn("px-2", false && "hidden", null, "px-4"), "px-4");
  assert.equal(cn("bg-secondary", { "bg-primary": true }), "bg-primary");
});

test("cn knows the custom type scale and radius tokens", () => {
  // A size and a color are different groups: both stay.
  assert.equal(cn("text-caption", "text-foreground"), "text-caption text-foreground");
  assert.equal(cn("text-meta", "text-body"), "text-body");
  assert.equal(cn("text-[12px]", "text-title"), "text-title");
  assert.equal(cn("rounded-control", "rounded-surface"), "rounded-surface");
  assert.equal(cn("p-4", "p-page"), "p-page");
  assert.equal(cn("h-8", "h-toolbar"), "h-toolbar");
  assert.equal(cn("shadow-md", "shadow-popover"), "shadow-popover");
  assert.equal(cn("animate-spin", "animate-pop-in"), "animate-pop-in");
});

test("reduced motion also stops the variant-prefixed primitive animations", () => {
  const reduce = css.slice(css.indexOf("@media (prefers-reduced-motion: reduce)"));
  for (const name of ["animate-pop-in", "animate-fade-in", "animate-sheet-in"]) {
    assert.ok(reduce.includes(`[class*="${name}"]`), `${name} is not matched as a substring`);
  }
});

test("every color token reads a Grimoire palette variable, not a stock shadcn color", () => {
  const colors = Object.entries(theme).filter(([k]) => k.startsWith("--color-"));
  assert.ok(colors.length >= 25);
  for (const [name, value] of colors) {
    if (name === "--color-overlay") continue;
    const ref = value.match(/^var\((--[\w-]+)\)$/);
    assert.ok(ref, `${name} should be var(--…), got ${value}`);
    assert.ok(ref[1] in darkDefault, `${name} -> ${ref[1]} is not defined for the dark theme`);
    assert.doesNotMatch(ref[1], /reader/, `${name} must not use reader prose colors`);
  }
});

test("the shadcn names map onto the matching Grimoire roles", () => {
  assert.equal(theme["--color-background"], "var(--bg-canvas)");
  assert.equal(theme["--color-foreground"], "var(--text-primary)");
  assert.equal(theme["--color-popover"], "var(--bg-elevated)");
  assert.equal(theme["--color-primary"], "var(--accent)");
  assert.equal(theme["--color-primary-foreground"], "var(--accent-fg)");
  assert.equal(theme["--color-accent"], "var(--accent)");
  assert.equal(theme["--color-muted-foreground"], "var(--text-secondary)");
  assert.equal(theme["--color-border"], "var(--border-hairline)");
  assert.equal(theme["--color-ring"], "var(--accent)");
  assert.equal(theme["--color-destructive"], "var(--danger)");
});

test("light, dark and every palette define the variables the tokens read", () => {
  const surfaces = ["--bg-canvas", "--bg-surface", "--bg-elevated", "--text-primary", "--text-secondary", "--border-hairline"];
  for (const v of surfaces) {
    assert.ok(v in dark, `dark lacks ${v}`);
    assert.ok(v in light, `light lacks ${v}`);
  }
  for (const p of PALETTES) {
    for (const scope of [`[data-palette="${p}"] {`, `[data-theme="light"][data-palette="${p}"] {`]) {
      const vars = block(scope);
      for (const v of ["--accent", "--accent-strong", "--accent-soft", "--accent-fg"]) {
        assert.ok(v in vars, `${scope} lacks ${v}`);
      }
    }
  }
  assert.ok("--bg-canvas" in block('[data-theme="dark"][data-amoled="true"]'));
});

test("the type scale has exactly five steps, each with a line height", () => {
  const sizes = Object.keys(theme).filter((k) => /^--text-[a-z]+$/.test(k));
  assert.deepEqual(sizes, ["--text-caption", "--text-meta", "--text-body", "--text-title", "--text-display"]);
  for (const s of sizes) assert.ok(`${s}--line-height` in theme, `${s} lacks a line height`);
  for (const r of ["--radius-control", "--radius-surface", "--radius-dialog"]) assert.ok(r in theme);
  for (const s of ["--spacing-toolbar", "--spacing-page", "--spacing-section"]) assert.ok(s in theme);
});

const PRIMITIVES = {
  "alert-dialog": ["AlertDialog", "AlertDialogContent", "AlertDialogTitle", "AlertDialogDescription", "AlertDialogAction", "AlertDialogCancel"],
  badge: ["Badge", "badgeVariants"],
  button: ["Button", "buttonVariants"],
  checkbox: ["Checkbox"],
  collapsible: ["Collapsible", "CollapsibleTrigger", "CollapsibleContent"],
  dialog: ["Dialog", "DialogTrigger", "DialogContent", "DialogHeader", "DialogFooter", "DialogTitle", "DialogDescription", "DialogClose"],
  "dropdown-menu": ["DropdownMenu", "DropdownMenuTrigger", "DropdownMenuContent", "DropdownMenuItem", "DropdownMenuCheckboxItem", "DropdownMenuRadioGroup", "DropdownMenuRadioItem", "DropdownMenuLabel", "DropdownMenuSeparator", "DropdownMenuSub", "DropdownMenuSubTrigger", "DropdownMenuSubContent"],
  "icon-button": ["IconButton"],
  popover: ["Popover", "PopoverTrigger", "PopoverContent", "PopoverAnchor", "PopoverClose"],
  providers: ["UiProviders", "TOOLTIP_DELAY_MS"],
  select: ["Select", "SelectTrigger", "SelectValue", "SelectContent", "SelectItem", "SelectGroup", "SelectLabel", "SelectSeparator"],
  separator: ["Separator"],
  sheet: ["Sheet", "SheetTrigger", "SheetContent", "SheetHeader", "SheetFooter", "SheetTitle", "SheetDescription", "SheetClose"],
  slider: ["Slider"],
  switch: ["Switch"],
  tabs: ["Tabs", "TabsList", "TabsTrigger", "TabsContent"],
  "toggle-group": ["ToggleGroup", "ToggleGroupItem"],
  tooltip: ["Tooltip", "TooltipTrigger", "TooltipContent", "TooltipProvider"],
};

const uiFiles = readdirSync(new URL("../src/components/ui", import.meta.url)).filter((f) => f.endsWith(".tsx"));

test("every starter primitive exists and exports its parts", () => {
  assert.deepEqual(uiFiles.map((f) => f.replace(/\.tsx$/, "")).sort(), Object.keys(PRIMITIVES).sort());
  for (const [file, names] of Object.entries(PRIMITIVES)) {
    const src = read(`src/components/ui/${file}.tsx`);
    const exported = new Set([...src.matchAll(/export (?:function|const) (\w+)/g)].map((m) => m[1]));
    for (const name of names) assert.ok(exported.has(name), `${file}.tsx does not export ${name}`);
  }
});

test("primitives are RTL-safe and don't fall back to native tooltips", () => {
  for (const file of uiFiles) {
    const src = read(`src/components/ui/${file}`);
    // Physical side utilities break mirroring; dialog centering (left-1/2) is direction-neutral.
    const physical = [...src.matchAll(/(?<![\w-])-?(?:ml|mr|pl|pr|left|right|border-l|border-r)-(?!1\/2)[\w[]/g)];
    assert.deepEqual(physical.map((m) => m[0]), [], `${file} uses physical left/right utilities`);
    assert.doesNotMatch(src, /\stitle=\{/, `${file} uses a native title tooltip`);
  }
});

test("focusable controls keep the global focus-visible outline", () => {
  for (const file of ["switch", "checkbox", "toggle-group", "tabs"]) {
    assert.doesNotMatch(read(`src/components/ui/${file}.tsx`), /outline-none/, `${file} hides the focus outline`);
  }
  const select = read("src/components/ui/select.tsx");
  const trigger = select.slice(select.indexOf("export function SelectTrigger"), select.indexOf("export function SelectContent"));
  assert.doesNotMatch(trigger, /outline-none/, "SelectTrigger hides the focus outline");
});

test("boolean inset never renders data-inset=\"false\"", () => {
  const menu = read("src/components/ui/dropdown-menu.tsx");
  assert.doesNotMatch(menu, /data-inset=\{inset\}/);
  assert.equal([...menu.matchAll(/data-inset=\{inset \|\| undefined\}/g)].length, 3);
});

test("the app wraps its tree in UiProviders driven by the i18n direction", () => {
  const providers = read("src/components/ui/providers.tsx");
  assert.match(providers, /<DirectionProvider dir=\{dir\}>/);
  assert.match(providers, /<TooltipProvider delayDuration=\{TOOLTIP_DELAY_MS\}/);
  assert.match(providers, /TOOLTIP_DELAY_MS = 350/);
  assert.match(read("src/App.tsx"), /<UiProviders>\s*<AppShell \/>\s*<\/UiProviders>/);
  assert.match(read("src/i18n/index.tsx"), /dir: isRtlLocale\(htmlLangOf\(state\.locale\)\) \? "rtl" : "ltr"/);
});
