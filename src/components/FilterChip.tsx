import { cn } from "@/lib/utils";
import type { TriState } from "../utils/libraryFilters";
import { useI18n, type MessageKey } from "../i18n";

const TRI_STATE_TEXT: Record<TriState, MessageKey> = {
  ANY: "library.triAny",
  INCLUDE: "library.triIncluded",
  EXCLUDE: "library.triExcluded",
};

/**
 * A filter value to turn on or off. With a tri-state [state], a click cycles include, exclude and
 * any; an included value is outlined and an excluded one struck through. The size never changes with the state.
 */
export function FilterChip({
  label,
  state,
  onClick,
}: {
  label: string;
  state: boolean | TriState;
  onClick: () => void;
}) {
  const { t } = useI18n();
  const tri = typeof state === "string";
  const included = state === true || state === "INCLUDE";
  return (
    <button
      type="button"
      onClick={onClick}
      aria-pressed={tri ? undefined : state}
      aria-label={tri ? t("library.triStateLabel", { label, state: t(TRI_STATE_TEXT[state]) }) : undefined}
      className={cn(
        "inline-flex h-7 cursor-default items-center rounded-control px-2.5 text-meta font-medium transition-colors",
        included
          ? "bg-accent-soft text-accent ring-1 ring-current ring-inset"
          : state === "EXCLUDE"
            ? "bg-destructive-soft text-destructive line-through"
            : "bg-highlight text-muted-foreground hover:text-foreground",
      )}
    >
      {label}
    </button>
  );
}
