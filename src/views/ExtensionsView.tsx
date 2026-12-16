import { useEffect, useMemo, useRef, useState } from "react";
import { open } from "@tauri-apps/plugin-dialog";
import {
  Cookie,
  Database,
  Download,
  FolderOpen,
  Info,
  Puzzle,
  RefreshCw,
  SearchX,
  Settings2,
  ShieldCheck,
  SlidersHorizontal,
  Trash2,
  WifiOff,
} from "lucide-react";
import type { BrowseSource, ExtensionInstallProgress, ExtensionRow, ReaderState } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { ModalDialog } from "../components/ModalDialog";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { EmptyState } from "../components/EmptyState";
import { ToggleSwitch } from "./HistoryView";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { configurableSourceFor } from "../utils/sourceSettings";
import { hasSourceSession, sourcesOfPackage } from "../utils/sourceSession";
import { ClearSourceCookiesDialog, SourceSessionBadge } from "../components/SourceSession";
import { t as translate, useI18n, type MessageKey } from "../i18n";
import {
  groupExtensions,
  isInstalled,
  languageLabel,
  toggleContentLanguage,
  type AdultFilter,
  type ExtensionSection,
} from "../utils/extensionFilters";

const NO_SOURCES: BrowseSource[] = [];

const SECTIONS: readonly [ExtensionSection, MessageKey][] = [
  ["ALL", "extensions.all"],
  ["INSTALLED", "extensions.installed"],
  ["AVAILABLE", "extensions.available"],
  ["UPDATES", "extensions.updates"],
];

const ADULT_FILTERS: readonly [AdultFilter, MessageKey][] = [
  ["ALL", "extensions.all"],
  ["HIDE", "extensions.hideAdult"],
  ["ONLY", "extensions.onlyAdult"],
];

const EMPTY_SECTION: Record<ExtensionSection, { title: MessageKey; subtitle: MessageKey }> = {
  ALL: { title: "extensions.emptyAll", subtitle: "extensions.emptyAllHint" },
  INSTALLED: { title: "extensions.emptyInstalled", subtitle: "extensions.emptyInstalledHint" },
  AVAILABLE: { title: "extensions.emptyAvailable", subtitle: "extensions.emptyAvailableHint" },
  UPDATES: { title: "extensions.emptyUpdates", subtitle: "extensions.emptyUpdatesHint" },
};

export function ExtensionsView({ state, coverBaseUrl }: { state: ReaderState; coverBaseUrl: string | null }) {
  const { t } = useI18n();
  const [query, setQuery] = useState("");
  const [section, setSection] = useState<ExtensionSection>("ALL");
  const [adultFilter, setAdultFilter] = useState<AdultFilter>("ALL");
  const [showFilters, setShowFilters] = useState(false);
  const filterButtonRef = useRef<HTMLButtonElement>(null);
  const filterPanelRef = useRef<HTMLDivElement>(null);
  const [prefs, updatePrefs] = useDesktopPrefs();
  const [showRepos, setShowRepos] = useState(false);
  const [repoUrl, setRepoUrl] = useState("");
  const [repoKey, setRepoKey] = useState("");
  const [confirmRemoveExt, setConfirmRemoveExt] = useState<ExtensionRow | null>(null);
  const [confirmRemoveRepo, setConfirmRemoveRepo] = useState<string | null>(null);
  const [confirmClearCookies, setConfirmClearCookies] = useState<{ name: string; sources: BrowseSource[] } | null>(null);

  const contentLanguages = prefs.contentLanguages;
  // The development extension of this session is not an installed row; reach its settings here.
  const localSettings = state.localExtension
    ? (state.sources.find((s) => s.configurable && s.name === state.localExtension && !state.extensionRows.some((r) => r.pkg === s.pkg && isInstalled(r))) ?? null)
    : null;
  const groups = useMemo(
    () => groupExtensions(state.extensionRows, { query, contentLanguages, adult: adultFilter }),
    [state.extensionRows, query, contentLanguages, adultFilter],
  );
  const { installed, updates, available, languages, updateCount } = groups;
  const installedWithoutUpdates = useMemo(
    () => installed.filter((r) => r.status !== "UPDATE"),
    [installed],
  );
  const activeFilterCount = (contentLanguages.length > 0 ? 1 : 0) + (adultFilter !== "ALL" ? 1 : 0);
  const narrowed = activeFilterCount > 0 || query.trim() !== "";

  useEffect(() => {
    if (!showFilters) return;
    // Keyboard users land in the popover, and Escape hands focus back to the button that opened it.
    filterPanelRef.current?.querySelector<HTMLElement>("button")?.focus();
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== "Escape") return;
      e.preventDefault();
      e.stopPropagation();
      setShowFilters(false);
      filterButtonRef.current?.focus();
    };
    const close = () => setShowFilters(false);
    window.addEventListener("keydown", onKey, true);
    window.addEventListener("click", close);
    return () => {
      window.removeEventListener("keydown", onKey, true);
      window.removeEventListener("click", close);
    };
  }, [showFilters]);

  const resetFilters = () => {
    setQuery("");
    setAdultFilter("ALL");
    updatePrefs({ contentLanguages: [] });
  };

  const sectionCount: Record<ExtensionSection, number> = {
    ALL: installed.length + available.length,
    INSTALLED: installed.length,
    AVAILABLE: available.length,
    UPDATES: updates.length,
  };
  const visibleCount = sectionCount[section];

  const pickLocalExtension = async () => {
    const selected = await open({
      title: t("extensions.openManifestTitle"),
      multiple: false,
      filters: [{ name: t("extensions.manifestFilter"), extensions: ["properties"] }],
    });
    if (typeof selected === "string" && selected) {
      rpc("loadLocalExtension", { manifestPath: selected });
    }
  };

  const renderGroup = (title: string | null, rows: ExtensionRow[]) =>
    rows.length === 0 ? null : (
      <section key={title ?? "list"}>
        {title && (
          <h2 className="mb-2 text-[11.5px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
            {t("extensions.groupCount", { title, count: rows.length })}
          </h2>
        )}
        <div className="divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/45">
          {rows.map((row) => (
            <ExtensionRowCard
              key={`${row.repository}:${row.pkg}`}
              row={row}
              install={state.extensionInstalls?.find((i) => i.repository === row.repository && i.pkg === row.pkg) ?? null}
              iconSrc={coverUrl(coverBaseUrl, row.iconUrl)}
              offline={state.offline}
              busy={state.busy}
              settingsSourceId={isInstalled(row) ? (configurableSourceFor(state.sources, row.pkg)?.sourceId ?? null) : null}
              onRequestRemove={setConfirmRemoveExt}
              sources={isInstalled(row) ? sourcesOfPackage(state.sources, row.pkg) : NO_SOURCES}
              onRequestClearCookies={(sources) => setConfirmClearCookies({ name: row.name, sources })}
            />
          ))}
        </div>
      </section>
    );

  return (
    <div className="relative flex h-full flex-col">
      <HeaderBar
        left={
          <h1 className="text-[15px] font-semibold tracking-[-0.015em]" data-tauri-drag-region>
            {t("extensions.title")}
          </h1>
        }
        right={
          <div className="flex items-center gap-2">
            {updateCount > 0 && (
              <button
                type="button"
                disabled={state.offline || state.busy}
                onClick={() => void rpc("updateAllExtensions").catch(() => {})}
                className="inline-flex h-8 items-center gap-1.5 rounded-full bg-[var(--accent)] px-3 text-[12px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-40"
              >
                <Download className="h-3.5 w-3.5" />
                {t("extensions.updateAllCount", { count: updateCount })}
              </button>
            )}
            <SearchPill
              value={query}
              onChange={setQuery}
              placeholder={t("extensions.searchPlaceholder")}
              className="w-[210px]"
            />
            <button
              ref={filterButtonRef}
              type="button"
              title={t("extensions.filter")}
              aria-label={t("extensions.filter")}
              aria-expanded={showFilters}
              onClick={(e) => {
                e.stopPropagation();
                setShowFilters((v) => !v);
              }}
              className={`relative flex h-8 w-8 items-center justify-center rounded-full border transition-colors ${
                showFilters || activeFilterCount > 0
                  ? "border-[var(--accent)]/50 bg-[var(--accent-soft)] text-[var(--accent)]"
                  : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
              }`}
            >
              <SlidersHorizontal className="h-3.5 w-3.5" />
              {activeFilterCount > 0 && (
                <span className="absolute -right-0.5 -top-0.5 flex h-3.5 w-3.5 items-center justify-center rounded-full bg-[var(--accent)] text-[9px] font-bold text-[var(--accent-fg)]">
                  {activeFilterCount}
                </span>
              )}
            </button>
            <button
              type="button"
              title={t("extensions.refreshRepos")}
              disabled={state.offline || state.busy}
              onClick={() => rpc("refreshRepositories")}
              className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)] disabled:opacity-40"
            >
              <RefreshCw className={`h-3.5 w-3.5 ${state.busy ? "animate-spin" : ""}`} />
            </button>
            <button
              type="button"
              title={t("extensions.repositories")}
              onClick={() => setShowRepos(true)}
              className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
            >
              <Database className="h-3.5 w-3.5" />
            </button>
          </div>
        }
      />

      {/* Section tabs */}
      <div
        role="tablist"
        aria-label={t("extensions.show")}
        className="flex items-center gap-1.5 overflow-x-auto border-b border-[var(--border-hairline)] px-6 py-2"
      >
        {SECTIONS.map(([key, label]) => (
          <button
            key={key}
            type="button"
            role="tab"
            aria-selected={section === key}
            onClick={() => setSection(key)}
            className={`inline-flex h-7 shrink-0 items-center gap-1.5 rounded-full px-3 text-[12px] font-medium transition-colors ${
              section === key
                ? "bg-[var(--accent-soft)] text-[var(--accent)]"
                : "text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
            }`}
          >
            <span>{t(label)}</span>
            <span className="text-[10.5px] opacity-70 tabular-nums">{sectionCount[key]}</span>
          </button>
        ))}
        {activeFilterCount > 0 && (
          <button
            type="button"
            onClick={resetFilters}
            className="ml-auto shrink-0 text-[11.5px] font-medium text-[var(--accent)] hover:underline"
          >
            {t("extensions.clearFilters")}
          </button>
        )}
      </div>

      {/* Filter popover */}
      {showFilters && (
        <div
          ref={filterPanelRef}
          onClick={(e) => e.stopPropagation()}
          role="dialog"
          aria-label={t("extensions.filters")}
          className="absolute right-5 top-[58px] z-30 max-h-[calc(100vh-84px)] w-[328px] overflow-y-auto rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-4 shadow-2xl animate-modal-enter"
        >
          <div className="text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
            {t("extensions.adultContent")}
          </div>
          <div className="mt-2 flex flex-wrap gap-1.5">
            {ADULT_FILTERS.map(([key, label]) => (
              <FilterChip
                key={key}
                label={t(label)}
                active={adultFilter === key}
                onClick={() => setAdultFilter(key)}
              />
            ))}
          </div>

          {languages.length > 1 && (
            <>
              <div className="mt-4 flex items-center justify-between">
                <span className="text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                  {t("extensions.contentLanguages")}
                </span>
                <span className="text-[11px] text-[var(--text-muted)]">
                  {contentLanguages.length === 0 ? t("common.all") : t("common.selectedCount", { count: contentLanguages.length })}
                </span>
              </div>
              <p className="mt-1 text-[11.5px] leading-snug text-[var(--text-secondary)]">
                {t("extensions.savedNote")}
              </p>
              <div className="mt-2 flex flex-wrap gap-1.5">
                <FilterChip
                  label={t("extensions.allLanguages")}
                  active={contentLanguages.length === 0}
                  onClick={() => updatePrefs({ contentLanguages: [] })}
                />
                {languages.map((code) => (
                  <FilterChip
                    key={code}
                    label={languageLabel(code)}
                    active={contentLanguages.length === 0 || contentLanguages.includes(code)}
                    onClick={() =>
                      updatePrefs({ contentLanguages: toggleContentLanguage(code, contentLanguages, languages) })
                    }
                  />
                ))}
              </div>
            </>
          )}

          {activeFilterCount > 0 && (
            <button
              type="button"
              onClick={resetFilters}
              className="mt-3 text-[12px] font-medium text-[var(--accent)] hover:underline"
            >
              {t("extensions.resetFilters")}
            </button>
          )}
        </div>
      )}

      <div className="flex-1 overflow-y-auto animate-view-enter">
        <div className="mx-auto max-w-[820px] px-6 py-5 flex flex-col gap-6">
          {state.extensionNotice && (
            <div className="flex items-center gap-2.5 rounded-xl border border-[var(--accent)]/25 bg-[var(--accent-soft)] px-4 py-2.5 text-[13px] text-[var(--text-primary)]">
              <Info className="h-4 w-4 shrink-0 text-[var(--accent)]" />
              <span className="whitespace-pre-line">{state.extensionNotice}</span>
            </div>
          )}

          {state.offline && (
            <div className="flex items-center gap-2.5 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-4 py-2.5 text-[12.5px] text-[var(--text-secondary)]">
              <WifiOff className="h-4 w-4 shrink-0" />
              {t("extensions.offlineNote")}
            </div>
          )}

          {visibleCount === 0 ? (
            narrowed ? (
              <EmptyState
                icon={SearchX}
                title={t("extensions.noMatch")}
                subtitle={
                  query.trim()
                    ? t("extensions.noMatchQuery", { query: query.trim() })
                    : t("extensions.noMatchFilters")
                }
                actionLabel={t("extensions.clearSearchAndFilters")}
                onAction={resetFilters}
              />
            ) : (
              <EmptyState icon={Puzzle} title={t(EMPTY_SECTION[section].title)} subtitle={t(EMPTY_SECTION[section].subtitle)} />
            )
          ) : section === "ALL" ? (
            <>
              {renderGroup(t("extensions.updates"), updates)}
              {renderGroup(t("extensions.installed"), installedWithoutUpdates)}
              {renderGroup(t("extensions.available"), available)}
            </>
          ) : (
            renderGroup(null, section === "INSTALLED" ? installed : section === "AVAILABLE" ? available : updates)
          )}

          {/* Local developer extension */}
          {(section === "ALL" || section === "INSTALLED") && (
            <section>
              <h2 className="mb-2 text-[11.5px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                {t("extensions.localExtension")}
              </h2>
              <div className="flex items-center justify-between gap-4 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/45 px-4 py-3.5">
                <div className="flex items-center gap-3 min-w-0">
                  <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-[var(--bg-elevated)] text-[var(--text-secondary)]">
                    <Puzzle className="h-4 w-4" />
                  </div>
                  <div className="min-w-0">
                    <div className="truncate text-[13.5px] font-medium text-[var(--text-primary)]">
                      {state.localExtension ?? t("extensions.noLocal")}
                    </div>
                    <div className="text-[12px] text-[var(--text-secondary)]">
                      {t("extensions.localHint")}
                    </div>
                  </div>
                </div>
                <div className="flex shrink-0 items-center gap-2">
                {localSettings && <SettingsButton name={localSettings.name} sourceId={localSettings.sourceId} />}
                <button
                  type="button"
                  onClick={pickLocalExtension}
                  className="inline-flex h-8 shrink-0 items-center gap-1.5 rounded-full border border-[var(--border-strong)] bg-[var(--bg-surface)] px-3.5 text-[12.5px] font-medium text-[var(--text-primary)] transition-colors hover:bg-[var(--bg-surface-hover)]"
                >
                  <FolderOpen className="h-3.5 w-3.5" />
                  {t("extensions.openManifest")}
                </button>
                </div>
              </div>
            </section>
          )}
        </div>
      </div>

      {/* Repositories modal */}
      {showRepos && (
        <ModalDialog
          title={t("extensions.reposTitle")}
          onClose={() => setShowRepos(false)}
          widthClass="w-[520px] max-w-[calc(100vw-32px)]"
        >
          <div className="flex flex-col gap-4">
            {state.pendingRepository && (
              <div className="rounded-xl border border-[var(--accent)]/40 bg-[var(--accent-soft)] p-4">
                <div className="flex items-center gap-2 text-[13px] font-semibold text-[var(--text-primary)]">
                  <ShieldCheck className="h-4 w-4 text-[var(--accent)]" />
                  {t("extensions.confirmTrust")}
                </div>
                <p className="mt-1 text-[12px] text-[var(--text-secondary)]">
                  {t("extensions.repoSummary", { id: state.pendingRepository.id, count: state.pendingRepository.extensionCount })}
                </p>
                <code className="mt-2 block select-text break-all rounded-lg bg-black/25 px-2.5 py-1.5 text-[11px] text-[var(--text-primary)]">
                  {state.pendingRepository.fingerprint}
                </code>
                {state.pendingRepository.warning && (
                  <p className="mt-2 text-[12px] text-[var(--warn)]">
                    {state.pendingRepository.warning}
                  </p>
                )}
                <div className="mt-3 flex justify-end gap-2">
                  <button
                    type="button"
                    onClick={() => void rpc("cancelRepository").catch(() => {})}
                    className="h-8 rounded-full border border-[var(--border-strong)] px-3.5 text-[12px]"
                  >
                    {t("common.cancel")}
                  </button>
                  <button
                    type="button"
                    onClick={() => {
                      setRepoUrl("");
                      setRepoKey("");
                      void rpc("confirmRepository").catch(() => {});
                    }}
                    className="h-8 rounded-full bg-[var(--accent)] px-4 text-[12px] font-medium text-[var(--accent-fg)]"
                  >
                    {t("extensions.trustAndAdd")}
                  </button>
                </div>
              </div>
            )}

            <div className="divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/50">
              {state.repositories.map((repo) => (
                <div key={repo.id} className="flex items-center gap-3 px-4 py-3">
                  <div className="min-w-0 flex-1">
                    <div className="flex items-center gap-2">
                      <span className="truncate text-[13px] font-medium text-[var(--text-primary)]">
                        {repo.id}
                      </span>
                      {repo.builtin && (
                        <span className="rounded bg-[var(--row-active)] px-1.5 py-0.5 text-[10px] font-medium text-[var(--text-secondary)]">
                          {t("extensions.official")}
                        </span>
                      )}
                    </div>
                    <div className="select-text truncate text-[11.5px] text-[var(--text-muted)]">
                      {repo.indexUrl}
                    </div>
                    {repo.problem && (
                      <div className="mt-1 text-[11.5px] text-[var(--danger)]">{repo.problem}</div>
                    )}
                  </div>
                  <ToggleSwitch
                    label={t("extensions.enableRepo", { id: repo.id })}
                    checked={repo.enabled}
                    onChange={(enabled) =>
                      void rpc("setRepositoryEnabled", { repository: repo.id, enabled }).catch(() => {})
                    }
                  />
                  {!repo.builtin && (
                    <button
                      type="button"
                      aria-label={t("extensions.removeRepo", { id: repo.id })}
                      onClick={() => setConfirmRemoveRepo(repo.id)}
                      className="flex h-7 w-7 items-center justify-center rounded-full text-[var(--text-muted)] hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
                    >
                      <Trash2 className="h-3.5 w-3.5" />
                    </button>
                  )}
                </div>
              ))}
            </div>

            <div className="rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/40 p-3.5">
              <div className="text-[12.5px] font-medium text-[var(--text-primary)]">
                {t("extensions.addCustomRepo")}
              </div>
              <div className="mt-2.5 flex flex-col gap-2">
                <input
                  type="url"
                  value={repoUrl}
                  onChange={(e) => setRepoUrl(e.target.value)}
                  placeholder="https://…/index.json"
                  className="h-8 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-canvas)] px-3 text-[12.5px] text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none"
                />
                <input
                  type="text"
                  value={repoKey}
                  onChange={(e) => setRepoKey(e.target.value)}
                  placeholder={t("extensions.publicKeyPlaceholder")}
                  className="h-8 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-canvas)] px-3 text-[12.5px] text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none"
                />
                <div className="flex justify-end">
                  <button
                    type="button"
                    disabled={state.offline || !repoUrl.trim() || !repoKey.trim() || state.busy}
                    onClick={() => {
                      void rpc("checkRepository", {
                        indexUrl: repoUrl.trim(),
                        publicKey: repoKey.trim(),
                      }).catch(() => {});
                    }}
                    className="h-8 rounded-full bg-[var(--accent)] px-4 text-[12px] font-medium text-[var(--accent-fg)] disabled:opacity-40"
                  >
                    {t("extensions.verifyRepo")}
                  </button>
                </div>
              </div>
            </div>
          </div>
        </ModalDialog>
      )}

      {confirmRemoveExt && (
        <ConfirmDialog
          title={t("extensions.removeTitle", { name: confirmRemoveExt.name })}
          message={t("extensions.removeMessage")}
          confirmLabel={t("common.remove")}
          onCancel={() => setConfirmRemoveExt(null)}
          onConfirm={() => {
            const target = confirmRemoveExt;
            setConfirmRemoveExt(null);
            void rpc("removeExtension", { pkg: target.pkg }).catch(() => {});
          }}
        />
      )}

      {confirmRemoveRepo && (
        <ConfirmDialog
          title={t("extensions.removeRepoTitle", { id: confirmRemoveRepo })}
          message={t("extensions.removeRepoMessage")}
          confirmLabel={t("common.remove")}
          onCancel={() => setConfirmRemoveRepo(null)}
          onConfirm={() => {
            const id = confirmRemoveRepo;
            setConfirmRemoveRepo(null);
            void rpc("removeRepository", { repository: id }).catch(() => {});
          }}
        />
      )}
      {confirmClearCookies && (
        <ClearSourceCookiesDialog
          name={confirmClearCookies.name}
          sources={confirmClearCookies.sources}
          onClose={() => setConfirmClearCookies(null)}
        />
      )}
    </div>
  );
}

function ExtensionRowCard({
  row,
  install,
  iconSrc,
  offline,
  busy,
  settingsSourceId,
  onRequestRemove,
  sources,
  onRequestClearCookies,
}: {
  row: ExtensionRow;
  /** This row's download in flight, or the error that stopped it. */
  install: ExtensionInstallProgress | null;
  iconSrc: string | null;
  offline: boolean;
  busy: boolean;
  /** The loaded source, when it has its own settings screen. */
  settingsSourceId: string | null;
  onRequestRemove: (row: ExtensionRow) => void;
  /** The extension's loaded sources; empty unless it is installed. */
  sources: BrowseSource[];
  onRequestClearCookies: (sources: BrowseSource[]) => void;
}) {
  const { t } = useI18n();
  const version =
    row.status === "UPDATE"
      ? `${row.installedVersion} → ${row.availableVersion}`
      : (row.installedVersion ?? row.availableVersion ?? "");

  const downloading = install != null && install.error == null;
  const failed = install?.error != null;
  const percent = downloading ? installPercent(install) : 0;
  const hasSession = sources.some(hasSourceSession);
  const startInstall = () => void rpc("installExtension", { repository: row.repository, pkg: row.pkg }).catch(() => {});

  return (
    <div className="flex items-center gap-3.5 px-4 py-3">
      <ExtensionIcon src={iconSrc} lang={row.lang} />
      <div className="min-w-0 flex-1">
        <div className="flex min-w-0 items-center gap-1.5">
          <span className="truncate text-[13.5px] font-medium text-[var(--text-primary)]">{row.name}</span>
          {row.adult && (
            <span
              title={t("extensions.adultContent")}
              className="shrink-0 rounded bg-[var(--danger-soft)] px-1.5 py-0.5 text-[10px] font-semibold text-[var(--danger)]"
            >
              18+
            </span>
          )}
          <SourceSessionBadge sources={sources} />
        </div>
        <div className="truncate text-[12px] text-[var(--text-secondary)]">
          {languageLabel(row.lang)}
          {version ? ` · ${version}` : ""}
          <span className="text-[var(--text-muted)]"> · {row.pkg}</span>
        </div>
        {row.reason && (
          <div className="mt-0.5 text-[11.5px] text-[var(--warn)]">{row.reason}</div>
        )}
        {downloading && (
          <div className="mt-1.5 max-w-[360px]">
            <div
              role="progressbar"
              aria-label={t("extensions.downloadingNamed", { name: row.name })}
              aria-valuemin={0}
              aria-valuemax={100}
              aria-valuenow={install.totalBytes > 0 ? percent : undefined}
              className="h-1 overflow-hidden rounded-full bg-[var(--border-hairline)]"
            >
              <div
                className={`h-full rounded-full bg-[var(--accent)] transition-[width] duration-200 ${install.totalBytes > 0 ? "" : "w-1/3 animate-pulse"}`}
                style={install.totalBytes > 0 ? { width: `${percent}%` } : undefined}
              />
            </div>
            <div className="mt-0.5 text-[11px] text-[var(--text-muted)] tabular-nums">{installLabel(install)}</div>
          </div>
        )}
        {failed && (
          <div role="alert" className="mt-0.5 text-[11.5px] text-[var(--danger)]">
            {install.error}
          </div>
        )}
      </div>

      <div className="flex shrink-0 items-center gap-2">
        {downloading && (
          <span className="text-[12px] font-medium text-[var(--text-secondary)] tabular-nums">
            {install.totalBytes > 0 ? `${percent}%` : t("extensions.starting")}
          </span>
        )}
        {failed && (
          <button
            type="button"
            disabled={offline || busy}
            onClick={startInstall}
            className="h-8 rounded-full border border-[var(--accent)]/60 px-3.5 text-[12px] font-medium text-[var(--accent)] transition-colors hover:bg-[var(--accent-soft)] disabled:opacity-40"
          >
            {t("common.retry")}
          </button>
        )}
        {!downloading && !failed && (row.status === "AVAILABLE" || row.status === "UPDATE") && (
          <button
            type="button"
            disabled={offline || busy}
            onClick={startInstall}
            className="h-8 rounded-full bg-[var(--accent)] px-3.5 text-[12px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-40"
          >
            {row.status === "UPDATE" ? t("extensions.update") : t("extensions.install")}
          </button>
        )}
        {settingsSourceId && !downloading && (
          <SettingsButton name={row.name} sourceId={settingsSourceId} />
        )}
        {hasSession && !downloading && (
          <button
            type="button"
            title={t("webMenu.clearCookies")}
            aria-label={t("sourceSession.clearNamed", { source: row.name })}
            onClick={() => onRequestClearCookies(sources)}
            className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] text-[var(--text-secondary)] transition-colors hover:border-[var(--danger)]/40 hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
          >
            <Cookie className="h-3.5 w-3.5" />
          </button>
        )}
        {isInstalled(row) && !downloading && (
          <button
            type="button"
            disabled={busy}
            onClick={() => onRequestRemove(row)}
            className="h-8 rounded-full border border-[var(--border-hairline)] px-3.5 text-[12px] font-medium text-[var(--text-secondary)] transition-colors hover:border-[var(--danger)]/40 hover:bg-[var(--danger-soft)] hover:text-[var(--danger)]"
          >
            {t("common.remove")}
          </button>
        )}
      </div>
    </div>
  );
}

function SettingsButton({ name, sourceId }: { name: string; sourceId: string }) {
  const { t } = useI18n();
  return (
    <button
      type="button"
      title={t("extensions.sourceSettings")}
      aria-label={t("extensions.settingsNamed", { name })}
      onClick={() => void rpc("openSourceSettings", { sourceId }).catch(() => {})}
      className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
    >
      <Settings2 className="h-3.5 w-3.5" />
    </button>
  );
}

function installPercent(install: ExtensionInstallProgress): number {
  return install.totalBytes > 0 ? Math.min(100, Math.floor((install.bytesRead * 100) / install.totalBytes)) : 0;
}

/** "1.2 / 3.4 MB · 35%", as Android's install row. */
function installLabel(install: ExtensionInstallProgress): string {
  const mb = (bytes: number) => (bytes / 1024 / 1024).toFixed(1);
  return install.totalBytes > 0
    ? translate("extensions.downloadProgress", { read: mb(install.bytesRead), total: mb(install.totalBytes), percent: installPercent(install) })
    : translate("extensions.startingDownload");

}

/** The repository's icon, or a language badge when there is none or it fails to load, as on Android. */
function ExtensionIcon({ src, lang }: { src: string | null; lang: string }) {
  const [failed, setFailed] = useState(false);
  useEffect(() => setFailed(false), [src]);
  if (src && !failed) {
    return (
      <img
        src={src}
        alt=""
        loading="lazy"
        onError={() => setFailed(true)}
        className="h-9 w-9 shrink-0 rounded-lg bg-[var(--bg-elevated)] object-cover"
      />
    );
  }
  return (
    <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-[var(--bg-elevated)] text-[11px] font-semibold uppercase text-[var(--text-secondary)]">
      {lang.slice(0, 2) || "?"}
    </div>
  );
}

function FilterChip({ label, active, onClick }: { label: string; active: boolean; onClick: () => void }) {
  return (
    <button
      type="button"
      aria-pressed={active}
      onClick={onClick}
      className={`h-7 rounded-full border px-2.5 text-[11.5px] font-medium transition-colors ${
        active
          ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
          : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
      }`}
    >
      {label}
    </button>
  );
}
