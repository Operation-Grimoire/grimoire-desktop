import { useI18n } from "../i18n";
import { useState } from "react";
import { BadgeCheck, MonitorSmartphone, ShieldAlert, ShieldCheck } from "lucide-react";
import type { ExtensionSyncOffersState, SyncedExtensionItem, SyncedRepoOffer } from "../api/types";
import { coverUrl } from "../api/client";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Checkbox } from "@/components/ui/checkbox";
import { InfoTip } from "./InfoTip";
import { ModalDialog } from "./ModalDialog";
import { SourceIcon } from "./SourceIcon";
import { languageLabel } from "../utils/extensionFilters";

function Origin({ offer }: { offer: SyncedRepoOffer }) {
  const { t } = useI18n();
  return offer.official ? (
    <span className="inline-flex items-center gap-1">
      <BadgeCheck aria-hidden className="size-4 shrink-0 text-accent" />
      {t("extSync.official")}
    </span>
  ) : (
    <span className="flex min-w-0 flex-wrap items-baseline gap-x-2">
      <bdi className="truncate">{offer.name}</bdi>
      <bdi dir="ltr" className="break-all text-meta text-muted-foreground">{offer.host}</bdi>
    </span>
  );
}

/**
 * Quiet offer card shown at the top of Extensions when another signed-in device has
 * compatible repositories or extensions not yet present on this computer.
 */
export function ExtensionSyncOffersCard({
  sync,
  coverBaseUrl,
  offline,
  busy,
  onReviewOffer,
  onInstallSingle,
  onDismissSingle,
  onRestore,
}: {
  sync: ExtensionSyncOffersState;
  coverBaseUrl: string | null;
  offline: boolean;
  busy: boolean;
  onReviewOffer: (offer: SyncedRepoOffer) => void;
  onInstallSingle: (offer: SyncedRepoOffer, ext: SyncedExtensionItem) => void;
  onDismissSingle: (offer: SyncedRepoOffer) => void;
  onRestore: () => void;
}) {
  const { t } = useI18n();
  if (sync.offers.length === 0 && sync.hiddenCount === 0) return null;
  const unavailableCount = sync.unavailableOnDesktopCount ?? 0;

  const singleTrustedOffer =
    sync.offers.length === 1 &&
    sync.offers[0].alreadyEnrolled &&
    sync.offers[0].extensions.length === 1
      ? { offer: sync.offers[0], ext: sync.offers[0].extensions[0] }
      : null;

  return (
    <section
      aria-label={t("extSync.from")}
      data-extension-sync-card="true"
      className="rounded-surface border border-border bg-surface px-4 py-3"
    >
      <div className="flex items-center gap-2">
        <MonitorSmartphone aria-hidden="true" className="size-4 shrink-0 text-faint" />
        <h2 className="text-body font-semibold text-foreground">{t("extSync.from")}</h2>
      </div>

      {singleTrustedOffer ? (
        <div className="mt-2.5 flex flex-wrap items-center gap-3">
          <div className="flex min-w-0 flex-1 items-center gap-3">
            <SourceIcon
              name={singleTrustedOffer.ext.name}
              src={coverUrl(coverBaseUrl, singleTrustedOffer.ext.iconUrl)}
              size="lg"
            />
            <div className="min-w-0 flex-1">
              <div className="flex min-w-0 items-center gap-2">
                <span dir="auto" className="truncate text-body font-medium text-foreground">
                  {singleTrustedOffer.ext.name}
                </span>
                {singleTrustedOffer.ext.adult && <Badge variant="destructive">18+</Badge>}
              </div>
              <div className="flex flex-wrap gap-x-4 text-meta text-muted-foreground">
                <span>{languageLabel(singleTrustedOffer.ext.lang)}</span>
                {singleTrustedOffer.ext.version && (
                  <bdi dir="ltr" className="tabular-nums">
                    {singleTrustedOffer.ext.version}
                  </bdi>
                )}
                <Origin offer={singleTrustedOffer.offer} />
              </div>
            </div>
          </div>
          <div className="flex shrink-0 items-center gap-1.5">
            <Button
              variant="ghost"
              size="sm"
              disabled={busy}
              onClick={() => onDismissSingle(singleTrustedOffer.offer)}
            >
              {t("extSync.decline")}
            </Button>
            <Button
              variant="secondary"
              size="sm"
              className="bg-popover"
              disabled={offline || busy}
              onClick={() => onInstallSingle(singleTrustedOffer.offer, singleTrustedOffer.ext)}
            >
              {t("extensions.install")}
            </Button>
          </div>
        </div>
      ) : sync.offers.length > 0 ? (
        <div className="mt-2 -mx-2 flex flex-col gap-0.5">
          {sync.offers.map((offer) => (
            <div
              key={offer.repoId}
              className="flex min-h-12 flex-wrap items-center gap-2 rounded-control px-2 py-1.5 transition-colors hover:bg-highlight"
            >
              {offer.alreadyEnrolled && offer.extensions.length === 1 && (
                <SourceIcon name={offer.extensions[0].name} src={coverUrl(coverBaseUrl, offer.extensions[0].iconUrl)} size="md" />
              )}
              <div className="min-w-0 flex-1 basis-36">
                <div className="truncate text-body font-medium text-foreground">
                  {offer.alreadyEnrolled ? <Origin offer={offer} /> : <bdi>{offer.name}</bdi>}
                </div>
                {offer.alreadyEnrolled ? (
                  <div className="truncate text-meta text-muted-foreground">
                    {offer.extensions.map((ext) => ext.name).join(", ")}
                  </div>
                ) : (
                  <div className="flex flex-wrap gap-x-4 text-meta text-muted-foreground">
                    {offer.host && (
                      <span dir="ltr" className="truncate">
                        {offer.host}
                      </span>
                    )}
                    <span className="shrink-0">{t("extensions.repoSummary", { count: offer.extensions.length })}</span>
                  </div>
                )}
              </div>
              {offer.conflict && <p className="basis-full text-meta text-warn">{t("extSync.conflict")}</p>}
              <div className="ms-auto flex flex-wrap gap-1.5">
                <Button variant="ghost" size="sm" disabled={busy} onClick={() => onDismissSingle(offer)}>
                  {t("extSync.decline")}
                </Button>
                {!offer.conflict && (
                  <Button
                    variant="secondary"
                    size="sm"
                    className="bg-popover"
                    disabled={offline || busy}
                    onClick={() => offer.alreadyEnrolled && offer.extensions.length === 1
                      ? onInstallSingle(offer, offer.extensions[0]) : onReviewOffer(offer)}
                  >
                    {t(offer.alreadyEnrolled && offer.extensions.length === 1 ? "extensions.install" : "extSync.review")}
                  </Button>
                )}
              </div>
            </div>
          ))}
        </div>
      ) : null}

      {sync.hiddenCount > 0 && (
        <div className="mt-2 flex items-center justify-between gap-3 border-t border-border pt-2 text-meta text-muted-foreground">
          <span>{t("extSync.dismissed")} ({sync.hiddenCount})</span>
          <Button size="sm" variant="ghost" disabled={busy} onClick={onRestore}>{t("controls.restore")}</Button>
        </div>
      )}
      {sync.offers.length > 0 && unavailableCount > 0 && (
        <p className="mt-3 text-meta text-muted-foreground">
          {t("extSync.unavailable")}
        </p>
      )}
    </section>
  );
}

/** Checklist modal for installing offered extensions from the built-in official repository. */
export function OfficialOfferDialog({
  offer,
  coverBaseUrl,
  busy,
  onInstallSelected,
  onDismiss,
  onClose,
}: {
  offer: SyncedRepoOffer;
  coverBaseUrl: string | null;
  busy: boolean;
  onInstallSelected: (pkgs: string[]) => void;
  onDismiss: () => void;
  onClose: () => void;
}) {
  const { t } = useI18n();
  const [selected, setSelected] = useState<Set<string>>(
    () => new Set(offer.extensions.map((ext) => ext.pkg)),
  );

  const toggle = (pkg: string) => {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(pkg)) next.delete(pkg);
      else next.add(pkg);
      return next;
    });
  };

  return (
    <ModalDialog
      title={t("extSync.installFrom", { name: offer.official ? t("extSync.official") : offer.name })}
      onClose={onClose}
      widthClass="w-[480px] max-w-[calc(100vw-32px)]"
      footerClass="flex-wrap gap-2 pt-2"
      dataAttributes={{ "data-official-offer-dialog": "true" }}
      footer={
        <>
          <Button variant="ghost" className="-ms-3" disabled={busy} onClick={onDismiss}>
            {t("extSync.decline")}
          </Button>
          <div className="ms-auto flex max-w-full flex-wrap items-center gap-2">
            <Button
              variant="primary"
              disabled={busy || selected.size === 0}
              onClick={() => onInstallSelected([...selected])}
            >
              {t("extSync.install")}
            </Button>
          </div>
        </>
      }
    >
      <Origin offer={offer} />
      <p className="mb-3 mt-1 text-body text-muted-foreground">
        {t("extSync.choose")}
      </p>
      <ExtensionChecklist
        extensions={offer.extensions}
        selected={selected}
        coverBaseUrl={coverBaseUrl}
        onToggle={toggle}
      />
    </ModalDialog>
  );
}

/** Single review modal for an un-enrolled custom repository and its offered extensions. */
export function CustomRepoReviewDialog({
  offer,
  coverBaseUrl,
  busy,
  onConfirm,
  onAddWithKey,
  onDismiss,
  onClose,
}: {
  offer: SyncedRepoOffer;
  coverBaseUrl: string | null;
  busy: boolean;
  onConfirm: (pkgs: string[]) => void;
  onAddWithKey: () => void;
  onDismiss: () => void;
  onClose: () => void;
}) {
  const verified = offer.verified === true && Boolean(offer.fingerprint?.trim());
  const { t } = useI18n();
  const [selected, setSelected] = useState<Set<string>>(
    () => new Set(offer.extensions.map((ext) => ext.pkg)),
  );

  const toggle = (pkg: string) => {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(pkg)) next.delete(pkg);
      else next.add(pkg);
      return next;
    });
  };

  return (
    <ModalDialog
      title={t("extensions.reviewRepo")}
      onClose={onClose}
      widthClass="w-[520px] max-w-[calc(100vw-32px)]"
      footerClass="flex-wrap gap-2 pt-2"
      dataAttributes={{ "data-custom-repo-review-dialog": verified ? "signed" : "unverified" }}
      footer={
        <>
          <Button variant="ghost" className="-ms-3" disabled={busy} onClick={onDismiss}>
            {t("extSync.decline")}
          </Button>
          <div className="ms-auto flex max-w-full flex-wrap items-center gap-2">
            {verified ? (
              <Button
                variant="primary"
                className="h-auto min-h-8 max-w-full py-1 whitespace-normal"
                disabled={busy || (offer.extensions.length > 0 && selected.size === 0)}
                onClick={() => onConfirm([...selected])}
              >
                {t(offer.extensions.length ? "extSync.trust" : "extensions.trustAndAdd")}
              </Button>
            ) : (
              <Button
                variant="secondary"
                className="h-auto min-h-8 max-w-full py-1 whitespace-normal"
                disabled={busy || (offer.extensions.length > 0 && selected.size === 0)}
                onClick={() => onConfirm([...selected])}
              >
                {t(offer.extensions.length ? "extSync.unsigned" : "extensions.trustAndAdd")}
              </Button>
            )}
          </div>
        </>
      }
    >
      <div className="flex flex-col gap-4">
        <div>
          <div className="flex flex-wrap items-center gap-2">
            <h3 className="text-title font-semibold text-foreground">
              <bdi>{offer.official ? t("extSync.official") : offer.name}</bdi>
            </h3>
            {verified ? (
              <span className="inline-flex items-center gap-1 text-meta font-medium text-accent">
                <ShieldCheck aria-hidden="true" className="size-3.5 shrink-0" />
                {t("extSync.signed")}
              </span>
            ) : (
              <Badge variant="warn">{t("extensions.unverified")}</Badge>
            )}
          </div>
          {offer.address && (
            <p dir="ltr" className="mt-1 select-text break-all text-meta text-muted-foreground">
              {offer.address}
            </p>
          )}
        </div>

        {offer.warning && <p className="text-body text-warn">{t("extSync.conflict")}</p>}
        {verified && offer.fingerprint ? (
          <div className="rounded-control bg-surface px-3 py-2.5">
            <div className="flex items-center gap-1 text-caption font-medium text-muted-foreground">
              <span>{t("extSync.fingerprint")}</span>
              <InfoTip text={t("extSync.compare")} />
            </div>
            <code
              dir="ltr"
              className="mt-1 block select-text break-all font-mono text-meta tracking-wide text-foreground"
            >
              {offer.fingerprint}
            </code>
          </div>
        ) : (
          <div role="alert" className="rounded-surface bg-warn-soft p-3.5">
            <div className="flex items-center gap-2 text-body font-semibold text-warn">
              <ShieldAlert aria-hidden="true" className="size-4 shrink-0" />
              <span>{t("extensions.unverified")}</span>
            </div>
            <p className="mt-1 text-body text-foreground">
              {t("extensions.unsignedWarning")}
            </p>
            <Button variant="primary" size="sm" className="mt-3" onClick={onAddWithKey}>
              {t("extSync.key")}
            </Button>
          </div>
        )}

        <div>
          {offer.extensions.length > 0 && (
            <h4 className="mb-1 text-meta font-medium text-muted-foreground">{t("extSync.from")}</h4>
          )}
          <ExtensionChecklist
            extensions={offer.extensions}
            selected={selected}
            coverBaseUrl={coverBaseUrl}
            onToggle={toggle}
          />
          {offer.unavailableCount && offer.unavailableCount > 0 ? (
            <p className="mt-2 text-meta text-muted-foreground">
              {t("extSync.unavailable")}
            </p>
          ) : null}
        </div>
      </div>
    </ModalDialog>
  );
}

function ExtensionChecklist({
  extensions,
  selected,
  coverBaseUrl,
  onToggle,
}: {
  extensions: SyncedExtensionItem[];
  selected: Set<string>;
  coverBaseUrl: string | null;
  onToggle: (pkg: string) => void;
}) {
  return (
    <div className="-mx-2.5 flex flex-col">
      {extensions.map((ext) => {
        const checked = selected.has(ext.pkg);
        return (
          <label
            key={ext.pkg}
            className="flex min-h-13 cursor-default items-center gap-3 rounded-surface px-2.5 py-2 transition-colors hover:bg-highlight"
          >
            <Checkbox checked={checked} onCheckedChange={() => onToggle(ext.pkg)} />
            <SourceIcon name={ext.name} src={coverUrl(coverBaseUrl, ext.iconUrl)} size="md" />
            <div className="min-w-0 flex-1">
              <div className="flex min-w-0 items-center gap-2">
                <span dir="auto" className="truncate text-body font-medium text-foreground">
                  {ext.name}
                </span>
                {ext.adult && <Badge variant="destructive">18+</Badge>}
              </div>
              <div className="flex gap-x-4 text-meta text-muted-foreground">
                <span>{languageLabel(ext.lang)}</span>
                {ext.version && (
                  <bdi dir="ltr" className="truncate tabular-nums">
                    {ext.version}
                  </bdi>
                )}
              </div>
            </div>
          </label>
        );
      })}
    </div>
  );
}
