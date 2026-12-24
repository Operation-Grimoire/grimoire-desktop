import { useState } from "react";
import { Globe } from "lucide-react";
import type { BrowseSource } from "../api/types";
import { openSourceBrowser, sourceLoginOptions } from "../api/sourceBrowser";
import { ClearSourceCookiesDialog } from "./SourceSession";
import { useToast } from "./Toast";
import { useI18n } from "../i18n";
import { hasSourceSession } from "../utils/sourceSession";
import { IconButton } from "@/components/ui/icon-button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";

/** Sign in, open the website or clear its cookies: the same items in every menu about a source. */
export function SourceWebItems({ source, offline, onClear }: { source: BrowseSource; offline: boolean; onClear: () => void }) {
  const { showToast } = useToast();
  const { t } = useI18n();
  const web = source.web;
  if (!web) return null;
  const launch = (login: boolean) => {
    const options = sourceLoginOptions(source);
    if (!options) return;
    const request = login
      ? options
      : { ...options, url: web.baseUrl, title: source.name, purpose: "browse" as const, successUrl: null };
    openSourceBrowser(request).catch((err) => showToast(String(err), "error"));
  };
  return (
    <>
      {web.loginUrl && (
        <DropdownMenuItem disabled={offline} onSelect={() => launch(true)}>
          {t("webMenu.logIn")}
        </DropdownMenuItem>
      )}
      <DropdownMenuItem disabled={offline} onSelect={() => launch(false)}>
        {t("webMenu.openWindow")}
      </DropdownMenuItem>
      {hasSourceSession(source) && <DropdownMenuItem onSelect={onClear}>{t("webMenu.clearCookies")}</DropdownMenuItem>}
    </>
  );
}

/**
 * Sign in, open the source's website in the source browser, or clear its cookies. While the site holds live cookies
 * (a sign-in or a passed browser check), the button carries a dot and the menu says so.
 */
export function SourceWebMenu({ source, offline }: { source: BrowseSource; offline: boolean }) {
  const { t } = useI18n();
  const [confirmClear, setConfirmClear] = useState(false);
  const web = source.web;
  if (!web) return null;

  const signedIn = hasSourceSession(source);
  const title = t("webMenu.title");

  return (
    <>
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <IconButton label={signedIn ? t("sourceSession.optionLabel", { source: title }) : title} className="relative">
            <Globe />
            {signedIn && (
              <span
                aria-hidden
                data-slot="session-dot"
                className="absolute end-1.5 top-1.5 size-2 rounded-full bg-accent ring-2 ring-background"
              />
            )}
          </IconButton>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end" className="w-60" aria-label={t("webMenu.website", { source: source.name })}>
          {signedIn && (
            <>
              <DropdownMenuLabel className="font-normal text-muted-foreground">
                <span className="flex items-center gap-1.5 text-meta font-medium text-foreground">
                  <span aria-hidden className="size-2 shrink-0 rounded-full bg-accent" />
                  {t("sourceSession.active")}
                </span>
                <span className="mt-0.5 block">{t("sourceSession.signedInHint", { site: web.site })}</span>
              </DropdownMenuLabel>
              <DropdownMenuSeparator />
            </>
          )}
          <SourceWebItems source={source} offline={offline} onClear={() => setConfirmClear(true)} />
        </DropdownMenuContent>
      </DropdownMenu>
      {confirmClear && (
        <ClearSourceCookiesDialog name={source.name} sources={[source]} onClose={() => setConfirmClear(false)} />
      )}
    </>
  );
}
