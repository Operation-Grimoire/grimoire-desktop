import { useCallback, useLayoutEffect, useRef, type ReactNode } from "react";
import { useVirtualizer, type VirtualItem } from "@tanstack/react-virtual";

// Pixel offsets alone drift when titles or issue messages wrap above the saved position.
const measurements = new Map<string, VirtualItem[]>();

export function VirtualRows<T extends { key: string; height: number }>({
  scroller,
  rows,
  children,
  cacheKey,
  gap = 0,
  overscan = 10,
}: {
  scroller: HTMLElement | null;
  rows: readonly T[];
  children: (row: T, index: number) => ReactNode;
  cacheKey?: string;
  gap?: number;
  overscan?: number;
}) {
  // Stable across scroll events so the virtualizer can reuse its offsets.
  const getItemKey = useCallback((index: number) => rows[index].key, [rows]);
  const atEnd = useRef(false);
  const virtualizer = useVirtualizer({
    count: rows.length,
    getScrollElement: () => scroller,
    getItemKey,
    estimateSize: (index) => rows[index].height,
    initialMeasurementsCache: cacheKey ? measurements.get(cacheKey) : undefined,
    onChange: (instance, sync) => {
      if (sync) atEnd.current = instance.isAtEnd();
    },
    initialRect: { width: 960, height: 720 },
    scrollMargin: 8, // pt-2 below the page toolbar
    gap,
    overscan,
  });

  useLayoutEffect(() => () => {
    if (cacheKey) measurements.set(cacheKey, virtualizer.takeSnapshot());
  }, [cacheKey, virtualizer]);

  // A jump to the end can reveal rows taller than their estimates. Keep the last row in view.
  const height = virtualizer.getTotalSize();
  useLayoutEffect(() => {
    atEnd.current = false;
  }, [rows]);
  useLayoutEffect(() => {
    if (scroller && atEnd.current) scroller.scrollTop = scroller.scrollHeight;
  }, [scroller, height]);

  return (
    <div className="relative" style={{ height }}>
      {virtualizer.getVirtualItems().map((item) => (
        <div
          key={item.key}
          data-index={item.index}
          ref={virtualizer.measureElement}
          className="absolute inset-x-0"
          style={{ top: item.start - virtualizer.options.scrollMargin }}
        >
          {children(rows[item.index], item.index)}
        </div>
      ))}
    </div>
  );
}
