import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { open } from "@tauri-apps/plugin-dialog";
import { MoreHorizontal, Puzzle, SearchX, Settings2, Trash2, X } from "lucide-react";
import type { BrowseSource, ExtensionInstallProgress, ExtensionRow, ReaderState } from "../api/types";
import { formatPercent } from "../utils/format";
import { repositoryReview, type RepositoryDraft } from "../utils/repository";
import { coverUrl, rpc, userError } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { ModalDialog } from "../components/ModalDialog";
import { ConfirmDialog } from "../components/ConfirmDialog";
import { EmptyState } from "../components/EmptyState";
import { FilterChip } from "../components/FilterChip";
import { FiltersButton } from "../components/FiltersButton";
import { InfoTip } from "../components/InfoTip";
import { ToggleSwitch } from "../components/ToggleSwitch";
import { PageToolbar } from "../components/PageToolbar";
import { SourceIcon } from "../components/SourceIcon";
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
import { takeError } from "../utils/inlineError";
import { configurableSourceFor } from "../utils/sourceSettings";
import { hasSourceSession, sourcesOfPackage } from "../utils/sourceSession";
import { ClearSourceCookiesDialog } from "../components/SourceSession";
import {
  CustomRepoReviewDialog,
  ExtensionSyncOffersCard,
  OfficialOfferDialog,
} from "../components/ExtensionSyncOffers";
import { useI18n, type MessageKey } from "../i18n";
import {
  groupExtensions,
  isInstalled,
  languageChoices,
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
  ALL: { title: "extensions.emptyAll" },
  INSTALLED: { title: "extensions.emptyInstalled" },
  AVAILABLE: { title: "extensions.emptyAvailable", subtitle: "extensions.emptyAvailableHint" },
  UPDATES: { title: "extensions.emptyUpdates" },
};

export function ExtensionsView({
  state,
  coverBaseUrl,
  repoLink,
  setRepoLink,
  initialSearch,
  onConsumeInitialSearch,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
  repoLink: RepositoryDraft | null;
  setRepoLink: (draft: RepositoryDraft | null) => void;
  initialSearch?: { query: string; seq: number } | null;
  onConsumeInitialSearch?: () => void;
}) {
  const { t } = useI18n();
  const [query, setQuery] = useState(() => initialSearch?.query ?? "");
  const [section, setSection] = useState<ExtensionSection>("ALL");
  const [adultFilter, setAdultFilter] = useState<AdultFilter>("ALL");
  const [prefs, updatePrefs] = useDesktopPrefs();
  const [showRepos, setShowRepos] = useState(false);
  const [addingRepo, setAddingRepo] = useState(false);
  const [repoName, setRepoName] = useState("");
  const [repoUrl, setRepoUrl] = useState("");
  const [repoKey, setRepoKey] = useState("");
  const [reviewingOfferId, setReviewingOfferId] = useState<string | null>(null);
  const hiddenShelvesLocked = (state.hasHiddenShelves || state.hiddenShelfPinConfigured) && !state.hiddenShelvesUnlocked;
  const [offerToken, setOfferToken] = useState<string | null>(null);
  const visibleExtensionSync = hiddenShelvesLocked || !state.cloud?.extensionSyncAvailable ? null : state.extensionSync;
  const activeReviewOffer = visibleExtensionSync?.offers.find(
    (o) => o.token === reviewingOfferId && (o.alreadyEnrolled || o.reviewed),
  );
  const validPrefill = !offerToken || visibleExtensionSync?.offers.some(
    (offer) => offer.token === offerToken && offer.reviewed && offer.indexUrl === repoUrl,
  );
  const pending = state.pendingRepository?.offerToken && (!validPrefill || state.pendingRepository.offerToken !== offerToken)
    ? null : state.pendingRepository;
  const review = pending && repositoryReview(pending);
  const consumedSearchSeq = useRef(0);
  useEffect(() => {
    if (!initialSearch || initialSearch.seq <= consumedSearchSeq.current) return;
    consumedSearchSeq.current = initialSearch.seq;
    setQuery(initialSearch.query);
    setSection("ALL");
    setAdultFilter("ALL");
    onConsumeInitialSearch?.();
  }, [initialSearch, onConsumeInitialSearch]);
  useEffect(() => {
    if (!repoLink) return;
    setOfferToken(null);
    setRepoName(repoLink.name);
    setRepoUrl(repoLink.indexUrl);
    setRepoKey(repoLink.publicKey);
    setAddingRepo(true);
    setShowRepos(true);
    setRepoLink(null);
  }, [repoLink, setRepoLink]);

  // Checking or trusting a repository can fail only in its own form, so the reason belongs there.
  const [repoError, setRepoError] = useState<string | null>(null);
  const [confirmingRepo, setConfirmingRepo] = useState(false);
  const awaitingRepo = useRef(false);
  // Every message from the engine carries a new copy of the repository; only its address tells that the step changed.
  useEffect(() => {
    awaitingRepo.current = false;
  }, [pending?.indexUrl]);
  useLayoutEffect(() => {
    if (!awaitingRepo.current || !state.error) return;
    awaitingRepo.current = false;
    setConfirmingRepo(false);
    setRepoError(userError(state.error));
    takeError(state.error);
  }, [state.error]);
  // Clearing the prefill only after the trust operation succeeds keeps the form and avoids cancelling it while it waits.
  useEffect(() => {
    if (!confirmingRepo || state.busy || state.pendingRepository) return;
    setConfirmingRepo(false);
    setRepoName("");
    setOfferToken(null);
    setRepoUrl("");
    setRepoKey("");
    setAddingRepo(false);
    awaitingRepo.current = false;
  }, [confirmingRepo, state.busy, state.pendingRepository]);
  const sendRepo = (method: string, params: Record<string, unknown>) => {
    setRepoError(null);
    awaitingRepo.current = true;
    return rpc(method, params);
  };
  const repoFailure = repoError && (
    <p id="repo-error" role="alert" className="text-meta wrap-anywhere text-destructive select-text">{repoError}</p>
  );

  const clearPrefill = () => {
    setConfirmingRepo(false);
    setOfferToken(null);
    setRepoName("");
    setRepoUrl("");
    setRepoKey("");
    setAddingRepo(false);
    setRepoError(null);
    awaitingRepo.current = false;
  };
  useLayoutEffect(() => {
    if (offerToken && !validPrefill) clearPrefill();
    if (state.pendingRepository?.offerToken && !pending) void rpc("cancelRepository").catch(() => {});
  }, [offerToken, validPrefill, pending, state.pendingRepository?.offerToken]);

  const openRepos = (adding: boolean) => {
    setAddingRepo(adding);
    setShowRepos(true);
  };
  const closeRepos = () => {
    if (offerToken) clearPrefill();
    setShowRepos(false);
    setAddingRepo(false);
    setRepoError(null);
    awaitingRepo.current = false;
  };

  const [dismissedNotice, setDismissedNotice] = useState<string | null>(null);
  useEffect(() => {
    if (!state.extensionNotice) setDismissedNotice(null);
  }, [state.extensionNotice]);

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
  const { installed, updates, available, updateCount } = groups;
  const languages = languageChoices(groups.languages, contentLanguages);
  const installedWithoutUpdates = useMemo(
    () => installed.filter((r) => r.status !== "UPDATE"),
    [installed],
  );
  const activeFilterCount = (contentLanguages.length > 0 ? 1 : 0) + (adultFilter !== "ALL" ? 1 : 0);
  const narrowed = activeFilterCount > 0 || query.trim() !== "";

  const clearFilters = () => {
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
                <FiltersButton label={t("browse.filters")} count={activeFilterCount} labelClassName="@max-[560px]/header:hidden" />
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
                          state={contentLanguages.includes(code)}
                          onClick={() => updatePrefs({ contentLanguages: toggleContentLanguage(contentLanguages, code) })}
                        />
                      ))}
                    </div>
                  </>
                )}

                {activeFilterCount > 0 && (
                  <button type="button" onClick={clearFilters} className={cn(textAction, "mt-3")}>
                    {t("common.clearFilters")}
                  </button>
                )}
              </PopoverContent>
            </Popover>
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
              <DropdownMenuItem onSelect={() => openRepos(false)}>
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
        {updateCount > 0 && (
          <Button
            variant="primary"
            className="ms-auto"
            disabled={state.offline || state.busy}
            onClick={() => void rpc("updateAllExtensions").catch(() => {})}
          >
            {t("extensions.updateAll")}
          </Button>
        )}
      </PageToolbar>

      <div className={pageScroll}>
        <div className={cn(pageColumn, "flex flex-col gap-6")}>
          {state.extensionNotice && state.extensionNotice !== dismissedNotice && (
            <div className="flex items-start gap-2 rounded-surface bg-accent-soft py-1.5 ps-4 pe-1.5 text-body text-foreground">
              <p role="status" className="min-w-0 flex-1 py-1 whitespace-pre-line wrap-anywhere">{state.extensionNotice.split("\n").map((line) => userError(line)).join("\n")}</p>
              <IconButton size="sm" label={t("controls.dismissNotification")} onClick={() => setDismissedNotice(state.extensionNotice)}>
                <X />
              </IconButton>
            </div>
          )}

          {state.offline && (
            <p className="text-body text-muted-foreground">{t("extensions.offlineNote")}</p>
          )}

          {visibleExtensionSync && (
            <ExtensionSyncOffersCard
              sync={visibleExtensionSync}
              coverBaseUrl={coverBaseUrl}
              offline={state.offline}
              busy={state.busy}
              onRestore={() => void rpc("restoreSyncedOffers", { token: visibleExtensionSync.restoreToken }).catch(() => {})}
              onReviewOffer={(offer) => {
                setReviewingOfferId(offer.token);
                if (!offer.alreadyEnrolled) void rpc("reviewSyncedOffer", { token: offer.token }).catch(() => {});
              }}
              onInstallSingle={(offer, ext) =>
                void rpc("acceptSyncedOffer", { token: offer.token, pkgs: [ext.pkg] }).catch(() => {})
              }
              onDismissSingle={(offer) =>
                void rpc("dismissSyncedOffer", { token: offer.token }).catch(() => {})
              }
            />
          )}

          {visibleCount === 0 ? (
            narrowed ? (
              <EmptyState
                icon={SearchX}
                title={t("extensions.noMatch")}
                actionLabel={t("extensions.clearSearchAndFilters")}
                onAction={() => {
                  setQuery("");
                  clearFilters();
                }}
              />
            ) : (
              <EmptyState
                icon={Puzzle}
                title={t(EMPTY_SECTION[section].title)}
                subtitle={EMPTY_SECTION[section].subtitle && t(EMPTY_SECTION[section].subtitle)}
                {...(section === "ALL"
                  ? { actionLabel: t("extensions.addCustomRepo"), onAction: () => openRepos(true) }
                  : section === "AVAILABLE"
                    ? { actionLabel: t("extensions.repositories"), onAction: () => openRepos(false) }
                    : section === "INSTALLED" && available.length > 0
                      ? { actionLabel: t("extensions.showAvailable"), onAction: () => setSection("AVAILABLE") }
                      : {})}
              />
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
                <SourceIcon name={state.localExtension} src={null} size="lg" />
                <span dir="auto" title={state.localExtension} className="min-w-0 flex-1 truncate text-body font-medium text-foreground">{state.localExtension}</span>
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
                {repoFailure}
                <div className="flex flex-wrap justify-end gap-2">
                  <Button
                    disabled={state.busy || confirmingRepo}
                    onClick={() => {
                      setConfirmingRepo(false);
                      setRepoError(null);
                      void rpc("cancelRepository").catch(() => {});
                    }}
                  >
                    {t("common.cancel")}
                  </Button>
                  <Button variant="primary" disabled={state.busy || confirmingRepo}
                    onClick={() => {
                      setConfirmingRepo(true);
                      void sendRepo("confirmRepository", { acceptUnsigned: !review.verified }).catch(() => setConfirmingRepo(false));
                    }}>
                    {t("extensions.trustAndAdd")}
                  </Button>
                </div>
              </div>
            ) : (
              <>
                {state.cloud?.extensionSyncAvailable && state.cloud.extensionSyncLimit && (
                  <div role="status" className="rounded-control bg-highlight px-3 py-2 text-body">
                    <p className="font-medium text-foreground">
                      {t(state.cloud.extensionSyncLimit.kind === "repos" ? "extSync.repoLimit" : "extSync.sourceLimit")}
                    </p>
                    <p className="text-meta text-muted-foreground">
                      {t(state.cloud.extensionSyncLimit.kind === "repos" ? "extSync.repoLimitNote" : "extSync.sourceLimitNote",
                        { limit: state.cloud.extensionSyncLimit.limit })}
                    </p>
                  </div>
                )}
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
                          {state.cloud?.extensionSyncAvailable && repo.localOnly && (
                            <div className="mt-0.5 text-meta text-muted-foreground">{t("extSync.local")}</div>
                          )}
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

                {addingRepo && validPrefill ? (
                  <form
                    className="flex flex-col gap-3 text-meta text-muted-foreground"
                    onSubmit={(e) => {
                      e.preventDefault();
                      void sendRepo("checkRepository", {
                        name: repoName.trim(), indexUrl: repoUrl, offerToken: offerToken ?? undefined, publicKey: repoKey.trim(),
                      }).catch(() => {});
                    }}
                  >
                    <h3 className="text-body font-semibold text-foreground">{t("extensions.addCustomRepo")}</h3>
                    <div>
                      <label>
                        {t("extensions.indexUrl")}
                        <input
                          dir="ltr"
                          autoFocus
                          aria-invalid={repoError ? true : undefined}
                          aria-describedby={repoError ? "repo-error" : undefined}
                          className={cn(repoInput, "mb-1")}
                          type="url"
                          readOnly={!!offerToken}
                          value={repoUrl}
                          onChange={(e) => setRepoUrl(e.target.value)}
                        />
                      </label>
                      {repoFailure}
                    </div>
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

      {activeReviewOffer && !showRepos && (
        activeReviewOffer.alreadyEnrolled ? (
          <OfficialOfferDialog
            key={activeReviewOffer.token}
            offer={activeReviewOffer}
            coverBaseUrl={coverBaseUrl}
            busy={state.busy}
            onInstallSelected={(pkgs) => {
              setReviewingOfferId(null);
              void rpc("acceptSyncedOffer", { token: activeReviewOffer.token, pkgs }).catch(() => {});
            }}
            onDismiss={() => {
              setReviewingOfferId(null);
              void rpc("dismissSyncedOffer", { token: activeReviewOffer.token }).catch(() => {});
            }}
            onClose={() => setReviewingOfferId(null)}
          />
        ) : (
          <CustomRepoReviewDialog
            key={activeReviewOffer.token}
            offer={activeReviewOffer}
            coverBaseUrl={coverBaseUrl}
            busy={state.busy}
            onConfirm={(pkgs) => {
              setReviewingOfferId(null);
              void rpc("acceptSyncedOffer", { token: activeReviewOffer.token, pkgs }).catch(() => {});
            }}
            onAddWithKey={() => {
              setReviewingOfferId(null);
              setOfferToken(activeReviewOffer.token);
              setRepoName(activeReviewOffer.name);
              setRepoUrl(activeReviewOffer.indexUrl ?? "");
              setRepoKey("");
              setAddingRepo(true);
              setShowRepos(true);
            }}
            onDismiss={() => {
              setReviewingOfferId(null);
              void rpc("dismissSyncedOffer", { token: activeReviewOffer.token }).catch(() => {});
            }}
            onClose={() => setReviewingOfferId(null)}
          />
        )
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
      <SourceIcon name={row.name} src={iconSrc} size="lg" />
      <div className="min-w-0 flex-1">
        <div className="flex min-w-0 items-center gap-2">
          <span dir="auto" title={row.name} className="truncate text-body font-medium text-foreground">{row.name}</span>
          {row.adult && <Badge variant="destructive">18+</Badge>}
        </div>
        <div className="flex gap-x-4 text-meta text-muted-foreground">
          <span>{languageLabel(row.lang)}</span>
          {version && <bdi dir="ltr" className="truncate tabular-nums">{version}</bdi>}
        </div>
        {row.reason && <div className="text-meta text-warn">{row.reason}</div>}
        {failed && (
          <div role="alert" className="text-meta text-destructive">
            {userError(install.error)}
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
            {/* A fixed width, so the bars of several downloads start at one place. */}
            <span className="w-20 truncate text-end text-meta text-muted-foreground tabular-nums">
              {install.totalBytes > 0 ? formatPercent(percent) : t("extensions.starting")}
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
        {/* Installed rows keep both places, so their buttons line up whichever one a row uses. */}
        {isInstalled(row) && (
          <span className="flex size-8 shrink-0">
            {settingsSourceId && !downloading && <SettingsButton name={row.name} sourceId={settingsSourceId} />}
          </span>
        )}
        {isInstalled(row) && (
          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <Button variant="ghost" size="icon" className={cn(downloading && "invisible")} aria-label={t("common.actionsFor", { name: row.name })}>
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

const repoInput = cn(textField, "mt-1 block w-full");
