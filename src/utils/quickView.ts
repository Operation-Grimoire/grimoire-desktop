import type { QuickView } from "../api/types";
import { t } from "../i18n/runtime.ts";

export interface QuickViewActions {
  inLibrary: boolean;
  /** Adding needs the chapter list; removing does not. */
  canToggleLibrary: boolean;
  canOpen: boolean;
  /** "12 chapters", or null until the list is known. */
  chapters: string | null;
}

/** What the sheet offers now. The engine drops an action while another runs, so a busy one offers none. */
export function quickViewActions(view: QuickView, libraryKeys: ReadonlySet<string>, busy: boolean): QuickViewActions {
  const inLibrary = libraryKeys.has(`${view.sourceId}:${view.novelUrl}`);
  const count = view.chapterCount;
  return {
    inLibrary,
    canToggleLibrary: !busy && (inLibrary || (count ?? 0) > 0),
    canOpen: !busy,
    chapters: count == null ? null : t("common.chapterCount", { count }),


  };
}
