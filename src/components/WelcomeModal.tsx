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
import { AppLanguageSelect } from "./AppLanguageSelect";
import { useI18n, type MessageKey } from "../i18n";

const PALETTES: { id: ColorTheme; label: MessageKey; darkDot: string; lightDot: string }[] = [
  { id: "DEFAULT", label: "palette.default", darkDot: "#d0bcff", lightDot: "#6650a4" },
  { id: "GRIMOIRE", label: "palette.grimoire", darkDot: "#7cffb2", lightDot: "#006c44" },
  { id: "OCEAN", label: "palette.ocean", darkDot: "#82cfff", lightDot: "#00658e" },
  { id: "SUNSET", label: "palette.sunset", darkDot: "#ffb59a", lightDot: "#b1400d" },
  { id: "FOREST", label: "palette.forest", darkDot: "#8fd587", lightDot: "#276a2a" },
  { id: "ROSE", label: "palette.rose", darkDot: "#ffb1c5", lightDot: "#b3265d" },
  { id: "MIDNIGHT", label: "palette.midnight", darkDot: "#bbc3ff", lightDot: "#3c4aba" },
];

const THEME_MODES: { id: ThemeMode; label: MessageKey; icon: typeof Sun }[] = [
  { id: "SYSTEM", label: "theme.system", icon: Monitor },
  { id: "LIGHT", label: "theme.light", icon: Sun },
  { id: "DARK", label: "theme.dark", icon: Moon },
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
  const { t } = useI18n();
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
      title={t(ONBOARDING_STEP_TITLES[step])}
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
              {t("onboarding.stepProgress", { current: index + 1, total: ONBOARDING_STEPS.length })}
            </span>
          </div>
          <div className="flex items-center gap-1.5">
            {!last && (
              <button
                type="button"
                onClick={onDismiss}
                className="h-8.5 rounded-full px-3 text-[12.5px] font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
              >
                {t("onboarding.skip")}
              </button>
            )}
            {index > 0 && (
              <button
                type="button"
                onClick={goBack}
                title={t("onboarding.backKey")}
                className="h-8.5 rounded-full border border-[var(--border-strong)] px-3.5 text-[12.5px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--accent)] hover:text-[var(--accent)]"
              >
                {t("common.back")}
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
                {t("onboarding.takeTour")}
              </button>
            )}
            <button
              type="button"
              onClick={goNext}
              title={last ? undefined : t("onboarding.nextKey")}
              className="h-8.5 rounded-full bg-[var(--accent)] px-4 text-[12.5px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90"
            >
              {last ? t("onboarding.startReading") : t("common.next")}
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
  const { t } = useI18n();
  const handleRestoreBackup = async () => {
    if (state.busy) return;
    const selected = await open({
      title: t("onboarding.selectBackup"),
      multiple: false,
      directory: false,
      filters: [{ name: t("backup.fileType"), extensions: ["gz", "json"] }],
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
      title: t("onboarding.importTitle"),
      multiple: false,
      directory: false,
      filters: [{ name: t("onboarding.booksFilter"), extensions: ["epub", "txt"] }],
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
          <div className="text-[14px] font-semibold text-[var(--text-primary)]">{t("onboarding.heroTitle")}</div>
          <p className="mt-0.5 text-[12.5px] leading-snug text-[var(--text-secondary)]">
            {t("onboarding.heroBody")}
          </p>
        </div>
      </div>

      <section className="flex items-center justify-between gap-4 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/55 px-3.5 py-3">
        <div className="min-w-0">
          <div className="text-[13px] font-medium text-[var(--text-primary)]">{t("onboarding.appLanguage")}</div>
          <div className="text-[11.5px] text-[var(--text-secondary)]">{t("onboarding.appLanguageHint")}</div>
        </div>
        <AppLanguageSelect />
      </section>

      <section>
        <div className={`mb-2 ${sectionLabel}`}>{t("onboarding.alreadyUsing")}</div>
        <div className="grid grid-cols-1 gap-2 sm:grid-cols-3">
          <button type="button" disabled={state.busy} onClick={() => void handleRestoreBackup()} className={actionCard}>
            <Download className="h-4 w-4 text-[var(--accent)]" />
            <div className="text-[12.5px] font-semibold text-[var(--text-primary)]">{t("onboarding.restoreBackup")}</div>
            <div className="text-[11.5px] text-[var(--text-secondary)]">{t("onboarding.restoreHint")}</div>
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
            <div className="text-[12.5px] font-semibold text-[var(--text-primary)]">{t("onboarding.addSources")}</div>
            <div className="text-[11.5px] text-[var(--text-secondary)]">{t("onboarding.addSourcesHint")}</div>
          </button>
          <button type="button" disabled={state.busy} onClick={() => void handleImportBook()} className={actionCard}>
            <FileUp className="h-4 w-4 text-[var(--accent)]" />
            <div className="text-[12.5px] font-semibold text-[var(--text-primary)]">{t("onboarding.importBook")}</div>
            <div className="text-[11.5px] text-[var(--text-secondary)]">{t("onboarding.importHint")}</div>
          </button>
        </div>
      </section>

      <p className="text-[11.5px] text-[var(--text-muted)]">
        {t("onboarding.shortcutsBefore")}{" "}
        <kbd className="rounded border border-[var(--border-strong)] px-1 font-mono text-[10.5px]">?</kbd>{" "}
        {t("onboarding.shortcutsAfter")}
      </p>
    </div>
  );
}

function LanguagesStep({ state }: { state: ReaderState }) {
  const { t } = useI18n();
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
        {t("onboarding.languagesHelper")}
      </p>
      <div className="flex items-center justify-between">
        <span className={sectionLabel}>{t("onboarding.contentLanguages")}</span>
        <span className="text-[11.5px] text-[var(--text-muted)]">
          {selected.length === 0 ? t("onboarding.allLanguages") : t("common.selectedCount", { count: selected.length })}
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
          {t("onboarding.allLanguages")}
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
  const { t } = useI18n();
  const [prefs, updatePrefs] = useDesktopPrefs();
  const { appearance } = state;

  return (
    <div className="flex flex-col gap-5">
      <p className="text-[12.5px] leading-snug text-[var(--text-secondary)]">
        {t("onboarding.appearanceHelper")}
      </p>

      <section>
        <div className={`mb-2 ${sectionLabel}`}>{t("onboarding.theme")}</div>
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
              {t(label)}
            </button>
          ))}
        </div>
      </section>

      <section>
        <div className={`mb-2 ${sectionLabel}`}>{t("onboarding.palette")}</div>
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
                <span>{t(p.label)}</span>
                {active && <Check className="h-3 w-3" />}
              </button>
            );
          })}
        </div>
      </section>

      <div className="flex items-center justify-between gap-4 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/55 px-3.5 py-3">
        <div>
          <div className="text-[13px] font-medium text-[var(--text-primary)]">{t("onboarding.pureBlack")}</div>
          <div className="text-[11.5px] text-[var(--text-secondary)]">{t("onboarding.pureBlackHint")}</div>
        </div>
        <ToggleSwitch
          label={t("onboarding.pureBlack")}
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
          <div className="truncate text-[13px] font-semibold text-[var(--text-primary)]">{t("onboarding.previewTitle")}</div>
          <div className="text-[11.5px] text-[var(--text-secondary)]">{t("onboarding.previewMeta")}</div>
        </div>
        <span className="rounded-full bg-[var(--accent)] px-3 py-1 text-[11.5px] font-medium text-[var(--accent-fg)]">
          {t("onboarding.previewResume")}
        </span>

      </div>
    </div>
  );
}
