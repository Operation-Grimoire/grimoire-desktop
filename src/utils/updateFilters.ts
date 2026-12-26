import type { SavedBook, UpdateEntry } from "../api/types";

export interface NovelUpdateGroup {
  key: string;
  sourceId: string;
  novelUrl: string;
  novelTitle: string;
  thumbnailUrl: string | null;
  entries: UpdateEntry[];
}

export interface UpdateDayGroup {
  label: string;
  groups: NovelUpdateGroup[];
}

export interface UpdateFilterOptions {
  unreadOnly: boolean;
  subscribedOnly: boolean;
  subscribedKeys: ReadonlySet<string>;
}

type LibraryAlertBook = Pick<SavedBook, "sourceId" | "novelUrl" | "alerts"> & {
  favorite?: boolean;
};

/**
 * Stable identity for a novel across updates and the visible library.
 * Uses the 64-bit sourceId string verbatim so distinct sources with the same path never collide.
 */
export function updateNovelKey(sourceId: string, novelUrl: string): string {
  return `${sourceId}:${novelUrl}`;
}

/**
 * Matches Android's Subscribed updates rule: either regular or locked new-chapter notifications.
 * Auto-download alone never counts as a notification subscription.
 */
export function isSubscribedBook(book: Pick<SavedBook, "alerts">): boolean {
  return Boolean(book.alerts?.notify || book.alerts?.notifyLocked);
}

/**
 * Visible library novels with new-chapter notifications turned on.
 * Excludes removed/non-favorite records and books outside the visible `state.library` snapshot.
 */
export function subscribedNovelKeys(library: readonly LibraryAlertBook[]): Set<string> {
  const keys = new Set<string>();
  for (const book of library) {
    if (book.favorite === false) continue;
    if (isSubscribedBook(book)) {
      keys.add(updateNovelKey(book.sourceId, book.novelUrl));
    }
  }
  return keys;
}

/** Resets the notification-only filter once no visible subscribed novels remain. */
export function resolveSubscribedFilter(subscribedOnly: boolean, subscribedCount: number): boolean {
  return subscribedOnly && subscribedCount > 0;
}

/** Filters update entries by Unread and/or Subscribed before grouping by day. */
export function filterUpdateEntries(
  entries: readonly UpdateEntry[],
  options: UpdateFilterOptions,
): UpdateEntry[] {
  const { unreadOnly, subscribedOnly, subscribedKeys } = options;
  if (!unreadOnly && !subscribedOnly) return [...entries];
  return entries.filter((entry) => {
    if (unreadOnly && entry.read) return false;
    if (subscribedOnly && !subscribedKeys.has(updateNovelKey(entry.sourceId, entry.novelUrl))) return false;
    return true;
  });
}

/** Unlocked unread IDs currently visible in the filtered feed, for "Mark all as read". */
export function markableUnreadIds(
  visibleEntries: readonly Pick<UpdateEntry, "id" | "read" | "locked">[],
): number[] {
  const ids: number[] = [];
  for (const entry of visibleEntries) {
    if (!entry.read && !entry.locked) ids.push(entry.id);
  }
  return ids;
}

/** Groups already-filtered update entries by day label and novel identity while preserving order. */
export function groupUpdatesByDay(
  entries: readonly UpdateEntry[],
  labelFor: (foundAt: number) => string,
): UpdateDayGroup[] {
  const out: UpdateDayGroup[] = [];
  for (const entry of entries) {
    const label = labelFor(entry.foundAt);
    let day = out[out.length - 1];
    if (!day || day.label !== label) {
      day = { label, groups: [] };
      out.push(day);
    }
    const key = updateNovelKey(entry.sourceId, entry.novelUrl);
    let group = day.groups.find((g) => g.key === key);
    if (!group) {
      group = {
        key,
        sourceId: entry.sourceId,
        novelUrl: entry.novelUrl,
        novelTitle: entry.novelTitle,
        thumbnailUrl: entry.thumbnailUrl,
        entries: [],
      };
      day.groups.push(group);
    }
    group.entries.push(entry);
  }
  return out;
}
