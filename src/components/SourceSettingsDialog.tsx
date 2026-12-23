import { useEffect, useId, useState, type KeyboardEvent } from "react";
import { Eye, EyeOff, Loader2 } from "lucide-react";
import type { SourceSettingField, SourceSettingsPanel } from "../api/types";
import { rpc } from "../api/client";
import { ModalDialog } from "./ModalDialog";
import { ConfirmDialog } from "./ConfirmDialog";
import { ToggleSwitch } from "./ToggleSwitch";
import { textAction, textField } from "./page";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
import { cn } from "@/lib/utils";
import { useI18n } from "../i18n";
import { defaultNote, hasStoredValues, isDirty, pruneDrafts, shownValue } from "../utils/sourceSettings";

/**
 * A source's own settings (its ConfigurableSource preferences), as Android's source settings screen:
 * switches apply at once, text is saved with Enter or Save, and "Test configuration" checks what is saved.
 */
export function SourceSettingsDialog({ panel, offline }: { panel: SourceSettingsPanel; offline: boolean }) {
  const { t } = useI18n();
  const [drafts, setDrafts] = useState<Record<string, string>>({});
  const [pending, setPending] = useState<string | null>(null);
  const [confirmReset, setConfirmReset] = useState(false);
  const sourceId = panel.sourceId;

  // A saved value, a reset, or a reloaded extension ends the drafts it settled.
  useEffect(() => {
    setDrafts((current) => pruneDrafts(panel.fields, current));
  }, [panel.fields]);

  const close = () => void rpc("closeSourceSettings").catch(() => {});

  const run = (key: string, method: string, params: Record<string, unknown>, onDone?: () => void) => {
    setPending(key);
    rpc(method, { sourceId, ...params })
      .then(() => onDone?.())
      // The engine's message (an invalid value, a source that refused it) is shown by the app's error banner.
      .catch(() => {})
      .finally(() => setPending(null));
  };

  const save = (field: SourceSettingField) => {
    const draft = drafts[field.key];
    if (!isDirty(field, draft)) return;
    run(field.key, "setSourcePreference", { key: field.key, value: draft }, () =>
      setDrafts(({ [field.key]: _saved, ...rest }) => rest),
    );
  };

  const reset = (field: SourceSettingField) => {
    setDrafts(({ [field.key]: _dropped, ...rest }) => rest);
    run(field.key, "resetSourcePreferences", { key: field.key });
  };

  const dirty = panel.fields.some((field) => isDirty(field, drafts[field.key]));
  const validation = panel.validation;
  const testing = validation?.running === true;

  // A control that held focus can be disabled or removed (Save, Test configuration). Keep focus in the
  // dialog then, so Escape and Tab still work.
  useEffect(() => {
    if (confirmReset) return;
    const active = document.activeElement;
    if (!active || active === document.body) {
      document.querySelector<HTMLElement>(`[role="dialog"][data-source-settings="${sourceId}"]`)?.focus();
    }
  }, [pending, testing, panel.fields, confirmReset, sourceId]);

  const footer = (
    <>
      <Button
        disabled={pending != null || !hasStoredValues(panel.fields)}
        onClick={() => setConfirmReset(true)}
      >
        {t("sourceSettings.resetDefaults")}
      </Button>
      {panel.canValidate && (
        <span className="flex items-center gap-3">
          {(offline || dirty) && (
            <span className="text-meta text-muted-foreground">
              {offline ? t("sourceSettings.goOnlineToTest") : t("sourceSettings.saveToTest")}
            </span>
          )}
          <Button
            variant="primary"
            disabled={offline || testing || dirty || pending != null}
            onClick={() => void rpc("validateSourceSettings", { sourceId }).catch(() => {})}
          >
            {testing && <Loader2 className="animate-spin" />}
            {testing ? t("sourceSettings.checking") : t("sourceSettings.test")}
          </Button>
        </span>
      )}
    </>
  );

  return (
    <>
      {!confirmReset && <ModalDialog title={t("sourceSettings.title", { source: panel.name })} onClose={close} footer={footer} widthClass="w-[520px] max-w-[calc(100vw-32px)]"
        dataAttributes={{ "data-source-settings": sourceId }}
      >
        <div className="flex flex-col gap-4">
          {panel.problem && (
            <div role="alert" className="rounded-control bg-warn-soft px-3 py-2 text-meta text-warn">
              {panel.problem}
            </div>
          )}

          {panel.fields.length === 0 ? (
            <p className="py-6 text-center text-body text-muted-foreground">{t("sourceSettings.empty")}</p>
          ) : (
            <div className="flex flex-col gap-4">
              {panel.fields.map((field) => (
                <SettingRow
                  key={field.key}
                  field={field}
                  draft={drafts[field.key]}
                  busy={pending === field.key}
                  disabled={pending != null && pending !== field.key}
                  onDraft={(value) => setDrafts((current) => ({ ...current, [field.key]: value }))}
                  onRevert={() => setDrafts(({ [field.key]: _dropped, ...rest }) => rest)}
                  onSave={() => save(field)}
                  onToggle={(checked) => run(field.key, "setSourcePreference", { key: field.key, value: checked })}
                  onReset={() => reset(field)}
                />
              ))}
            </div>
          )}

          {validation && !validation.running && validation.message && (
            <p role="status" className={cn("text-meta", validation.success ? "text-foreground" : "text-destructive")}>
              {validation.message}
            </p>
          )}
        </div>
      </ModalDialog>}
      {confirmReset && (
        <ConfirmDialog
          title={t("sourceSettings.resetTitle", { source: panel.name })}
          message={t("sourceSettings.resetMessage")}
          confirmLabel={t("sourceSettings.resetDefaults")}
          onCancel={() => setConfirmReset(false)}
          onConfirm={() => {
            setConfirmReset(false);
            setDrafts({});
            run("*", "resetSourcePreferences", {});
          }}
        />
      )}
    </>
  );
}

function SettingRow({
  field,
  draft,
  busy,
  disabled,
  onDraft,
  onRevert,
  onSave,
  onToggle,
  onReset,
}: {
  field: SourceSettingField;
  draft: string | undefined;
  busy: boolean;
  disabled: boolean;
  onDraft: (value: string) => void;
  onRevert: () => void;
  onSave: () => void;
  onToggle: (checked: boolean) => void;
  onReset: () => void;
}) {
  const { t } = useI18n();
  const inputId = useId();
  const noteId = useId();
  const [reveal, setReveal] = useState(false);
  const dirty = isDirty(field, draft);
  const note = defaultNote(field);
  // Only a stored value can go back to the default; a declared default has nothing to clear.
  const canReset = !field.isDefault;

  const resetButton = canReset && (
    <button type="button" disabled={disabled || busy} onClick={onReset} className={textAction}>
      {field.type === "PASSWORD" ? t("sourceSettings.clear") : t("sourceSettings.reset")}
    </button>
  );

  const meta = (
    <div id={noteId} className="text-meta text-muted-foreground">
      {field.summary && <p>{field.summary}</p>}
      {(note || resetButton) && (
        <div className="flex flex-wrap items-center gap-x-4">
          {note && <span>{note}</span>}
          {resetButton}
        </div>
      )}
    </div>
  );

  if (field.type === "SWITCH") {
    const checked = field.value === "true";
    return (
      <div className="flex items-center gap-4">
        <div className="min-w-0 flex-1">
          <div className="text-body font-medium text-foreground">{field.title}</div>
          {meta}
        </div>
        {busy && <Loader2 className="size-3.5 animate-spin text-faint" />}
        <div className={disabled || busy ? "pointer-events-none opacity-50" : undefined}>
          <ToggleSwitch label={field.title} checked={checked} onChange={onToggle} />
        </div>
      </div>
    );
  }

  const password = field.type === "PASSWORD";
  const onKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (e.key === "Enter") {
      e.preventDefault();
      onSave();
    } else if (e.key === "Escape" && draft !== undefined) {
      // The first Escape drops the edit; the next one closes the dialog.
      e.preventDefault();
      e.stopPropagation();
      onRevert();
    }
  };

  return (
    <div>
      <label htmlFor={inputId} className="text-body font-medium text-foreground">
        {field.title}
      </label>
      {meta}
      <div className="mt-1.5 flex items-center gap-2">
        <input
          id={inputId}
          type={password && !reveal ? "password" : "text"}
          autoComplete="off"
          spellCheck={false}
          value={shownValue(field, draft)}
          placeholder={password ? (field.hasValue ? t("sourceSettings.typeToReplace") : t("sourceSettings.notSet")) : field.default || undefined}
          aria-describedby={noteId}
          disabled={disabled || busy}
          onChange={(e) => onDraft(e.target.value)}
          onKeyDown={onKeyDown}
          className={cn(textField, "min-w-0 flex-1 disabled:opacity-50")}
        />
        {password && (
          <IconButton
            label={t(reveal ? "sourceSettings.hideNamed" : "sourceSettings.showNamed", { name: field.title })}
            tooltip={t(reveal ? "sourceSettings.hide" : "sourceSettings.show")}
            onClick={() => setReveal((v) => !v)}
          >
            {reveal ? <EyeOff /> : <Eye />}
          </IconButton>
        )}
        {dirty && (
          <Button disabled={disabled || busy} onClick={onSave}>
            {busy && <Loader2 className="animate-spin" />}
            {t("common.save")}
          </Button>
        )}
      </div>
    </div>
  );
}
