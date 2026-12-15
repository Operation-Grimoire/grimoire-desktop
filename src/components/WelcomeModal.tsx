import { open } from "@tauri-apps/plugin-dialog";
import { BookOpen, Check, Compass, Download, FileUp, Monitor, Moon, Puzzle, Sun } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import type { ColorTheme, ReaderState, ThemeMode } from "../api/types";
import { rpc } from "../api/client";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { languageLabel } from "../utils/extensionFilters";
import {
  ONBOARDING_STEPS,
  ONBOARDING_STEP_TITLES,
  isLastOnboardingStep,
  nextOnboardingMove,
  onboardingLanguages,
  previousOnboardingIndex,
  toggleOnboardingLanguage,
} from "../utils/onboarding";
import { startGuidedTour } from "./GuidedTour";
import { ModalDialog } from "./ModalDialog";
import { ToggleSwitch } from "./ToggleSwitch";

const PALETTES: { id: ColorTheme; label: string; darkDot: string; lightDot: string }[] = [
  { id: "DEFAULT", label: "Default", darkDot: "#d0bcff", lightDot: "#6650a4" },
  { id: "GRIMOIRE", label: "Grimoire", darkDot: "#7cffb2", lightDot: "#006c44" },
  { id: "OCEAN", label: "Ocean", darkDot: "#82cfff", lightDot: "#00658e" },
  { id: "SUNSET", label: "Sunset", darkDot: "#ffb59a", lightDot: "#b1400d" },
  { id: "FOREST", label: "Forest", darkDot: "#8fd587", lightDot: "#276a2a" },
  { id: "ROSE", label: "Rose", darkDot: "#ffb1c5", lightDot: "#b3265d" },
  { id: "MIDNIGHT", label: "Midnight", darkDot: "#bbc3ff", lightDot: "#3c4aba" },
];

const THEME_MODES: { id: ThemeMode; label: string; icon: typeof Sun }[] = [
  { id: "SYSTEM", label: "System", icon: Monitor },
  { id: "LIGHT", label: "Light", icon: Sun },
  { id: "DARK", label: "Dark", icon: Moon },
];

export function WelcomeModal({
  state,
  resolvedDark,
  onDismiss,
}: {
  state: ReaderState;
  resolvedDark: boolean;
  /** Ends onboarding for good, whether finished or skipped. */
  onDismiss: () => void;
}) {
  const [index, setIndex] = useState(0);
  const step = ONBOARDING_STEPS[index];
  const last = isLastOnboardingStep(index);
  const stepRef = useRef<HTMLDivElement>(null);
  const firstRender = useRef(true);

  const goNext = () => {
    const move = nextOnboardingMove(index);
    if (move.kind === "finish") onDismiss();
    else setIndex(move.index);
  };
  const goBack = () => setIndex(previousOnboardingIndex(index));

  // Each step announces itself and takes focus, so keyboard users start at its top.
  useEffect(() => {
    if (firstRender.current) {
      firstRender.current = false;
      return;
    }
    stepRef.current?.focus({ preventScroll: true });
  }, [index]);

  // Alt+Arrow keys step through the flow without leaving the keyboard.
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (!e.altKey || e.ctrlKey || e.metaKey) return;
      if (!(e.target instanceof Node) || !document.querySelector("[data-onboarding]")?.contains(e.target)) return;
      if (e.key === "ArrowRight") {
        e.preventDefault();
        goNext();
      } else if (e.key === "ArrowLeft") {
        e.preventDefault();
        goBack();
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  });

  return (
    <ModalDialog
      title={ONBOARDING_STEP_TITLES[step]}
      onClose={onDismiss}
      widthClass="w-[560px] max-w-[calc(100vw-32px)]"
      dataAttributes={{ "data-onboarding": step }}
      footer={
        <>
          <div className="flex items-center gap-3">
            <div className="flex items-center gap-1" aria-hidden="true">
              {ONBOARDING_STEPS.map((id, i) => (
                <span
                  key={id}
                  className={`h-1.5 rounded-full transition-all ${
                    i === index ? "w-4 bg-[var(--accent)]" : "w-1.5 bg-[var(--border-strong)]"
                  }`}
                />
              ))}
            </div>
            <span className="text-[11.5px] text-[var(--text-muted)] tabular-nums">
              Step {index + 1} of {ONBOARDING_STEPS.length}
            </span>
          </div>
          <div className="flex items-center gap-1.5">
            {!last && (
              <button
                type="button"
                onClick={onDismiss}
                className="h-8.5 rounded-full px-3 text-[12.5px] font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
              >
                Skip
              </button>
            )}
            {index > 0 && (
              <button
                type="button"
                onClick={goBack}
                title="Back (Alt+←)"
                className="h-8.5 rounded-full border border-[var(--border-strong)] px-3.5 text-[12.5px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--accent)] hover:text-[var(--accent)]"
              >
                Back
              </button>
            )}
            {last && (
              <button
                type="button"
                onClick={() => {
                  onDismiss();
                  startGuidedTour("welcome");
                }}
                className="h-8.5 rounded-full border border-[var(--border-strong)] px-3.5 text-[12.5px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--accent)] hover:text-[var(--accent)]"
              >
                Take a quick tour
              </button>
            )}
            <button
              type="button"
              onClick={goNext}
              title={last ? undefined : "Next (Alt+→)"}
              className="h-8.5 rounded-full bg-[var(--accent)] px-4 text-[12.5px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90"
            >
              {last ? "Start reading" : "Next"}
            </button>
          </div>
        </>
      }
    >
      <div ref={stepRef} tabIndex={-1} aria-live="polite" className="outline-none">
        {step === "welcome" && <WelcomeStep state={state} onDismiss={onDismiss} />}
        {step === "languages" && <LanguagesStep state={state} />}
        {step === "appearance" && <AppearanceStep state={state} resolvedDark={resolvedDark} />}
      </div>
    </ModalDialog>
  );
}

const sectionLabel = "text-[11.5px] font-semibold uppercase tracking-wider text-[var(--text-muted)]";
const actionCard =
  "flex flex-col items-start gap-1.5 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/55 p-3 text-left transition-colors hover:border-[var(--accent)]/60 hover:bg-[var(--bg-surface-hover)] disabled:opacity-45";

function WelcomeStep({ state, onDismiss }: { state: ReaderState; onDismiss: () => void }) {
  const handleRestoreBackup = async () => {
    if (state.busy) return;
    const selected = await open({
      title: "Select Grimoire backup",
      multiple: false,
      directory: false,
      filters: [{ name: "Grimoire backup", extensions: ["gz", "json"] }],
    });
    if (typeof selected === "string" && selected) {
      onDismiss();
      void rpc("showSettings")
        .then(() => rpc("prepareRestore", { path: selected }))
        .catch(() => {});
    }
  };

  const handleImportBook = async () => {
    if (state.busy) return;
    const selected = await open({
      title: "Import EPUB or TXT",
      multiple: false,
      directory: false,
      filters: [{ name: "Books", extensions: ["epub", "txt"] }],
    });
    if (typeof selected === "string" && selected) {
      onDismiss();
      void rpc("prepareBookImport", { path: selected }).catch(() => {});
    }
  };

  return (
    <div className="flex flex-col gap-5">
      <div className="flex items-center gap-3.5 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/55 p-3.5">
        <div className="flex h-11 w-11 shrink-0 items-center justify-center rounded-xl bg-[var(--accent-soft)] text-[var(--accent)]">
          <BookOpen className="h-5 w-5" />
        </div>
        <div>
          <div className="text-[14px] font-semibold text-[var(--text-primary)]">Your local-first novel library</div>
          <p className="mt-0.5 text-[12.5px] leading-snug text-[var(--text-secondary)]">
            Read web novels from community extensions, import local EPUB &amp; TXT books, and listen with built-in
            read-aloud. Two quick choices next: the languages you read and how Grimoire looks.
          </p>
        </div>
      </div>

      <section>
        <div className={`mb-2 ${sectionLabel}`}>Already using Grimoire?</div>
        <div className="grid grid-cols-1 gap-2 sm:grid-cols-3">
          <button type="button" disabled={state.busy} onClick={() => void handleRestoreBackup()} className={actionCard}>
            <Download className="h-4 w-4 text-[var(--accent)]" />
            <div className="text-[12.5px] font-semibold text-[var(--text-primary)]">Restore backup</div>
            <div className="text-[11.5px] text-[var(--text-secondary)]">Bring your library over from Android</div>
          </button>
          <button
            type="button"
            disabled={state.busy}
            onClick={() => {
              if (state.busy) return;
              onDismiss();
              void rpc("showExtensions").catch(() => {});
            }}
            className={actionCard}
          >
            <Puzzle className="h-4 w-4 text-[var(--accent)]" />
            <div className="text-[12.5px] font-semibold text-[var(--text-primary)]">Add sources</div>
            <div className="text-[11.5px] text-[var(--text-secondary)]">Install extensions from repositories</div>
          </button>
          <button type="button" disabled={state.busy} onClick={() => void handleImportBook()} className={actionCard}>
            <FileUp className="h-4 w-4 text-[var(--accent)]" />
            <div className="text-[12.5px] font-semibold text-[var(--text-primary)]">Import EPUB/TXT</div>
            <div className="text-[11.5px] text-[var(--text-secondary)]">Read local books offline</div>
          </button>
        </div>
      </section>

      <p className="text-[11.5px] text-[var(--text-muted)]">
        Press <kbd className="rounded border border-[var(--border-strong)] px-1 font-mono text-[10.5px]">?</kbd> from
        the main screen for keyboard shortcuts.
      </p>
    </div>
  );
}

function LanguagesStep({ state }: { state: ReaderState }) {
  const [prefs, updatePrefs] = useDesktopPrefs();
  const selected = prefs.contentLanguages;
  const languages = onboardingLanguages(
    state.extensionRows.map((row) => row.lang),
    selected,
  );

  const chip = (active: boolean) =>
    `inline-flex h-8 items-center gap-1.5 rounded-full border px-3 text-[12px] font-medium transition-colors ${
      active
        ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
        : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
    }`;

  return (
    <div className="flex flex-col gap-3">
      <p className="text-[12.5px] leading-snug text-[var(--text-secondary)]">
        Extensions and Browse are filtered to these. Leave everything unticked to show every language. Multi-language
        sources always show, and you can change this later from the Extensions filter.
      </p>
      <div className="flex items-center justify-between">
        <span className={sectionLabel}>Content languages</span>
        <span className="text-[11.5px] text-[var(--text-muted)]">
          {selected.length === 0 ? "All languages" : `${selected.length} selected`}
        </span>
      </div>
      <div className="flex max-h-[260px] flex-wrap gap-1.5 overflow-y-auto pr-1">
        <button
          type="button"
          aria-pressed={selected.length === 0}
          onClick={() => updatePrefs({ contentLanguages: [] })}
          className={chip(selected.length === 0)}
        >
          {selected.length === 0 && <Check className="h-3 w-3" />}
          All languages
        </button>
        {languages.map((code) => {
          const active = selected.includes(code);
          return (
            <button
              key={code}
              type="button"
              aria-pressed={active}
              onClick={() => updatePrefs({ contentLanguages: toggleOnboardingLanguage(selected, code) })}
              className={chip(active)}
            >
              {active && <Check className="h-3 w-3" />}
              {languageLabel(code)}
            </button>
          );
        })}
      </div>
    </div>
  );
}

function AppearanceStep({ state, resolvedDark }: { state: ReaderState; resolvedDark: boolean }) {
  const [prefs, updatePrefs] = useDesktopPrefs();
  const { appearance } = state;

  return (
    <div className="flex flex-col gap-5">
      <p className="text-[12.5px] leading-snug text-[var(--text-secondary)]">
        Choose light or dark mode and your favourite palette. You can change this anytime in Settings.
      </p>

      <section>
        <div className={`mb-2 ${sectionLabel}`}>Theme</div>
        <div className="inline-flex rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-0.5">
          {THEME_MODES.map(({ id, label, icon: Icon }) => (
            <button
              key={id}
              type="button"
              aria-pressed={appearance.themeMode === id}
              onClick={() => void rpc("setThemeMode", { themeMode: id }).catch(() => {})}
              className={`inline-flex h-8 items-center gap-1.5 rounded-md px-3 text-[12px] font-medium transition-colors ${
                appearance.themeMode === id
                  ? "bg-[var(--bg-elevated)] text-[var(--accent)] shadow-xs"
                  : "text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
              }`}
            >
              <Icon className="h-3.5 w-3.5" />
              {label}
            </button>
          ))}
        </div>
      </section>

      <section>
        <div className={`mb-2 ${sectionLabel}`}>Palette</div>
        <div className="flex flex-wrap gap-1.5">
          {PALETTES.map((p) => {
            const active = appearance.colorTheme === p.id;
            return (
              <button
                key={p.id}
                type="button"
                aria-pressed={active}
                onClick={() => void rpc("setColorTheme", { colorTheme: p.id }).catch(() => {})}
                className={`inline-flex h-8 items-center gap-2 rounded-full border px-3 text-[12px] font-medium transition-colors ${
                  active
                    ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
                    : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                }`}
              >
                <span className="h-3 w-3 rounded-full" style={{ backgroundColor: resolvedDark ? p.darkDot : p.lightDot }} />
                <span>{p.label}</span>
                {active && <Check className="h-3 w-3" />}
              </button>
            );
          })}
        </div>
      </section>

      <div className="flex items-center justify-between gap-4 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/55 px-3.5 py-3">
        <div>
          <div className="text-[13px] font-medium text-[var(--text-primary)]">Pure black dark mode</div>
          <div className="text-[11.5px] text-[var(--text-secondary)]">True black surfaces while in dark mode.</div>
        </div>
        <ToggleSwitch
          label="Pure black dark mode"
          checked={prefs.amoledBlack}
          onChange={(amoledBlack) => updatePrefs({ amoledBlack })}
        />
      </div>

      {/* A small preview, so the choice is judged on something that looks like the app. */}
      <div
        aria-hidden="true"
        className="flex items-center gap-3 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-canvas)] p-3"
      >
        <div className="flex h-14 w-10 shrink-0 items-center justify-center rounded-md bg-[var(--accent-soft)] text-[var(--accent)]">
          <Compass className="h-4 w-4" />
        </div>
        <div className="min-w-0 flex-1">
          <div className="truncate text-[13px] font-semibold text-[var(--text-primary)]">Chronicles of the Astral Archive</div>
          <div className="text-[11.5px] text-[var(--text-secondary)]">Chapter 42 of 64 · Reading</div>
        </div>
        <span className="rounded-full bg-[var(--accent)] px-3 py-1 text-[11.5px] font-medium text-[var(--accent-fg)]">
          Resume
        </span>
      </div>
    </div>
  );
}
