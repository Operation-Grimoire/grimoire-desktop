import type { BrowseSource, SourceSettingField } from "../api/types";
import { t } from "../i18n/runtime.ts";

/** The loaded source of an installed extension that has a settings screen, or null. */
export function configurableSourceFor(sources: readonly BrowseSource[], pkg: string): BrowseSource | null {
  return sources.find((source) => source.pkg === pkg && source.configurable) ?? null;
}

/** Text typed into a field but not saved yet; a password draft counts once anything is typed. */
export function isDirty(field: SourceSettingField, draft: string | undefined): boolean {
  if (draft === undefined) return false;
  return field.type === "PASSWORD" ? draft.length > 0 : draft !== field.value;
}

/** The value a text box shows: the draft while editing, otherwise what the source runs with. */
export function shownValue(field: SourceSettingField, draft: string | undefined): string {
  return draft ?? (field.type === "PASSWORD" ? "" : field.value);
}

/** Drops drafts that now match the stored value, or whose field the source no longer declares. */
export function pruneDrafts(
  fields: readonly SourceSettingField[],
  drafts: Readonly<Record<string, string>>,
): Record<string, string> {
  const next: Record<string, string> = {};
  for (const field of fields) {
    const draft = drafts[field.key];
    if (isDirty(field, draft)) next[field.key] = draft;
  }
  return next;
}

/** A short note under a field about its default, or null when there is nothing to add. */
export function defaultNote(field: SourceSettingField): string | null {
  if (field.type === "PASSWORD") {
    // A secret the source declares as its default is not one the user saved, and Clear cannot remove it.
    if (field.isDefault) return field.hasValue ? t("sourceSettings.default") : t("sourceSettings.notSet");
    return field.hasValue ? t("sourceSettings.saved") : t("sourceSettings.savedEmpty");
  }
  if (field.isDefault) return t("sourceSettings.default");
  if (field.type === "SWITCH") return t("sourceSettings.defaultValue", { value: field.default === "true" ? t("common.on") : t("common.off") });
  return field.default ? t("sourceSettings.defaultValue", { value: field.default }) : t("sourceSettings.defaultEmpty");

}

/** Whether "Reset all" would change anything. */
export function hasStoredValues(fields: readonly SourceSettingField[]): boolean {
  return fields.some((field) => !field.isDefault);
}
