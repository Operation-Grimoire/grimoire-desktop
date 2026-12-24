import { useEffect, useRef, useState } from "react";
import { X } from "lucide-react";
import { useI18n } from "../i18n";
import { readDesktopPrefs, useDesktopPrefs } from "../utils/desktopPrefs";
import { addRecentSearch, removeRecentSearch } from "../utils/recentSearches";
import { SearchPill } from "./SearchPill";
import { SuggestionField } from "./SuggestionField";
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

  return (
    <SuggestionField
      title={t("browse.recentSearches")}
      items={recent}
      open={showRecent}
      onClose={() => setActive(false)}
      onPick={search}
      inputRef={inputRef}
      titleAction={
        <button type="button" className={textAction} onClick={() => forget([])}>
          {t("common.clear")}
        </button>
      }
      itemAction={(q) => (
        <IconButton size="sm" label={t("browse.removeSearch", { query: q })} onClick={() => forget(removeRecentSearch(recent, q))}>
          <X />
        </IconButton>
      )}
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
    </SuggestionField>
  );
}
