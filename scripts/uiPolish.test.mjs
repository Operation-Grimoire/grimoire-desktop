import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { test } from "node:test";
import { en } from "../src/i18n/en.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

const NEW_KEYS = [
  "nav.groupRead",
  "nav.groupDiscover",
  "nav.onlineTitle",
  "library.viewMode",
  "library.moreActions",
  "settings.sections",
];

test("the new navigation, library and settings strings exist and are translated everywhere", () => {
  for (const key of NEW_KEYS) assert.ok(key in en, `${key} is not in en.ts`);
  const locales = readdirSync(new URL("../src/i18n/locales", import.meta.url)).filter((f) => f.endsWith(".json"));
  assert.equal(locales.length, 18);
  for (const file of locales) {
    const catalog = JSON.parse(read(`src/i18n/locales/${file}`));
    const missing = NEW_KEYS.filter((k) => !catalog[k]?.trim());
    assert.deepEqual(missing, [], `${file} is missing strings`);
  }
});

/** Files whose native controls moved onto the Radix primitives. */
const NO_NATIVE_SELECT = [
  "src/views/LibraryView.tsx",
  "src/views/SettingsView.tsx",
  "src/components/AppLanguageSelect.tsx",
  "src/components/VoiceSelect.tsx",
  "src/components/ReadAloudSection.tsx",
  "src/components/BackupSection.tsx",
];

test("Library and Settings use the themed Select instead of a native <select>", () => {
  for (const file of NO_NATIVE_SELECT) assert.doesNotMatch(read(file), /<select\b/, `${file} still renders <select>`);
  const select = read("src/components/OptionSelect.tsx");
  assert.match(select, /from "@\/components\/ui\/select"/);
  // Radix Select refuses an empty value, so "" must be mapped to a stand-in and back.
  assert.match(select, /value === "" \? EMPTY : value/);
  assert.match(select, /value === EMPTY \? "" : value/);
});

test("switches and dialogs run on the Radix primitives with their caller props unchanged", () => {
  assert.match(read("src/components/ToggleSwitch.tsx"), /<Switch aria-label=\{label\} checked=\{checked\} onCheckedChange=\{onChange\}/);
  const modal = read("src/components/ModalDialog.tsx");
  assert.match(modal, /@radix-ui\/react-dialog/);
  assert.match(modal, /title: string;\s+onClose: \(\) => void;\s+children: ReactNode;\s+footer\?: ReactNode;\s+widthClass\?: string;/);
  const confirm = read("src/components/ConfirmDialog.tsx");
  assert.match(confirm, /from "@\/components\/ui\/alert-dialog"/);
  for (const prop of ["title", "message", "confirmLabel", "onConfirm", "onCancel", "tone", "extraAction"]) {
    assert.match(confirm, new RegExp(`\\b${prop}\\??:`), `ConfirmDialog lost ${prop}`);
  }
});

test("the sidebar groups navigation and pins Settings with the session switches", () => {
  const sidebar = read("src/components/Sidebar.tsx");
  const order = ["nav.groupRead", '"LIBRARY"', '"UPDATES"', '"HISTORY"', '"DOWNLOADS"', "nav.groupDiscover", '"BROWSE"', '"NOVEL_UPDATES"', '"EXTENSIONS"', '"SETTINGS"']
    .map((needle) => sidebar.indexOf(`onNavigate(${needle})`) >= 0 ? sidebar.indexOf(`onNavigate(${needle})`) : sidebar.indexOf(needle));
  assert.ok(order.every((i) => i >= 0), "a sidebar entry is missing");
  assert.deepEqual([...order].sort((a, b) => a - b), order, "sidebar entries are out of order");
  // Two groups, both named: an unnamed one left a stray gap (or divider, when compact) at the end.
  assert.equal([...sidebar.matchAll(/<NavGroup label=/g)].length, 2);
  assert.equal([...sidebar.matchAll(/<NavGroup\b/g)].length, 2);
  assert.match(sidebar, /\{state\.downloadQueue && \(\s+<SidebarItem\s+icon=\{Download\}/);
  assert.match(sidebar, /tourId="incognito"/);
  assert.match(sidebar, /tourId="offline"/);
  assert.doesNotMatch(sidebar, /\stitle=\{/, "sidebar still uses native title tooltips");
});

test("the header has fixed slots and Settings is a two-pane layout", () => {
  const header = read("src/components/HeaderBar.tsx");
  for (const slot of ["title", "search", "actions", "overflow"]) assert.match(header, new RegExp(`\\b${slot}\\?: ReactNode`));
  const settings = read("src/views/SettingsView.tsx");
  assert.match(settings, /<Tabs\s+orientation="vertical"/);
  const nav = settings.slice(settings.indexOf("const SETTINGS_SECTIONS"), settings.indexOf("let lastSection"));
  const ids = [...nav.matchAll(/\{ id: "(\w+)", label:/g)].map((m) => m[1]);
  assert.deepEqual(ids, ["account", "appearance", "reader", "readAloud", "library", "backup", "privacy", "github", "network", "storage", "tours", "about"]);
});

test("touched shell files use logical sides so RTL mirrors", () => {
  const files = [
    "src/components/Sidebar.tsx",
    "src/components/HeaderBar.tsx",
    "src/components/SettingRow.tsx",
    "src/components/OptionSelect.tsx",
    "src/components/ModalDialog.tsx",
    "src/components/ConfirmDialog.tsx",
    "src/components/SourceWebMenu.tsx",
    "src/components/HiddenShelves.tsx",
    "src/views/LibraryView.tsx",
    "src/views/SettingsView.tsx",
  ];
  for (const file of files) {
    const physical = [...read(file).matchAll(/(?<![\w-])-?(?:ml|mr|pl|pr|left|right|border-l|border-r|rounded-l|rounded-r)-(?!1\/2|0 right-0)[\w[.]+|\btext-(?:left|right)\b/g)];
    assert.deepEqual(physical.map((m) => m[0]), [], `${file} uses physical left/right utilities`);
  }
});

test("Escape in an open menu or select never also navigates back", () => {
  assert.match(read("src/App.tsx"), /OVERLAY_SELECTOR = '\[role="dialog"\], \[role="alertdialog"\], \[role="menu"\], \[role="listbox"\], dialog\[open\]'/);
});

test("a field inside ModalDialog can claim the first Escape before the dialog closes", () => {
  const modal = read("src/components/ModalDialog.tsx");
  // Radix's document-level Escape is turned off; the panel's bubbling handler closes instead.
  assert.match(modal, /onEscapeKeyDown=\{\(e\) => e\.preventDefault\(\)\}/);
  assert.match(modal, /if \(e\.key !== "Escape" \|\| e\.isPropagationStopped\(\)\) return;/);
  assert.match(modal, /panelRef\.current\?\.contains\(e\.target\)/);
  // SourceSettingsDialog relies on this: its field claims the first Escape to drop an unsaved edit.
  const settings = read("src/components/SourceSettingsDialog.tsx");
  const handler = settings.indexOf('e.key === "Escape" && draft !== undefined');
  assert.ok(handler > 0, "the source settings field no longer handles Escape on a dirty draft");
  const body = settings.slice(handler, settings.indexOf("}", handler));
  assert.match(body, /e\.stopPropagation\(\)/, "the field must stop Escape from reaching the dialog");
  assert.match(body, /onRevert\(\)/, "the field must drop the edit on Escape");
});

test("the Library tour's filter step still finds both Sort and Filters", () => {
  const library = read("src/views/LibraryView.tsx");
  const start = library.indexOf('<span data-tour="library-filter"');
  assert.ok(start > 0, "library-filter target missing");
  // Walk to the matching </span>, counting nested spans.
  const tags = /<span\b|<\/span>/g;
  tags.lastIndex = start;
  let depth = 0;
  let end = -1;
  for (let m; (m = tags.exec(library)); ) {
    depth += m[0] === "</span>" ? -1 : 1;
    if (depth === 0) {
      end = m.index;
      break;
    }
  }
  assert.ok(end > start, "library-filter target is never closed");
  const wrapped = library.slice(start, end);
  assert.match(wrapped, /<DropdownMenuTrigger[\s\S]*library\.sortBy/, "the Sort menu is outside the tour target");
  assert.match(wrapped, /<PopoverTrigger[\s\S]*t\("library\.filters"\)/, "the Filters popover is outside the tour target");
});

test("an account switch opens Settings on Account & sync, where its dialog lives", () => {
  assert.match(read("src/views/SettingsView.tsx"), /if \(mismatchId\) setActiveSection\("account"\);/);
});
