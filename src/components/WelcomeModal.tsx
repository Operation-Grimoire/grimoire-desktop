import { open } from "@tauri-apps/plugin-dialog";
import { ChevronRight, Cloud } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import type { ColorTheme, ReaderState, ThemeMode } from "../api/types";
import { cloudError, cloudStatus } from "../utils/cloudAccount";
import { rpc } from "../api/client";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { languageLabel, toggleContentLanguage } from "../utils/extensionFilters";
import {
  ONBOARDING_STEPS,
  ONBOARDING_STEP_TITLES,
  isLastOnboardingStep,
  nextOnboardingMove,
  onboardingLanguages,
  previousOnboardingIndex,
} from "../utils/onboarding";
import { startGuidedTour } from "./GuidedTour";
import { AppLogo } from "./AppLogo";
import { ModalDialog } from "./ModalDialog";
import { FilterChip } from "./FilterChip";
import { InfoTip } from "./InfoTip";
import { SettingRow, SwitchRow } from "./SettingRow";
import { AppLanguageSelect } from "./AppLanguageSelect";
import { useI18n, type MessageKey } from "../i18n";
import { Button } from "@/components/ui/button";
import { ToggleGroup, ToggleGroupItem } from "@/components/ui/toggle-group";

const PALETTES: { id: ColorTheme; label: MessageKey; darkDot: string; lightDot: string }[] = [
  { id: "DEFAULT", label: "palette.default", darkDot: "#d0bcff", lightDot: "#6650a4" },
  { id: "GRIMOIRE", label: "palette.grimoire", darkDot: "#7cffb2", lightDot: "#006c44" },
  { id: "OCEAN", label: "palette.ocean", darkDot: "#82cfff", lightDot: "#00658e" },
  { id: "SUNSET", label: "palette.sunset", darkDot: "#ffb59a", lightDot: "#b1400d" },
  { id: "FOREST", label: "palette.forest", darkDot: "#8fd587", lightDot: "#276a2a" },
  { id: "ROSE", label: "palette.rose", darkDot: "#ffb1c5", lightDot: "#b3265d" },
  { id: "MIDNIGHT", label: "palette.midnight", darkDot: "#bbc3ff", lightDot: "#3c4aba" },
];

const THEME_MODES: { id: ThemeMode; label: MessageKey }[] = [
  { id: "SYSTEM", label: "theme.system" },
  { id: "LIGHT", label: "theme.light" },
  { id: "DARK", label: "theme.dark" },
];

export function WelcomeModal({
  state,
  resolvedDark,
  online,
  onOfferShown,
  onAccount,
  onDismiss: finish,
}: {
  state: ReaderState;
  resolvedDark: boolean;
  online: boolean;
  onOfferShown: () => void;
  onAccount: () => void;
  /** Ends onboarding for good, whether finished or skipped. */
  onDismiss: (offered: boolean) => void;
}) {
  const { t } = useI18n();
  const [index, setIndex] = useState(0);
  const step = ONBOARDING_STEPS[index];
  const last = isLastOnboardingStep(index);
  const offered = useRef(false);
  const onDismiss = () => finish(offered.current);
  useEffect(() => {
    if (step === "welcome" && state.cloud && !offered.current) {
      offered.current = true;
      onOfferShown();
    }
  }, [step, state.cloud, onOfferShown]);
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
      leading={step === "welcome" && <AppLogo size="md" />}
      onClose={onDismiss}
      widthClass="w-[560px] max-w-[calc(100vw-32px)]"
      dataAttributes={{ "data-onboarding": step }}
      footer={
        <>
          <span className="text-meta text-muted-foreground tabular-nums">
            {t("onboarding.stepProgress", { current: index + 1, total: ONBOARDING_STEPS.length })}
          </span>
          <div className="flex items-center gap-2">
            {index > 0 && <Button onClick={goBack}>{t("common.back")}</Button>}
            {last && (
              <Button
                onClick={() => {
                  onDismiss();
                  startGuidedTour("welcome");
                }}
              >
                {t("onboarding.takeTour")}
              </Button>
            )}
            <Button variant="primary" onClick={goNext}>
              {last ? t("onboarding.startReading") : t("common.next")}
            </Button>
          </div>
        </>
      }
    >
      <div ref={stepRef} tabIndex={-1} aria-live="polite" className="outline-none">
        {step === "welcome" && <WelcomeStep state={state} online={online} onAccount={onAccount} onDismiss={onDismiss} />}
        {step === "languages" && <LanguagesStep state={state} />}
        {step === "appearance" && <AppearanceStep state={state} resolvedDark={resolvedDark} />}
      </div>
    </ModalDialog>
  );
}

function WelcomeStep({ state, online, onAccount, onDismiss }: {
  state: ReaderState;
  online: boolean;
  onAccount: () => void;
  onDismiss: () => void;
}) {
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
    <>
      <SettingRow title={t("onboarding.appLanguage")}>
        <AppLanguageSelect />
      </SettingRow>
      <section className="my-3 rounded-lg border border-border px-3 py-2">
        <h3 className="mb-1 text-body font-semibold">{t("onboarding.returning")}</h3>
        {state.cloud && <SetupCloud state={state} online={online} onAccount={onAccount} />}
        <ActionRow
          title={t("onboarding.restoreBackup")}
          detail={t("onboarding.restoreHint")}
          disabled={state.busy || state.cloud?.signingIn === true}
          onClick={() => void handleRestoreBackup()}
        />
      </section>
      <div>
        <ActionRow
          title={t("onboarding.addSources")}
          detail={t("onboarding.addSourcesHint")}
          disabled={state.busy}
          onClick={() => {
            onDismiss();
            void rpc("showExtensions").catch(() => {});
          }}
        />
        <ActionRow
          title={t("onboarding.importBook")}
          detail={t("onboarding.importHint")}
          disabled={state.busy}
          onClick={() => void handleImportBook()}
        />
      </div>
    </>
  );
}

/** Keep navigation available during browser auth. Account choices belong to Settings. */
export function SetupCloud({ state, online, onAccount }: {
  state: ReaderState;
  online: boolean;
  onAccount: () => void;
}) {
  const { t, lang } = useI18n();
  const [pending, setPending] = useState(false);
  const [failed, setFailed] = useState(false);
  const account = state.cloud;
  if (!account) return null;
  const { loading, signingIn, email, error, accountMismatch } = account;
  const manage = !signingIn && (accountMismatch || email || error === "restore" || error === "clear");
  const detail = failed && !email && !signingIn ? t("cloud.failed")
    : error && !signingIn ? t(cloudError(error))
    : !online && !loading && !signingIn ? t("nav.offline")
    : email && !accountMismatch ? email : cloudStatus(account, !online, lang, t);
  const act = async () => {
    if (manage) return onAccount();
    setPending(true);
    setFailed(false);
    try {
      await rpc(signingIn ? "cancelCloudSignIn" : "startCloudSignIn");
    } catch {
      setFailed(true);
    } finally {
      setPending(false);
    }
  };
  return (
    <div className="flex items-center gap-3 border-b border-border py-2">
      <Cloud aria-hidden className="size-5 shrink-0 text-accent" />
      <div className="min-w-0 flex-1">
        <div className="text-body font-medium">Grimoire Cloud</div>
        <div role="status" className="wrap-anywhere text-meta text-muted-foreground">{detail}</div>
      </div>
      <Button disabled={pending || loading || state.busy || (!online && !manage && !signingIn)} onClick={() => void act()}>
        {t(signingIn ? "common.cancel" : accountMismatch ? "cloud.chooseSync" : manage ? "cloud.title" : "cloud.signIn")}
      </Button>
    </div>
  );
}

function ActionRow({
  title,
  detail,
  disabled,
  onClick,
}: {
  title: string;
  detail: string;
  disabled: boolean;
  onClick: () => void;
}) {
  return (
    <button
      type="button"
      disabled={disabled}
      onClick={onClick}
      className="-mx-3 flex w-[calc(100%+1.5rem)] cursor-default items-center gap-3 rounded-control px-3 py-2 text-start transition-colors hover:bg-highlight disabled:opacity-50"
    >
      <span className="min-w-0 flex-1">
        <span className="block text-body font-medium text-foreground">{title}</span>
        <span className="block text-meta text-muted-foreground">{detail}</span>
      </span>
      <ChevronRight className="size-4 shrink-0 text-faint rtl:-scale-x-100" />
    </button>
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

  return (
    <>
      <h3 className="flex items-center gap-1 text-body font-medium text-foreground">
        {t("onboarding.contentLanguages")}
        <InfoTip text={t("onboarding.languagesHelper")} />
      </h3>
      <div className="mt-2 flex max-h-[260px] flex-wrap gap-1.5 overflow-y-auto">
        <FilterChip
          label={t("onboarding.allLanguages")}
          state={selected.length === 0}
          onClick={() => updatePrefs({ contentLanguages: [] })}
        />
        {languages.map((code) => (
          <FilterChip
            key={code}
            label={languageLabel(code)}
            state={selected.includes(code)}
            onClick={() => updatePrefs({ contentLanguages: toggleContentLanguage(selected, code) })}
          />
        ))}
      </div>
    </>
  );
}

function AppearanceStep({ state, resolvedDark }: { state: ReaderState; resolvedDark: boolean }) {
  const { t } = useI18n();
  const [prefs, updatePrefs] = useDesktopPrefs();
  const { appearance } = state;

  return (
    <>
      <SettingRow title={t("onboarding.theme")}>
        <ToggleGroup
          type="single"
          aria-label={t("onboarding.theme")}
          value={appearance.themeMode}
          onValueChange={(themeMode) => themeMode && void rpc("setThemeMode", { themeMode }).catch(() => {})}
        >
          {THEME_MODES.map(({ id, label }) => (
            <ToggleGroupItem key={id} value={id}>
              {t(label)}
            </ToggleGroupItem>
          ))}
        </ToggleGroup>
      </SettingRow>
      <SwitchRow
        title={t("onboarding.pureBlack")}
        checked={prefs.amoledBlack}
        onChange={(amoledBlack) => updatePrefs({ amoledBlack })}
      />
      <h3 className="mt-3 text-body font-medium text-foreground">{t("onboarding.palette")}</h3>
      <div role="group" aria-label={t("onboarding.palette")} className="-mx-2 mt-1 grid grid-cols-4 gap-1">
        {PALETTES.map((p) => (
          <button
            key={p.id}
            type="button"
            aria-pressed={appearance.colorTheme === p.id}
            onClick={() => void rpc("setColorTheme", { colorTheme: p.id }).catch(() => {})}
            className="flex cursor-default items-center gap-2 rounded-control px-2 py-2 text-meta font-medium text-foreground transition-colors hover:bg-highlight aria-pressed:bg-accent-soft aria-pressed:ring-1 aria-pressed:ring-accent aria-pressed:ring-inset"
          >
            <span className="size-4 shrink-0 rounded-full" style={{ backgroundColor: resolvedDark ? p.darkDot : p.lightDot }} />
            {t(p.label)}
          </button>
        ))}
      </div>
    </>
  );
}
