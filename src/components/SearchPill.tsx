import { forwardRef } from "react";
import { Search, X } from "lucide-react";
import { useI18n } from "../i18n";
import { cn } from "@/lib/utils";

interface SearchPillProps {
  value: string;
  onChange: (value: string) => void;
  onSubmit?: () => void;
  placeholder: string;
  ariaLabel?: string;
  className?: string;
  /** Anchor for a guided tour step. */
  tourTarget?: string;
}

/** The toolbar search field: the same 8px, 32px-high shape as the drop-downs and segmented filters beside it. */
export const SearchPill = forwardRef<HTMLInputElement, SearchPillProps>(
  ({ value, onChange, onSubmit, placeholder, ariaLabel, className = "", tourTarget }, ref) => {
    const { t } = useI18n();
    return (
      <div
        data-tour={tourTarget}
        className={cn(
          "flex h-8 items-center gap-2 rounded-lg border border-control-border bg-control px-2.5 transition-colors hover:border-control-border-hover focus-within:border-ring/60 hover:focus-within:border-ring/60",
          className,
        )}
      >
        <Search className="h-3.5 w-3.5 shrink-0 text-faint" />
        <input
          ref={ref}
          data-search-input="true"
          aria-label={ariaLabel ?? placeholder}
          type="text"
          value={value}
          onChange={(e) => onChange(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === "Enter" && onSubmit) {
              e.preventDefault();
              onSubmit();
            } else if (e.key === "Escape") {
              if (value) {
                e.preventDefault();
                e.stopPropagation();
                onChange("");
              } else {
                (e.currentTarget as HTMLInputElement).blur();
              }
            }
          }}
          placeholder={placeholder}
          className="w-full min-w-0 bg-transparent text-body text-ellipsis text-foreground placeholder:text-faint focus:outline-none"
        />
        {value && (
          <button
            type="button"
            aria-label={t("common.clearSearch")}
            onClick={() => onChange("")}
            className="flex h-5 w-5 items-center justify-center rounded-full text-faint hover:bg-highlight hover:text-foreground"
          >
            <X className="h-3 w-3" />
          </button>
        )}
      </div>
    );
  },
);
SearchPill.displayName = "SearchPill";
