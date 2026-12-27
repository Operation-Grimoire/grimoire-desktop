/** The grid's 16px column gap and 24px row gap are independent. */
export const COLUMN_GAP = 16;
export const GRID_GAP = 24;

export function libraryLayout(width: number, minCardWidth: number | null) {
  if (minCardWidth === null) return { columns: 1, height: 73 };
  // Equivalent to repeat(auto-fill, minmax(minCardWidth, 1fr)), including the final partial row.
  const columns = Math.max(1, Math.floor((width + COLUMN_GAP) / (minCardWidth + COLUMN_GAP)));
  const card = (width - COLUMN_GAP * (columns - 1)) / columns;
  // 2:3 cover, 8px margin and up to two 16px title lines. Shorter rows are measured.
  return { columns, height: Math.round(card * 1.5) + 40 };
}

export function libraryRows<T>(books: readonly T[], columns: number) {
  const rows: T[][] = [];
  for (let start = 0; start < books.length; start += columns) {
    rows.push(books.slice(start, start + columns));
  }
  return rows;
}

type HistoryRow<T> =
  | { kind: "day"; day: string; key: string; height: number }
  | { kind: "entry"; entry: T; key: string; height: number };

export function historyRows<T>(
  groups: readonly [string, T[]][],
  collapsed: ReadonlySet<string>,
  entryKey: (entry: T) => string | number,
) {
  const rows: HistoryRow<T>[] = [];
  for (const [day, entries] of groups) {
    rows.push({ kind: "day", day, key: `day:${day}`, height: rows.length ? 48 : 24 });
    if (!collapsed.has(day)) {
      for (const entry of entries) rows.push({ kind: "entry", entry, key: `entry:${entryKey(entry)}`, height: 60 });
    }
  }
  return rows;
}
