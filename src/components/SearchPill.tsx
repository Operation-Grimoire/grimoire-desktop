import { forwardRef, type ReactNode } from "react";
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
  /** `lg` is the 44px field that leads a page. */
  size?: "md" | "lg";
  /** Shown inside the end of the field. */
  trailing?: ReactNode;
  /** The field was focused or clicked. */
  onActivate?: () => void;
  /** Anchor for a guided tour step. */
  tourTarget?: string;
}

/** The toolbar search field: the same 8px, 32px-high shape as the drop-downs and segmented filters beside it. */
export const SearchPill = forwardRef<HTMLInputElement, SearchPillProps>(
  ({ value, onChange, onSubmit, placeholder, ariaLabel, className = "", size = "md", trailing, onActivate, tourTarget }, ref) => {
    const { t } = useI18n();
    return (
      <div
        data-tour={tourTarget}
        className={cn(
          "flex h-8 items-center gap-2 rounded-lg border border-control-border bg-control px-2.5 transition-colors hover:border-control-border-hover focus-within:border-ring/60 hover:focus-within:border-ring/60",
          size === "lg" && "h-11 gap-3 ps-3.5 pe-1.5",
          className,
        )}
      >
        <Search className={cn("shrink-0 text-faint", size === "lg" ? "size-4" : "size-3.5")} />
        <input
          ref={ref}
          data-search-input="true"
          aria-label={ariaLabel ?? placeholder}
          type="text"
          value={value}
          onChange={(e) => onChange(e.target.value)}
          onFocus={onActivate}
          onClick={onActivate}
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
            onClick={(e) => {
              // This button goes away with the text, so the field takes the focus back.
              e.currentTarget.parentElement?.querySelector("input")?.focus();
              onChange("");
            }}
            className="flex h-5 w-5 shrink-0 items-center justify-center rounded-full text-faint hover:bg-highlight hover:text-foreground"
          >
            <X className="h-3 w-3" />
          </button>
        )}
        {trailing}
      </div>
    );
  },
);
SearchPill.displayName = "SearchPill";
