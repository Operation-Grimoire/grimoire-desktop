import { useEffect, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { Cookie, Globe, LogIn } from "lucide-react";
import type { BrowseSource } from "../api/types";
import { clearSourceCookies, openSourceBrowser, sourceLoginOptions } from "../api/sourceBrowser";
import { ConfirmDialog } from "./ConfirmDialog";
import { useToast } from "./Toast";
import { useI18n } from "../i18n";

const ITEM =
  "flex w-full items-center gap-2.5 rounded-lg px-2.5 py-2 text-left text-[13px] text-[var(--text-primary)] transition-colors hover:bg-[var(--row-hover)] disabled:opacity-50";

/** Log in, open the source's website in the source browser, or clear its cookies. */
export function SourceWebMenu({ source, offline }: { source: BrowseSource; offline: boolean }) {
  const { showToast } = useToast();
  const { t } = useI18n();
  const [open, setOpen] = useState(false);
  const [confirmClear, setConfirmClear] = useState(false);
  const rootRef = useRef<HTMLDivElement>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const panelRef = useRef<HTMLDivElement>(null);
  const web = source.web;

  useEffect(() => {
    if (!open) return;
    panelRef.current?.querySelector<HTMLElement>('[role="menuitem"]:not(:disabled)')?.focus();
    const onDown = (e: MouseEvent) => {
      if (!rootRef.current?.contains(e.target as Node)) setOpen(false);
    };
    // Capture phase, so Escape closes only the menu and never reaches the app's "back" shortcut.
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Tab") {
        // Focus moves on as usual; the menu closes behind it.
        setOpen(false);
        return;
      }
      if (e.key === "Escape") {
        e.preventDefault();
        e.stopPropagation();
        setOpen(false);
        triggerRef.current?.focus();
        return;
      }
      const items = Array.from(panelRef.current?.querySelectorAll<HTMLButtonElement>('[role="menuitem"]:not(:disabled)') ?? []);
      if (items.length === 0) return;
      const at = items.indexOf(document.activeElement as HTMLButtonElement);
      const next =
        e.key === "ArrowDown" ? (at + 1) % items.length
        : e.key === "ArrowUp" ? (at <= 0 ? items.length - 1 : at - 1)
        : e.key === "Home" ? 0
        : e.key === "End" ? items.length - 1
        : -1;
      if (next < 0) return;
      e.preventDefault();
      e.stopPropagation();
      items[next].focus();
    };
    document.addEventListener("mousedown", onDown);
    window.addEventListener("keydown", onKey, true);
    return () => {
      document.removeEventListener("mousedown", onDown);
      window.removeEventListener("keydown", onKey, true);
    };
  }, [open]);

  if (!web) return null;

  const launch = (login: boolean) => {
    setOpen(false);
    const options = sourceLoginOptions(source);
    if (!options) return;
    const request = login
      ? options
      : { ...options, url: web.baseUrl, title: source.name, purpose: "browse" as const, successUrl: null };
    openSourceBrowser(request).catch((err) => showToast(String(err), "error"));
  };

  return (
    <div ref={rootRef} className="relative">
      <button
        ref={triggerRef}
        type="button"
        title={t("webMenu.title")}
        aria-label={t("webMenu.title")}
        aria-expanded={open}
        aria-haspopup="menu"
        onClick={() => setOpen((v) => !v)}
        className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
      >
        <Globe className="h-3.5 w-3.5" />
      </button>
      {open && (
        <div
          ref={panelRef}
          role="menu"
          aria-label={t("webMenu.website", { source: source.name })}
          className="absolute right-0 top-10 z-30 w-[240px] rounded-xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-1.5 shadow-2xl"
        >
          {web.loginUrl && (
            <button type="button" role="menuitem" disabled={offline} className={ITEM} onClick={() => launch(true)}>
              <LogIn className="h-3.5 w-3.5 text-[var(--text-secondary)]" />
              {t("webMenu.logIn")}
            </button>
          )}
          <button type="button" role="menuitem" disabled={offline} className={ITEM} onClick={() => launch(false)}>
            <Globe className="h-3.5 w-3.5 text-[var(--text-secondary)]" />
            {t("webMenu.openWindow")}
          </button>
          <button
            type="button"
            role="menuitem"
            className={ITEM}
            onClick={() => {
              // Keep focus on a mounted control, so the dialog returns it to the menu button.
              triggerRef.current?.focus();
              setOpen(false);
              setConfirmClear(true);
            }}
          >
            <Cookie className="h-3.5 w-3.5 text-[var(--text-secondary)]" />
            {t("webMenu.clearCookies")}
          </button>
        </div>
      )}
      {/* The header's backdrop blur would trap a fixed dialog inside it. */}
      {confirmClear && createPortal(
        <ConfirmDialog
          title={t("webMenu.clearTitle", { source: source.name })}
          message={t("webMenu.clearMessage", { site: web.site })}
          confirmLabel={t("webMenu.clearCookies")}
          tone="danger"
          onCancel={() => setConfirmClear(false)}
          onConfirm={() => {
            setConfirmClear(false);
            clearSourceCookies(source)
              .then(() => showToast(t("webMenu.cleared", { source: source.name }), "success"))

              .catch((err) => showToast(String(err), "error"));
          }}
        />,
        document.body,
      )}
    </div>
  );
}
