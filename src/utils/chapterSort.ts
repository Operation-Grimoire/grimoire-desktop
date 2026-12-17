import type { ChapterSort } from "../api/types";

export type ChapterSortField = "NUMBER" | "DATE";
export type SortDirection = "ASC" | "DESC";

/** Splits the saved chapter order into the two choices the sort menu offers. */
export function splitChapterSort(sort: ChapterSort): { field: ChapterSortField; direction: SortDirection } {
  const [field, direction] = sort.split("_") as [ChapterSortField, SortDirection];
  return { field, direction };
}

/** The order to save after one choice changes, or null when it is already the saved one. */
export function nextChapterSort(
  current: ChapterSort,
  change: { field?: ChapterSortField; direction?: SortDirection },
): ChapterSort | null {
  const { field, direction } = { ...splitChapterSort(current), ...change };
  const next: ChapterSort = `${field}_${direction}`;
  return next === current ? null : next;
}
