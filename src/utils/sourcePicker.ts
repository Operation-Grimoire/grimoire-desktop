/** The "All sources" entry: global search across every installed source. */
export const ALL_SOURCES = "all";

export interface PickerSource {
  sourceId: string;
  name: string;
  lang: string;
}

export interface PickerGroup<S extends PickerSource> {
  key: string;
  label: string;
  sources: S[];
}

export interface PickerList<S extends PickerSource> {
  /** Whether "All sources" is listed. */
  showAll: boolean;
  /** The pinned group, then the language groups, each without sources the query leaves out. */
  sections: PickerGroup<S>[];
  /** Option values in screen and keyboard order: All sources first, then every listed source. */
  order: string[];
}

/**
 * What the source picker lists for [query]: a source matches on its name, or on its exact language
 * code ("en"); "All sources" stays while its label matches. Empty groups are dropped.
 */
export function sourcePickerList<S extends PickerSource>(
  pinned: readonly S[],
  groups: readonly PickerGroup<S>[],
  query: string,
  labels: { all: string; pinned: string },
): PickerList<S> {
  const term = query.trim().toLocaleLowerCase();
  const match = (s: S) => !term || s.name.toLocaleLowerCase().includes(term) || s.lang.toLowerCase() === term;
  const sections: PickerGroup<S>[] = [];
  const pinnedShown = pinned.filter(match);
  if (pinnedShown.length > 0) sections.push({ key: "pinned", label: labels.pinned, sources: pinnedShown });
  for (const group of groups) {
    const shown = group.sources.filter(match);
    if (shown.length > 0) sections.push({ ...group, sources: shown });
  }
  const showAll = !term || labels.all.toLocaleLowerCase().includes(term);
  const order = [...(showAll ? [ALL_SOURCES] : []), ...sections.flatMap((g) => g.sources.map((s) => s.sourceId))];
  return { showAll, sections, order };
}

/** The option to highlight when the picker opens on [value] with an empty query. */
export function initialPickerIndex(order: readonly string[], value: string): number {
  return Math.max(0, order.indexOf(value));
}
