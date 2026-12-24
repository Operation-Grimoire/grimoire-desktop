import { useEffect, useRef, useState, type KeyboardEvent } from "react";
import { X } from "lucide-react";
import { useI18n } from "../i18n";
import { readDesktopPrefs, useDesktopPrefs } from "../utils/desktopPrefs";
import { addRecentSearch, removeRecentSearch } from "../utils/recentSearches";
import { SearchPill } from "./SearchPill";
import { textAction } from "./page";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";

/**
 * The search across every source that leads Browse. It searches when submitted, never while typing, since each
 * search asks every source. The empty box lists the last searches, unless history is not recorded.
 */
export function BrowseSearchBox({
  query,
  recording,
  onSearch,
  onClear,
}: {
  /** The search now shown, or an empty string. */
  query: string;
  /** Off in incognito: searches are neither listed nor remembered. */
  recording: boolean;
  onSearch: (query: string) => void;
  onClear: () => void;
}) {
  const { t } = useI18n();
  const [prefs, updatePrefs] = useDesktopPrefs();
  const [draft, setDraft] = useState(query);
  const [active, setActive] = useState(false);
  const boxRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<HTMLInputElement>(null);
  const recent = recording ? prefs.recentSearches : [];
  const showRecent = active && !draft && recent.length > 0;
  const text = draft.trim();

  useEffect(() => {
    if (query) setDraft(query);
  }, [query]);

  const search = (value: string) => {
    const next = value.trim();
    if (!next) return;
    setDraft(next);
    setActive(false);
    if (recording) updatePrefs({ recentSearches: addRecentSearch(readDesktopPrefs().recentSearches, next) });
    onSearch(next);
  };
  const change = (value: string) => {
    setDraft(value);
    setActive(true);
    // Emptying the box is the way back to the start page.
    if (!value && query) onClear();
  };
  const forget = (recentSearches: string[]) => {
    updatePrefs({ recentSearches });
    inputRef.current?.focus();
  };

  const onKeyDown = (e: KeyboardEvent) => {
    if (!showRecent) return;
    if (e.key === "Escape") {
      e.preventDefault();
      e.stopPropagation();
      inputRef.current?.focus();
      setActive(false);
    } else if (e.key === "ArrowDown" || e.key === "ArrowUp") {
      e.preventDefault();
      const rows = Array.from(boxRef.current?.querySelectorAll<HTMLElement>("[data-recent-search]") ?? []);
      const at = rows.findIndex((row) => row.parentElement?.contains(document.activeElement));
      const next = e.key === "ArrowDown" ? Math.min(at + 1, rows.length - 1) : at - 1;
      (rows[next] ?? inputRef.current)?.focus();
    }
  };

  return (
    <div
      ref={boxRef}
      className="relative w-full"
      onKeyDownCapture={onKeyDown}
      onBlur={(e) => {
        if (!e.currentTarget.contains(e.relatedTarget)) setActive(false);
      }}
    >
      <SearchPill
        ref={inputRef}
        size="lg"
        value={draft}
        onChange={change}
        onSubmit={() => search(draft)}
        onActivate={() => setActive(true)}
        placeholder={t("browse.searchInstalled")}
        tourTarget="browse-search"
        trailing={
          text && text !== query ? (
            <Button variant="primary" onClick={() => search(draft)}>
              {t("common.search")}
            </Button>
          ) : null
        }
      />
      {showRecent && (
        <section
          aria-label={t("browse.recentSearches")}
          // Keeps the focus in the box, so a click on a row lands before the list closes.
          onMouseDown={(e) => e.preventDefault()}
          className="absolute inset-x-0 top-full z-30 mt-1.5 rounded-surface border border-border bg-popover p-1 shadow-popover"
        >
          <div className="flex h-8 items-center justify-between px-2.5">
            <h2 className="text-meta font-semibold text-muted-foreground">{t("browse.recentSearches")}</h2>
            <button type="button" className={textAction} onClick={() => forget([])}>
              {t("common.clear")}
            </button>
          </div>
          <ul>
            {recent.map((q) => (
              <li key={q} className="group flex items-center rounded-control pe-0.5 hover:bg-highlight focus-within:bg-highlight">
                <button
                  type="button"
                  data-recent-search
                  onClick={() => search(q)}
                  className="h-8 min-w-0 flex-1 cursor-default truncate px-2.5 text-start text-body text-foreground"
                >
                  {q}
                </button>
                <IconButton size="sm" label={t("browse.removeSearch", { query: q })} onClick={() => forget(removeRecentSearch(recent, q))}>
                  <X />
                </IconButton>
              </li>
            ))}
          </ul>
        </section>
      )}
    </div>
  );
}
