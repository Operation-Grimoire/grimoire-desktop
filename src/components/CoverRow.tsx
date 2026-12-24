import { useLayoutEffect, useRef, useState, type ReactNode } from "react";
import { coversPerRow, ROW_GAP_PX } from "../utils/coverRow";

/** One line of covers: as many of [items] as fit the width, so none is cut off or focusable while hidden. */
export function CoverRow<T>({ items, children }: { items: readonly T[]; children: (item: T) => ReactNode }) {
  const ref = useRef<HTMLDivElement>(null);
  const [columns, setColumns] = useState(4);
  useLayoutEffect(() => {
    const row = ref.current;
    if (!row) return;
    const measure = () => setColumns(coversPerRow(row.clientWidth));
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(row);
    return () => observer.disconnect();
  }, []);
  return (
    <div ref={ref} className="grid" style={{ gridTemplateColumns: `repeat(${columns}, minmax(0, 1fr))`, columnGap: ROW_GAP_PX }}>
      {items.slice(0, columns).map(children)}
    </div>
  );
}

/** The loading shape of one source's results: its name, then a [CoverRow]. */
export function CoverRowSkeleton() {
  return (
    <div>
      <div className="mb-1.5 flex h-9 items-center gap-2.5">
        <div className="size-5 rounded-[5px] bg-surface animate-shimmer" />
        <div className="h-4 w-36 rounded bg-surface animate-shimmer" />
      </div>
      <CoverRow items={Array.from({ length: 12 }, (_, i) => i)}>
        {(i) => (
          <div key={i}>
            <div className="aspect-[2/3] w-full rounded-surface bg-surface animate-shimmer" />
            <div className="mt-2 h-3.5 w-4/5 rounded bg-surface animate-shimmer" />
          </div>
        )}
      </CoverRow>
    </div>
  );
}
