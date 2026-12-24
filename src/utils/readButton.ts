import type { Chapter } from "../api/types";
import type { Translate } from "../i18n/runtime.ts";
import { formatChapterNumber } from "./format.ts";

/**
 * The novel page's main button, as on Android: it names its chapter by number, else by name, else not at all.
 * An imported book numbers its chapters by position, covers and prefaces too, so that number is not used.
 */
export function readButtonLabel(
  chapter: Pick<Chapter, "name" | "chapterNumber"> | undefined,
  { started, imported, lang }: { started: boolean; imported: boolean; lang: string },
  t: Translate,
): string {
  if (chapter && chapter.chapterNumber > 0 && !imported) {
    return started ? t("detail.continueChapter", { number: formatChapterNumber(chapter.chapterNumber, lang) }) : t("detail.startReading");
  }
  const name = chapter?.name.trim();
  if (name) return t(started ? "detail.continueNamed" : "detail.startNamed", { name });
  return t(started ? "detail.continueReading" : "detail.startReading");
}
