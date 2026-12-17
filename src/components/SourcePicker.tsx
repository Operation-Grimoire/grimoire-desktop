import { useId, useMemo, useRef, useState, type KeyboardEvent, type ReactNode } from "react";
import { Check, ChevronDown, Globe2, Search } from "lucide-react";
import type { BrowseSource } from "../api/types";
import { hasSourceSession } from "../utils/sourceSession";
import { Badge } from "@/components/ui/badge";
import { Popover, PopoverContent, PopoverTrigger } from "@/components/ui/popover";
import { cn } from "@/lib/utils";
import { useI18n } from "../i18n";

/** The "All sources" entry: global search across every installed source. */
export const ALL_SOURCES = "all";

export interface SourcePickerGroup {
  key: string;
  label: string;
  sources: BrowseSource[];
}

/**
 * A searchable source list: All sources, then the pinned sources, then one group per language.
 * Replaces a native `<select>`, which can neither be searched nor show icons and sign-in state.
 */
export function SourcePicker({
  value,
  pinned,
  groups,
  hiddenCount,
  iconFor,
  onSelect,
}: {
  /** The open source's id, or [ALL_SOURCES]. */
  value: string;
  pinned: BrowseSource[];
  groups: SourcePickerGroup[];
  /** Sources left out by the content languages set in Extensions. */
  hiddenCount: number;
  iconFor: (source: BrowseSource) => string | null;
  onSelect: (value: string) => void;
}) {
  const { t } = useI18n();
  const listId = useId();
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState("");
  const [active, setActive] = useState(0);
  const listRef = useRef<HTMLDivElement>(null);

  const term = query.trim().toLocaleLowerCase();
  const sections = useMemo(() => {
    const match = (s: BrowseSource) => !term || s.name.toLocaleLowerCase().includes(term) || s.lang.toLowerCase() === term;
    const out: SourcePickerGroup[] = [];
    const pinnedShown = pinned.filter(match);
    if (pinnedShown.length > 0) out.push({ key: "pinned", label: t("browse.pinned"), sources: pinnedShown });
    for (const g of groups) {
      const shown = g.sources.filter(match);
      if (shown.length > 0) out.push({ ...g, sources: shown });
    }
    return out;
  }, [pinned, groups, term, t]);
  const showAll = !term || t("browse.allSources").toLocaleLowerCase().includes(term);
  // The keyboard order: All sources first, then every listed source.
  const order = useMemo(
    () => [...(showAll ? [ALL_SOURCES] : []), ...sections.flatMap((g) => g.sources.map((s) => s.sourceId))],
    [showAll, sections],
  );
  const current =
    value === ALL_SOURCES ? null : [...pinned, ...groups.flatMap((g) => g.sources)].find((s) => s.sourceId === value) ?? null;

  const pick = (id: string) => {
    setOpen(false);
    if (id !== value) onSelect(id);
  };

  const moveTo = (index: number) => {
    const next = Math.max(0, Math.min(order.length - 1, index));
    setActive(next);
    listRef.current
      ?.querySelector<HTMLElement>(`[data-option-index="${next}"]`)
      ?.scrollIntoView({ block: "nearest" });
  };

  const onKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (e.key === "ArrowDown") {
      e.preventDefault();
      moveTo(active + 1);
    } else if (e.key === "ArrowUp") {
      e.preventDefault();
      moveTo(active - 1);
    } else if (e.key === "Home" && !query) {
      e.preventDefault();
      moveTo(0);
    } else if (e.key === "End" && !query) {
      e.preventDefault();
      moveTo(order.length - 1);
    } else if (e.key === "Enter") {
      e.preventDefault();
      const id = order[active];
      if (id) pick(id);
    }
  };

  let index = 0;
  const option = (id: string, label: string, icon: ReactNode, extra?: ReactNode) => {
    const i = index++;
    const selected = id === value;
    return (
      <div
        key={id}
        id={`${listId}-${i}`}
        role="option"
        aria-selected={selected}
        data-option-index={i}
        data-active={i === active || undefined}
        onMouseMove={() => i !== active && setActive(i)}
        onClick={() => pick(id)}
        className="flex h-8 cursor-default items-center gap-2.5 rounded-control px-2 text-body text-foreground data-[active]:bg-highlight"
      >
        {icon}
        <span className="min-w-0 flex-1 truncate">{label}</span>
        {extra}
        <Check className={cn("size-3.5 shrink-0 text-accent", !selected && "invisible")} />
      </div>
    );
  };

  return (
    <Popover
      open={open}
      onOpenChange={(next) => {
        setOpen(next);
        if (next) {
          setQuery("");
          setActive(Math.max(0, value === ALL_SOURCES ? 0 : order.indexOf(value)));
        }
      }}
    >
      <PopoverTrigger asChild>
        <button
          type="button"
          role="combobox"
          aria-expanded={open}
          aria-controls={open ? listId : undefined}
          aria-label={t("browse.selectSource")}
          className="flex h-8 max-w-[260px] min-w-[180px] cursor-default items-center gap-2 rounded-control border border-border bg-secondary ps-2 pe-2.5 text-meta font-medium text-foreground transition-colors hover:border-border-strong data-[state=open]:border-ring"
        >
          {current ? <SourceIcon source={current} src={iconFor(current)} /> : <AllIcon />}
          <span className="min-w-0 flex-1 truncate text-start">{current ? current.name : t("browse.allSources")}</span>
          {current && hasSourceSession(current) && <SessionDot label={t("sourceSession.active")} />}
          <ChevronDown className="size-3.5 shrink-0 text-faint" />
        </button>
      </PopoverTrigger>
      <PopoverContent align="end" className="flex w-[300px] flex-col p-0" onOpenAutoFocus={(e) => e.preventDefault()}>
        <div className="flex items-center gap-2 border-b border-border px-3">
          <Search className="size-3.5 shrink-0 text-faint" />
          <input
            autoFocus
            type="text"
            role="searchbox"
            aria-label={t("browse.searchSources")}
            aria-controls={listId}
            aria-activedescendant={order.length > 0 ? `${listId}-${active}` : undefined}
            value={query}
            onChange={(e) => {
              setQuery(e.target.value);
              setActive(0);
            }}
            onKeyDown={onKeyDown}
            placeholder={t("browse.searchSources")}
            className="h-10 min-w-0 flex-1 bg-transparent text-body text-foreground outline-none placeholder:text-faint"
          />
        </div>
        <div ref={listRef} id={listId} role="listbox" aria-label={t("browse.selectSource")} className="max-h-[360px] overflow-y-auto p-1">
          {showAll && option(ALL_SOURCES, t("browse.allSources"), <AllIcon />)}
          {sections.map((group) => (
            <div key={group.key} role="group" aria-label={group.label} className="mt-1">
              <div className="px-2 pb-1 pt-1.5 text-caption font-semibold uppercase tracking-wider text-faint">{group.label}</div>
              {group.sources.map((s) =>
                option(
                  s.sourceId,
                  s.name,
                  <SourceIcon source={s} src={iconFor(s)} />,
                  hasSourceSession(s) ? <Badge variant="accent">{t("sourceSession.active")}</Badge> : null,
                ),
              )}
            </div>
          ))}
          {order.length === 0 && (
            <p className="px-2 py-3 text-meta text-muted-foreground">{t("browse.noSourceMatch", { query: query.trim() })}</p>
          )}
        </div>
        {hiddenCount > 0 && (
          <p className="border-t border-border px-3 py-2 text-caption text-faint">
            {t("browse.hiddenByLanguage", { count: hiddenCount })}
          </p>
        )}
      </PopoverContent>
    </Popover>
  );
}

function AllIcon() {
  return (
    <span className="flex size-5 shrink-0 items-center justify-center rounded-[5px] bg-accent-soft text-accent">
      <Globe2 className="size-3" />
    </span>
  );
}

/** The extension's icon, or its language code when the repository gives none. */
function SourceIcon({ source, src }: { source: BrowseSource; src: string | null }) {
  const [failed, setFailed] = useState(false);
  if (src && !failed) {
    return <img src={src} alt="" onError={() => setFailed(true)} className="size-5 shrink-0 rounded-[5px] object-cover" />;
  }
  return (
    <span className="flex size-5 shrink-0 items-center justify-center rounded-[5px] bg-highlight text-[9px] font-semibold uppercase text-muted-foreground">
      {source.lang.slice(0, 2)}
    </span>
  );
}

function SessionDot({ label }: { label: string }) {
  return <span role="img" aria-label={label} className="size-1.5 shrink-0 rounded-full bg-accent" />;
}
