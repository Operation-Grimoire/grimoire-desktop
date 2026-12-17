import { useEffect, useId, useMemo, useRef, useState } from "react";
import {
  ArrowDown,
  ArrowUp,
  Check,
  ChevronRight,
  Loader2,
  Minus,
  RotateCcw,
  SlidersHorizontal,
} from "lucide-react";
import type { BrowseFilters, FilterEntry, FilterState, SortValue } from "../api/types";
import { rpc } from "../api/client";
import { useI18n, type MessageKey } from "../i18n";
import { OptionSelect } from "./OptionSelect";
import { Button } from "@/components/ui/button";
import { Checkbox } from "@/components/ui/checkbox";
import { Sheet, SheetContent, SheetFooter, SheetHeader, SheetTitle } from "@/components/ui/sheet";

/** Draft states, shaped like the entries; sent back as-is on Apply. */
interface Draft {
  state: FilterState;
  children: Draft[];
}

const toDraft = (entries: FilterEntry[], pick: "state" | "default"): Draft[] =>
  entries.map((e) => ({ state: e[pick], children: toDraft(e.children, pick) }));

const TRISTATE_LABEL: MessageKey[] = ["filters.any", "filters.include", "filters.exclude"];
/** Groups longer than this get a search box. */
const SEARCHABLE_GROUP = 12;

function sameState(a: FilterState, b: FilterState): boolean {
  if (a && typeof a === "object" && b && typeof b === "object") {
    return a.index === b.index && a.ascending === b.ascending;
  }
  return a === b;
}

function changedCount(entries: FilterEntry[], drafts: Draft[]): number {
  return entries.reduce((sum, e, i) => {
    const d = drafts[i];
    if (!d) return sum;
    if (e.kind === "GROUP") return sum + changedCount(e.children, d.children);
    if (e.kind === "HEADER" || e.kind === "SEPARATOR" || e.kind === "UNSUPPORTED") return sum;
    if (e.kind === "TEXT") return sum + (typeof d.state === "string" && d.state.trim() && d.state !== e.default ? 1 : 0);
    return sum + (sameState(d.state, e.default) ? 0 : 1);
  }, 0);
}

/** Side panel for a source's own filters; Apply runs a filtered search. */
export function FilterDrawer({
  filters,
  query,
  busy,
  onClose,
}: {
  filters: BrowseFilters;
  query: string;
  busy: boolean;
  onClose: () => void;
}) {
  const { t } = useI18n();
  const [drafts, setDrafts] = useState<Draft[]>(() => toDraft(filters.entries, "state"));
  const [text, setText] = useState(query);

  // New options (loaded from the site, or another source) replace the draft. Every state push
  // brings new objects, so compare content, not identity.
  const entriesKey = useMemo(() => JSON.stringify(filters.entries), [filters.entries]);
  const seenKey = useRef(entriesKey);
  useEffect(() => {
    if (seenKey.current === entriesKey) return;
    seenKey.current = entriesKey;
    setDrafts(toDraft(filters.entries, "state"));
  }, [entriesKey, filters.entries]);

  const canApply = filters.status === "READY" || filters.status === "LOADED";
  const changed = useMemo(() => changedCount(filters.entries, drafts), [filters.entries, drafts]);

  const update = (path: number[], state: FilterState) =>
    setDrafts((current) => {
      const write = (list: Draft[], [head, ...rest]: number[]): Draft[] =>
        list.map((d, i) =>
          i !== head ? d : rest.length === 0 ? { ...d, state } : { ...d, children: write(d.children, rest) },
        );
      return write(current, path);
    });

  const apply = () => {
    rpc("applyFilters", { filters: drafts, query: filters.searchWithFilters ? text : "" });
    onClose();
  };

  return (
    <Sheet open onOpenChange={(open) => !open && onClose()}>
      <SheetContent side="end" aria-describedby={undefined} className="gap-0">
        <SheetHeader>
          <SheetTitle className="flex items-center gap-2">
            <SlidersHorizontal className="size-4 text-accent" />
            {t("filters.title")}
          </SheetTitle>
        </SheetHeader>

        <div className="flex-1 overflow-y-auto px-5 py-4">
          {filters.status !== "READY" && filters.status !== "LOADED" && (
            <div className="mb-4 rounded-surface border border-border bg-surface/60 px-4 py-3 text-meta text-muted-foreground">
              {filters.status === "ERROR" ? (
                <p className="text-destructive">{t("filters.loadError", { error: filters.error ?? "" })}</p>
              ) : (
                <p>{t("filters.needLoad")}</p>
              )}
              <Button
                variant="primary"
                disabled={filters.status === "LOADING" || busy}
                onClick={() => void rpc("loadFilterOptions").catch(() => {})}
                className="mt-2.5 rounded-full"
              >
                {filters.status === "LOADING" && <Loader2 className="animate-spin" />}
                {filters.status === "LOADING" ? t("filters.loadingOptions") : filters.status === "ERROR" ? t("common.tryAgain") : t("filters.loadOptions")}
              </Button>
            </div>
          )}

          {filters.searchWithFilters && (
            <label className="mb-4 block">
              <span className="text-meta font-medium text-muted-foreground">{t("filters.titleField")}</span>
              <input
                type="text"
                value={text}
                onChange={(e) => setText(e.target.value)}
                placeholder={t("filters.optional")}
                className={INPUT}
              />
            </label>
          )}

          <fieldset disabled={!canApply} className="space-y-3 disabled:opacity-50">
            {filters.entries.map((entry, i) => (
              <FilterControl key={i} entry={entry} draft={drafts[i]} path={[i]} onChange={update} />
            ))}
          </fieldset>
        </div>

        <SheetFooter className="justify-between">
          <Button
            variant="ghost"
            size="lg"
            disabled={!canApply || (changed === 0 && (!filters.searchWithFilters || text.trim().length === 0))}
            onClick={() => {
              setDrafts(toDraft(filters.entries, "default"));
              if (filters.searchWithFilters) setText("");
            }}
            className="rounded-full"
          >
            <RotateCcw />
            {t("filters.reset")}
          </Button>
          <Button variant="primary" size="lg" disabled={!canApply || busy} onClick={apply} className="rounded-full px-5">
            {changed > 0 ? t("filters.applyCount", { count: changed }) : t("common.apply")}
          </Button>
        </SheetFooter>
      </SheetContent>
    </Sheet>
  );
}

const INPUT =
  "mt-1 h-9 w-full rounded-control border border-input bg-surface px-3 text-body text-foreground outline-none focus:border-ring";

function FilterControl({
  entry,
  draft,
  path,
  onChange,
}: {
  entry: FilterEntry;
  draft: Draft | undefined;
  path: number[];
  onChange: (path: number[], state: FilterState) => void;
}) {
  if (!draft) return null;
  switch (entry.kind) {
    case "HEADER":
      return (
        <h3 className="pt-1 text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">{entry.name}</h3>
      );
    case "SEPARATOR":
      return <hr className="border-[var(--border-hairline)]" />;
    case "TEXT":
      return (
        <label className="block">
          <span className="text-meta font-medium text-muted-foreground">{entry.name}</span>
          <input
            type="text"
            value={typeof draft.state === "string" ? draft.state : ""}
            onChange={(e) => onChange(path, e.target.value)}
            className={INPUT}
          />
        </label>
      );
    case "CHECKBOX":
      return <CheckRow label={entry.name} checked={draft.state === true} onChange={(v) => onChange(path, v)} />;
    case "TRISTATE":
      return (
        <TriStateRow
          label={entry.name}
          value={typeof draft.state === "number" ? draft.state : 0}
          onChange={(v) => onChange(path, v)}
        />
      );
    case "SELECT":
      return (
        <div className="flex items-center justify-between gap-3">
          <span className="text-body text-foreground">{entry.name}</span>
          <OptionSelect
            label={entry.name}
            size="sm"
            value={String(typeof draft.state === "number" ? draft.state : 0)}
            onChange={(v) => onChange(path, Number(v))}
            options={entry.values.map((v, i) => ({ value: String(i), label: v }))}
            className="max-w-[190px]"
          />
        </div>
      );
    case "SORT":
      return <SortControl entry={entry} value={draft.state as SortValue | null} onChange={(v) => onChange(path, v)} />;
    case "GROUP":
      return <GroupControl entry={entry} draft={draft} path={path} onChange={onChange} />;
    default:
      return null;
  }
}

function CheckRow({ label, checked, onChange }: { label: string; checked: boolean; onChange: (v: boolean) => void }) {
  const id = useId();
  return (
    <div className="flex items-center gap-2.5 rounded-control px-1.5 py-1 transition-colors hover:bg-highlight">
      <Checkbox id={id} checked={checked} onCheckedChange={(v) => onChange(v === true)} />
      <label htmlFor={id} className="flex-1 cursor-default text-body text-foreground">
        {label}
      </label>
    </div>
  );
}

/** Click cycles Any → Include → Exclude. */
function TriStateRow({ label, value, onChange }: { label: string; value: number; onChange: (v: number) => void }) {
  const { t } = useI18n();
  return (
    <button
      type="button"
      aria-label={`${label}: ${t(TRISTATE_LABEL[value] ?? "filters.any")}`}
      onClick={() => onChange((value + 1) % 3)}
      className="flex w-full items-center gap-2.5 rounded-lg px-1.5 py-1 text-start text-[13px] transition-colors hover:bg-[var(--row-hover)]"
    >
      <span
        className={`flex h-4 w-4 shrink-0 items-center justify-center rounded border ${
          value === 1
            ? "border-[var(--accent)] bg-[var(--accent)] text-[var(--accent-fg)]"
            : value === 2
              ? "border-[var(--danger)] bg-[var(--danger)] text-[var(--danger-fg)]"
              : "border-[var(--border-strong)]"
        }`}
      >
        {value === 1 && <Check className="h-3 w-3" strokeWidth={3} />}
        {value === 2 && <Minus className="h-3 w-3" strokeWidth={3} />}
      </span>
      <span className={value === 2 ? "text-[var(--text-secondary)] line-through" : "text-[var(--text-primary)]"}>
        {label}
      </span>
    </button>
  );
}

/** Choosing the selected column flips its direction. */
function SortControl({
  entry,
  value,
  onChange,
}: {
  entry: FilterEntry;
  value: SortValue | null;
  onChange: (v: SortValue | null) => void;
}) {
  const { t } = useI18n();
  return (
    <div>
      <div className="mb-1 text-[12px] font-medium text-[var(--text-secondary)]">{entry.name}</div>
      <div className="space-y-0.5">
        {entry.values.map((label, i) => {
          const selected = value?.index === i;
          const Arrow = value?.ascending ? ArrowUp : ArrowDown;
          return (
            <button
              key={i}
              type="button"
              aria-pressed={selected}
              aria-label={selected ? `${label}, ${value?.ascending ? t("filters.ascending") : t("filters.descending")}` : label}
              onClick={() => onChange(selected ? { index: i, ascending: !value!.ascending } : { index: i, ascending: false })}
              className={`flex w-full items-center justify-between rounded-lg px-2 py-1.5 text-start text-[13px] transition-colors hover:bg-[var(--row-hover)] ${
                selected ? "font-medium text-[var(--accent)]" : "text-[var(--text-primary)]"
              }`}
            >
              {label}
              {selected && <Arrow className="h-3.5 w-3.5" />}
            </button>
          );
        })}
      </div>
    </div>
  );
}

function GroupControl({
  entry,
  draft,
  path,
  onChange,
}: {
  entry: FilterEntry;
  draft: Draft;
  path: number[];
  onChange: (path: number[], state: FilterState) => void;
}) {
  const { t } = useI18n();
  const [open, setOpen] = useState(false);
  const [needle, setNeedle] = useState("");
  const active = changedCount(entry.children, draft.children);
  const term = needle.trim().toLowerCase();

  return (
    <div className="rounded-xl border border-[var(--border-hairline)]">
      <button
        type="button"
        aria-expanded={open}
        onClick={() => setOpen(!open)}
        className="flex w-full items-center justify-between gap-2 px-3 py-2.5 text-start text-[13px] font-medium text-[var(--text-primary)]"
      >
        <span className="flex items-center gap-1.5">
          <ChevronRight className={`h-3.5 w-3.5 text-[var(--text-muted)] transition-transform rtl:-scale-x-100 ${open ? "rotate-90" : ""}`} />
          {entry.name}
        </span>
        {active > 0 && (
          <span className="rounded-full bg-[var(--accent-soft)] px-2 py-0.5 text-[11px] font-semibold text-[var(--accent)]">
            {active}
          </span>
        )}
      </button>
      {open && (
        <div className="border-t border-[var(--border-hairline)] px-2 py-2">
          {entry.children.length > SEARCHABLE_GROUP && (
            <input
              type="search"
              aria-label={t("filters.findIn", { name: entry.name })}
              value={needle}
              onChange={(e) => setNeedle(e.target.value)}
              placeholder={t("filters.findInPlaceholder", { name: entry.name.toLowerCase() })}

              className="mb-1.5 h-8 w-full rounded-control border border-input bg-surface px-2.5 text-meta text-foreground outline-none focus:border-ring"
            />
          )}
          <div className="space-y-0.5">
            {entry.children.map((child, i) =>
              term && !child.name.toLowerCase().includes(term) ? null : (
                <FilterControl key={i} entry={child} draft={draft.children[i]} path={[...path, i]} onChange={onChange} />
              ),
            )}
          </div>
        </div>
      )}
    </div>
  );
}
