import { useCallback, useLayoutEffect, useRef, type ReactNode } from "react";
import { useVirtualizer, type VirtualItem } from "@tanstack/react-virtual";

// Pixel offsets alone drift when titles or issue messages wrap above the saved position.
const measurements = new Map<string, { layout: number | null; items: VirtualItem[] }>();

export function VirtualRows<T extends { key: string; height: number }>({
  scroller,
  rows,
  children,
  cacheKey,
  layout = null,
  focusRow,
  gap = 0,
  overscan = 10,
}: {
  scroller: HTMLElement | null;
  rows: readonly T[];
  children: (row: T, index: number) => ReactNode;
  cacheKey?: string;
  layout?: number | null;
  focusRow?: number;
  gap?: number;
  overscan?: number;
}) {
  // Stable across scroll events so the virtualizer can reuse its offsets.
  const getItemKey = useCallback((index: number) => rows[index].key, [rows]);
  const atEnd = useRef(false);
  const measuredLayout = useRef(layout);
  const saved = cacheKey ? measurements.get(cacheKey) : undefined;
  const virtualizer = useVirtualizer({
    count: rows.length,
    getScrollElement: () => scroller,
    getItemKey,
    estimateSize: (index) => rows[index].height,
    initialMeasurementsCache: saved?.layout === layout ? saved.items : undefined,
    // Keep fractional cover heights so the grid gap stays exact at every width.
    measureElement: (node, entry) => entry?.borderBoxSize?.[0]?.blockSize ?? node.getBoundingClientRect().height,
    onChange: (instance, sync) => {
      if (sync) atEnd.current = instance.isAtEnd();
    },
    initialRect: { width: 960, height: 720 },
    scrollMargin: 8, // pt-2 below the page toolbar
    gap,
    overscan,
  });

  // Resizing changes even offscreen heights. Keep React keys stable so focused cards survive.
  useLayoutEffect(() => {
    if (measuredLayout.current === layout) return;
    measuredLayout.current = layout;
    virtualizer.measure();
    for (const item of virtualizer.getVirtualItems()) {
      const element = virtualizer.elementsCache.get(item.key);
      if (element) virtualizer.resizeItem(item.index, element.getBoundingClientRect().height);
    }
  }, [layout, virtualizer]);

  useLayoutEffect(() => {
    if (focusRow !== undefined) virtualizer.scrollToIndex(focusRow);
  }, [focusRow, virtualizer]);

  useLayoutEffect(() => () => {
    if (cacheKey) measurements.set(cacheKey, { layout: measuredLayout.current, items: virtualizer.takeSnapshot() });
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
