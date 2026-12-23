import { useEffect, useMemo, useState } from "react";
import { open } from "@tauri-apps/plugin-dialog";
import { MoreHorizontal, Puzzle, SearchX, Settings2, SlidersHorizontal, Trash2 } from "lucide-react";
import type { BrowseSource, ExtensionInstallProgress, ExtensionRow, ReaderState } from "../api/types";
import { repositoryReview, type RepositoryDraft } from "../utils/repository";
import { coverUrl, rpc } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { ModalDialog } from "../components/ModalDialog";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { EmptyState } from "../components/EmptyState";
import { FilterChip } from "../components/FilterChip";
import { InfoTip } from "../components/InfoTip";
import { ToggleSwitch } from "../components/ToggleSwitch";
import { PageToolbar } from "../components/PageToolbar";
import { pageColumn, pageScroll, textAction, textField } from "../components/page";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { Popover, PopoverContent, PopoverTrigger } from "@/components/ui/popover";
import { Tabs, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { cn } from "@/lib/utils";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { configurableSourceFor } from "../utils/sourceSettings";
import { hasSourceSession, sourcesOfPackage } from "../utils/sourceSession";
import { ClearSourceCookiesDialog } from "../components/SourceSession";
import { useI18n, type MessageKey } from "../i18n";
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

const EMPTY_SECTION: Record<ExtensionSection, { title: MessageKey; subtitle?: MessageKey }> = {
  ALL: { title: "extensions.emptyAll", subtitle: "extensions.emptyAllHint" },
  INSTALLED: { title: "extensions.emptyInstalled", subtitle: "extensions.emptyInstalledHint" },
  AVAILABLE: { title: "extensions.emptyAvailable", subtitle: "extensions.emptyAvailableHint" },
  UPDATES: { title: "extensions.emptyUpdates" },
};

export function ExtensionsView({ state, coverBaseUrl, repoLink, setRepoLink }: {
  state: ReaderState;
  coverBaseUrl: string | null;
  repoLink: RepositoryDraft | null;
  setRepoLink: (draft: RepositoryDraft | null) => void;
}) {
  const { t } = useI18n();
  const [query, setQuery] = useState("");
  const [section, setSection] = useState<ExtensionSection>("ALL");
  const [adultFilter, setAdultFilter] = useState<AdultFilter>("ALL");
  const [prefs, updatePrefs] = useDesktopPrefs();
  const [showRepos, setShowRepos] = useState(false);
  const [addingRepo, setAddingRepo] = useState(false);
  const [repoName, setRepoName] = useState("");
  const [repoUrl, setRepoUrl] = useState("");
  const [repoKey, setRepoKey] = useState("");
  const pending = state.pendingRepository;
  const review = pending && repositoryReview(pending);
  useEffect(() => {
    if (!repoLink) return;
    setRepoName(repoLink.name);
    setRepoUrl(repoLink.indexUrl);
    setRepoKey(repoLink.publicKey);
    setAddingRepo(true);
    setShowRepos(true);
    setRepoLink(null);
  }, [repoLink, setRepoLink]);

  const closeRepos = () => {
    setShowRepos(false);
    setAddingRepo(false);
  };

  const [confirmRemoveExt, setConfirmRemoveExt] = useState<ExtensionRow | null>(null);
  const [confirmRemoveRepo, setConfirmRemoveRepo] = useState<ReaderState["repositories"][number] | null>(null);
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
          <h2 className="mb-1 text-title font-semibold text-foreground">{title}</h2>
        )}
        <div className="flex flex-col">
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
        title={
          <h1 className="text-title font-semibold tracking-[-0.015em]">
            {t("extensions.title")}
          </h1>
        }
        search={
          <SearchPill
            value={query}
            onChange={setQuery}
            placeholder={t("extensions.searchPlaceholder")}
            className="w-full"
          />
        }
        actions={
          <>
            <Popover>
              <PopoverTrigger asChild>
                <Button variant="control" className={cn(activeFilterCount > 0 && "border-accent/50 bg-accent-soft text-accent hover:border-accent/50 hover:bg-accent-soft")}>
                  <SlidersHorizontal />
                  {t("browse.filters")}
                  {activeFilterCount > 0 && <span className="tabular-nums">{activeFilterCount}</span>}
                </Button>
              </PopoverTrigger>
              <PopoverContent align="end" aria-label={t("extensions.filters")} className="w-[328px] p-4">
                <h2 className="text-body font-semibold">{t("extensions.adultContent")}</h2>
                <div className="mt-2 flex flex-wrap gap-1.5">
                  {ADULT_FILTERS.map(([key, label]) => (
                    <FilterChip key={key} label={t(label)} state={adultFilter === key} onClick={() => setAdultFilter(key)} />
                  ))}
                </div>

                {languages.length > 1 && (
                  <>
                    <h2 className="mt-4 flex items-center gap-1 text-body font-semibold">
                      {t("extensions.contentLanguages")}
                      <InfoTip text={t("extensions.savedNote")} />
                    </h2>
                    <div className="mt-2 flex flex-wrap gap-1.5">
                      <FilterChip
                        label={t("extensions.allLanguages")}
                        state={contentLanguages.length === 0}
                        onClick={() => updatePrefs({ contentLanguages: [] })}
                      />
                      {languages.map((code) => (
                        <FilterChip
                          key={code}
                          label={languageLabel(code)}
                          state={contentLanguages.length === 0 || contentLanguages.includes(code)}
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
                    className={cn(textAction, "mt-3")}
                  >
                    {t("extensions.resetFilters")}
                  </button>
                )}
              </PopoverContent>
            </Popover>
            {updateCount > 0 && (
              <Button
                variant="primary"
                disabled={state.offline || state.busy}
                onClick={() => void rpc("updateAllExtensions").catch(() => {})}
              >
                {t("extensions.updateAll")}
              </Button>
            )}
          </>
        }
        overflow={
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button variant="ghost" size="icon" aria-label={t("extensions.moreActions")}>
                <MoreHorizontal className="size-4" />
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end" className="min-w-[220px]">
              <DropdownMenuItem disabled={state.offline || state.busy} onSelect={() => void rpc("refreshRepositories").catch(() => {})}>
                {t("extensions.refreshRepos")}
              </DropdownMenuItem>
              <DropdownMenuItem onSelect={() => setShowRepos(true)}>
                {t("extensions.repositories")}
              </DropdownMenuItem>
              <DropdownMenuItem onSelect={() => void pickLocalExtension()}>{t("extensions.openManifestTitle")}</DropdownMenuItem>
            </DropdownMenuContent>
          </DropdownMenu>
        }
      />

      {/* Section tabs */}
      <PageToolbar>
        <Tabs value={section} onValueChange={(v) => setSection(v as ExtensionSection)}>
          <TabsList aria-label={t("extensions.show")}>
            {SECTIONS.map(([key, label]) => (
              <TabsTrigger key={key} value={key}>
                {t(label)}
              </TabsTrigger>
            ))}
          </TabsList>
        </Tabs>
        {activeFilterCount > 0 && (
          <button type="button" onClick={resetFilters} className={cn(textAction, "ms-auto shrink-0")}>
            {t("extensions.clearFilters")}
          </button>
        )}
      </PageToolbar>

      <div className={pageScroll}>
        <div className={cn(pageColumn, "flex flex-col gap-6")}>
          {state.extensionNotice && (
            <p className="whitespace-pre-line rounded-surface bg-accent-soft px-4 py-2.5 text-body text-foreground">{state.extensionNotice}</p>
          )}

          {state.offline && (
            <p className="text-body text-muted-foreground">{t("extensions.offlineNote")}</p>
          )}

          {visibleCount === 0 ? (
            narrowed ? (
              <EmptyState
                icon={SearchX}
                title={t("extensions.noMatch")}
                actionLabel={t("extensions.clearSearchAndFilters")}
                onAction={resetFilters}
              />
            ) : (
              <EmptyState icon={Puzzle} title={t(EMPTY_SECTION[section].title)} subtitle={EMPTY_SECTION[section].subtitle && t(EMPTY_SECTION[section].subtitle)} />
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

          {state.localExtension && (section === "ALL" || section === "INSTALLED") && (
            <section>
              <h2 className="mb-1 text-title font-semibold text-foreground">{t("extensions.localExtension")}</h2>
              <div className="flex min-h-12 items-center gap-3">
                <ExtensionIcon src={null} lang="" />
                <span className="min-w-0 flex-1 truncate text-body font-medium text-foreground">{state.localExtension}</span>
                {localSettings && <SettingsButton name={localSettings.name} sourceId={localSettings.sourceId} />}
              </div>
            </section>
          )}
        </div>
      </div>

      {/* Repositories modal */}
      {showRepos && !confirmRemoveRepo && (
        <ModalDialog
          title={t("extensions.reposTitle")}
          onClose={closeRepos}
          widthClass="w-[560px] max-w-[calc(100vw-32px)]"
        >
          <div className="flex flex-col gap-5">
            {pending && review ? (
              <div className="flex flex-col gap-3">
                <div>
                  <h3 className="text-body font-semibold">{t("extensions.confirmTrust")}</h3>
                  <p className="mt-2 break-all text-body font-medium"><bdi>{review.name}</bdi></p>
                  <p className="text-meta break-all text-muted-foreground">
                    {t("extensions.repoSummary", { count: pending.extensionCount })}
                  </p>
                  <p dir="ltr" className="mt-1 select-text break-all text-meta">{pending.indexUrl}</p>
                </div>
                {review.verified ? (
                  <p className="text-meta text-muted-foreground">
                    {t("extensions.verified")} <code dir="ltr" className="select-text break-all">{pending.fingerprint}</code>
                  </p>
                ) : (
                  <div role="alert" className="rounded-surface bg-warn-soft p-3">
                    <div className="flex items-center gap-2 text-body font-semibold text-warn">
                      {t("extensions.unverified")}
                    </div>
                    <p className="mt-1 text-body ">{t("extensions.unsignedWarning")}</p>
                    {review.plaintext && (
                      <p className="mt-2 text-body font-semibold ">{t("extensions.httpWarning")}</p>
                    )}
                  </div>
                )}
                {pending.warning && <p className="text-meta text-warn">{pending.warning}</p>}
                <div className="flex flex-wrap justify-end gap-2">
                  <Button onClick={() => void rpc("cancelRepository").catch(() => {})}>
                    {t("common.cancel")}
                  </Button>
                  <Button variant="primary" disabled={state.busy}
                    onClick={() => {
                      void rpc("confirmRepository", { acceptUnsigned: !review.verified }).then(() => {
                        setRepoName("");
                        setRepoUrl("");
                        setRepoKey("");
                        setAddingRepo(false);
                      }).catch(() => {});
                    }}>
                    {t("extensions.trustAndAdd")}
                  </Button>
                </div>
              </div>
            ) : (
              <>
                <div className="flex flex-col gap-3">
                  {state.repositories.map((repo) => {
                    const { name, verified } = repositoryReview(repo);
                    return (
                      <div key={repo.id} className="flex items-center gap-3">
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-2">
                            <span className="truncate text-body font-medium text-foreground">
                              <bdi>{name}</bdi>
                            </span>
                            {!verified && <Badge variant="warn">{t("extensions.unverified")}</Badge>}
                          </div>
                          <div dir="ltr" className="select-text break-all text-meta text-muted-foreground rtl:text-right">
                            {repo.indexUrl}
                          </div>
                          {repo.problem && <div className="text-meta text-destructive">{repo.problem}</div>}
                        </div>
                        {!repo.builtin && (
                          <IconButton size="sm" label={t("extensions.removeRepo", { id: name })} tooltip={t("common.remove")} onClick={() => setConfirmRemoveRepo(repo)}>
                            <Trash2 />
                          </IconButton>
                        )}
                        <ToggleSwitch
                          label={t("extensions.enableRepo", { id: name })}
                          checked={repo.enabled}
                          onChange={(enabled) =>
                            void rpc("setRepositoryEnabled", { repository: repo.id, enabled }).catch(() => {})
                          }
                        />
                      </div>
                    );
                  })}
                </div>

                {addingRepo ? (
                  <form
                    className="flex flex-col gap-3 text-meta text-muted-foreground"
                    onSubmit={(e) => {
                      e.preventDefault();
                      void rpc("checkRepository", {
                        name: repoName.trim(), indexUrl: repoUrl.trim(), publicKey: repoKey.trim(),
                      }).catch(() => {});
                    }}
                  >
                    <h3 className="text-body font-semibold text-foreground">{t("extensions.addCustomRepo")}</h3>
                    <label>
                      {t("extensions.indexUrl")}
                      <input dir="ltr" autoFocus className={repoInput} type="url" value={repoUrl} onChange={(e) => setRepoUrl(e.target.value)} />
                    </label>
                    <label>
                      {t("extensions.repoName")}
                      <input dir="auto" className={repoInput} value={repoName} onChange={(e) => setRepoName(e.target.value)} />
                    </label>
                    <label>
                      {t("extensions.publicKey")}
                      <input dir="ltr" className={repoInput} value={repoKey} onChange={(e) => setRepoKey(e.target.value)} />
                    </label>
                    <Button type="submit" variant="primary" className="self-end" disabled={state.offline || !repoUrl.trim() || state.busy}>
                      {t("extensions.reviewRepo")}
                    </Button>
                  </form>
                ) : (
                  <Button className="self-start" onClick={() => setAddingRepo(true)}>
                    {t("extensions.addCustomRepo")}
                  </Button>
                )}
              </>
            )}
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
          title={t("extensions.removeRepoTitle", { id: repositoryReview(confirmRemoveRepo).name })}
          message={t("extensions.removeRepoMessage")}
          confirmLabel={t("common.remove")}
          onCancel={() => setConfirmRemoveRepo(null)}
          onConfirm={() => {
            const id = confirmRemoveRepo.id;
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
    <div className="flex min-h-14 items-center gap-3 py-2">
      <ExtensionIcon src={iconSrc} lang={row.lang} />
      <div className="min-w-0 flex-1">
        <div className="flex min-w-0 items-center gap-2">
          <span className="truncate text-body font-medium text-foreground">{row.name}</span>
          {row.adult && <Badge variant="destructive">18+</Badge>}
        </div>
        <div className="flex gap-x-4 text-meta text-muted-foreground">
          <span>{languageLabel(row.lang)}</span>
          {version && <span className="truncate tabular-nums">{version}</span>}
        </div>
        {row.reason && <div className="text-meta text-warn">{row.reason}</div>}
        {failed && (
          <div role="alert" className="text-meta text-destructive">
            {install.error}
          </div>
        )}
      </div>

      <div className="flex shrink-0 items-center gap-1">
        {downloading && (
          <>
            <div
              role="progressbar"
              aria-label={t("extensions.downloadingNamed", { name: row.name })}
              aria-valuemin={0}
              aria-valuemax={100}
              aria-valuenow={install.totalBytes > 0 ? percent : undefined}
              className="me-2 h-1 w-28 overflow-hidden rounded-full bg-highlight"
            >
              <div className="h-full rounded-full bg-accent transition-[width] duration-200" style={{ width: `${percent}%` }} />
            </div>
            <span className="min-w-8 text-end text-meta text-muted-foreground tabular-nums">
              {install.totalBytes > 0 ? `${percent}%` : t("extensions.starting")}
            </span>
          </>
        )}
        {failed && (
          <Button disabled={offline || busy} onClick={startInstall}>
            {t("common.retry")}
          </Button>
        )}
        {!downloading && !failed && (row.status === "AVAILABLE" || row.status === "UPDATE") && (
          <Button disabled={offline || busy} onClick={startInstall}>
            {row.status === "UPDATE" ? t("extensions.update") : t("extensions.install")}
          </Button>
        )}
        {settingsSourceId && !downloading && <SettingsButton name={row.name} sourceId={settingsSourceId} />}
        {isInstalled(row) && !downloading && (
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button variant="ghost" size="icon" aria-label={t("common.actionsFor", { name: row.name })}>
                <MoreHorizontal />
              </Button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end">
              {hasSession && (
                <DropdownMenuItem onSelect={() => onRequestClearCookies(sources)}>{t("webMenu.clearCookies")}</DropdownMenuItem>
              )}
              <DropdownMenuItem variant="destructive" disabled={busy} onSelect={() => onRequestRemove(row)}>
                {t("common.remove")}
              </DropdownMenuItem>
            </DropdownMenuContent>
          </DropdownMenu>
        )}
      </div>
    </div>
  );
}

function SettingsButton({ name, sourceId }: { name: string; sourceId: string }) {
  const { t } = useI18n();
  return (
    <IconButton
      label={t("extensions.settingsNamed", { name })}
      tooltip={t("extensions.sourceSettings")}
      onClick={() => void rpc("openSourceSettings", { sourceId }).catch(() => {})}
    >
      <Settings2 />
    </IconButton>
  );
}

function installPercent(install: ExtensionInstallProgress): number {
  return install.totalBytes > 0 ? Math.min(100, Math.floor((install.bytesRead * 100) / install.totalBytes)) : 0;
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
        className="size-9 shrink-0 rounded-control bg-surface object-cover"
      />
    );
  }
  return (
    <div className="flex size-9 shrink-0 items-center justify-center rounded-control bg-surface text-meta font-semibold text-muted-foreground">
      {lang.slice(0, 2).toUpperCase() || <Puzzle className="size-4" />}
    </div>
  );
}

const repoInput = cn(textField, "mt-1 block w-full");
