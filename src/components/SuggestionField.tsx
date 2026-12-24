import { useRef, type KeyboardEvent, type ReactNode, type RefObject } from "react";

/**
 * A search field ([children]) with a list that drops from it. Arrow keys move through the list; Escape, or leaving the
 * field, closes it.
 */
export function SuggestionField({
  title,
  items,
  open,
  onClose,
  onPick,
  inputRef,
  titleAction,
  itemAction,
  children,
}: {
  title: string;
  items: readonly string[];
  open: boolean;
  onClose: () => void;
  onPick: (item: string) => void;
  inputRef: RefObject<HTMLInputElement | null>;
  titleAction?: ReactNode;
  itemAction?: (item: string) => ReactNode;
  children: ReactNode;
}) {
  const boxRef = useRef<HTMLDivElement>(null);
  const onKeyDown = (e: KeyboardEvent) => {
    if (!open) return;
    if (e.key === "Escape") {
      e.preventDefault();
      e.stopPropagation();
      inputRef.current?.focus();
      onClose();
    } else if (e.key === "ArrowDown" || e.key === "ArrowUp") {
      e.preventDefault();
      const rows = Array.from(boxRef.current?.querySelectorAll<HTMLElement>("[data-suggestion]") ?? []);
      const at = rows.findIndex((row) => row.parentElement?.contains(document.activeElement));
      const next = e.key === "ArrowDown" ? Math.min(at + 1, rows.length - 1) : at - 1;
      (rows[next] ?? inputRef.current)?.focus();
    }
  };
  return (
    <div
      ref={boxRef}
      className="relative w-full min-w-0"
      onKeyDownCapture={onKeyDown}
      onBlur={(e) => {
        if (!e.currentTarget.contains(e.relatedTarget)) onClose();
      }}
    >
      {children}
      {open && (
        <section
          aria-label={title}
          // Keeps the focus in the field, so a click on a row lands before the list closes.
          onMouseDown={(e) => e.preventDefault()}
          className="absolute inset-x-0 top-full z-30 mt-1.5 rounded-surface border border-border bg-popover p-1 shadow-popover"
        >
          <div className="flex h-8 items-center justify-between px-2.5">
            <h2 className="text-meta font-semibold text-muted-foreground">{title}</h2>
            {titleAction}
          </div>
          <ul className="max-h-64 overflow-y-auto">
            {items.map((item) => (
              <li key={item} className="group flex items-center rounded-control pe-0.5 hover:bg-highlight focus-within:bg-highlight">
                <button
                  type="button"
                  data-suggestion
                  onClick={() => onPick(item)}
                  className="h-8 min-w-0 flex-1 cursor-default truncate px-2.5 text-start text-body text-foreground"
                >
                  {item}
                </button>
                {itemAction?.(item)}
              </li>
            ))}
          </ul>
        </section>
      )}
    </div>
  );
}
