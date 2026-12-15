import { useEffect, useId, useState, type KeyboardEvent } from "react";
import { AlertTriangle, CheckCircle2, Eye, EyeOff, Loader2, RotateCcw, XCircle } from "lucide-react";
import type { SourceSettingField, SourceSettingsPanel } from "../api/types";
import { rpc } from "../api/client";
import { ModalDialog } from "./ModalDialog";
import { ConfirmDialog } from "./ConfirmDialog";
import { ToggleSwitch } from "./ToggleSwitch";
import { useI18n } from "../i18n";
import { defaultNote, hasStoredValues, isDirty, pruneDrafts, shownValue } from "../utils/sourceSettings";

const INPUT =
  "h-8 min-w-0 flex-1 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-canvas)] px-3 text-[12.5px] text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none disabled:opacity-50";
const SMALL_BUTTON =
  "inline-flex h-8 shrink-0 items-center gap-1.5 rounded-full border border-[var(--border-hairline)] px-3 text-[12px] font-medium text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)] disabled:opacity-40";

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
      <button
        type="button"
        disabled={pending != null || !hasStoredValues(panel.fields)}
        onClick={() => setConfirmReset(true)}
        className={SMALL_BUTTON}
      >
        <RotateCcw className="h-3.5 w-3.5" />
        {t("sourceSettings.resetDefaults")}
      </button>
      {panel.canValidate && (
        <button
          type="button"
          disabled={offline || testing || dirty || pending != null}
          title={offline ? t("sourceSettings.goOnlineToTest") : dirty ? t("sourceSettings.saveToTest") : undefined}
          onClick={() => void rpc("validateSourceSettings", { sourceId }).catch(() => {})}
          className="inline-flex h-8 items-center gap-1.5 rounded-full bg-[var(--accent)] px-3.5 text-[12px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-40"
        >
          {testing && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
          {testing ? t("sourceSettings.checking") : t("sourceSettings.test")}
        </button>
      )}
    </>
  );

  return (
    <>
      <ModalDialog title={t("sourceSettings.title", { source: panel.name })} onClose={close} footer={footer} widthClass="w-[520px] max-w-[calc(100vw-32px)]"
        dataAttributes={{ "data-source-settings": sourceId }}
      >
        <div className="flex flex-col gap-4">
          {panel.problem && (
            <div role="alert" className="flex items-start gap-2 rounded-xl border border-[var(--warn)]/40 bg-[var(--bg-surface)] px-3.5 py-2.5 text-[12.5px] text-[var(--warn)]">
              <AlertTriangle className="mt-0.5 h-3.5 w-3.5 shrink-0" />
              <span>{panel.problem}</span>
            </div>
          )}

          {panel.fields.length === 0 ? (
            <p className="py-6 text-center text-[13px] text-[var(--text-secondary)]">{t("sourceSettings.empty")}</p>
          ) : (
            <div className="flex flex-col divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/45">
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
            <div
              role="status"
              className={`flex items-start gap-2 text-[12.5px] ${validation.success ? "text-[var(--accent)]" : "text-[var(--danger)]"}`}
            >
              {validation.success ? (
                <CheckCircle2 className="mt-0.5 h-3.5 w-3.5 shrink-0" />
              ) : (
                <XCircle className="mt-0.5 h-3.5 w-3.5 shrink-0" />
              )}
              <span>{validation.message}</span>
            </div>
          )}
        </div>
      </ModalDialog>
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
    <button
      type="button"
      disabled={disabled || busy}
      onClick={onReset}
      className="text-[11.5px] font-medium text-[var(--text-muted)] underline-offset-2 hover:text-[var(--text-primary)] hover:underline disabled:opacity-40"
    >
      {field.type === "PASSWORD" ? t("sourceSettings.clear") : t("sourceSettings.reset")}
    </button>
  );

  const meta = (
    <div id={noteId} className="mt-0.5 text-[12px] text-[var(--text-secondary)]">
      {field.summary && <p>{field.summary}</p>}
      <div className="flex flex-wrap items-center gap-x-2 text-[11.5px] text-[var(--text-muted)]">
        {note && <span>{note}</span>}
        {resetButton}
      </div>
    </div>
  );

  if (field.type === "SWITCH") {
    const checked = field.value === "true";
    return (
      <div className="flex items-center gap-4 px-4 py-3">
        <div className="min-w-0 flex-1">
          <div className="text-[13.5px] font-medium text-[var(--text-primary)]">{field.title}</div>
          {meta}
        </div>
        {busy && <Loader2 className="h-3.5 w-3.5 animate-spin text-[var(--text-muted)]" />}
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
    <div className="px-4 py-3">
      <label htmlFor={inputId} className="text-[13.5px] font-medium text-[var(--text-primary)]">
        {field.title}
      </label>
      {meta}
      <div className="mt-2 flex items-center gap-2">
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
          className={INPUT}
        />
        {password && (
          <button
            type="button"
            aria-label={reveal ? t("sourceSettings.hideNamed", { name: field.title }) : t("sourceSettings.showNamed", { name: field.title })}
            title={reveal ? t("sourceSettings.hide") : t("sourceSettings.show")}
            onClick={() => setReveal((v) => !v)}
            className="flex h-8 w-8 shrink-0 items-center justify-center rounded-full text-[var(--text-muted)] transition-colors hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
          >
            {reveal ? <EyeOff className="h-3.5 w-3.5" /> : <Eye className="h-3.5 w-3.5" />}
          </button>
        )}
        {dirty && (
          <button
            type="button"
            disabled={disabled || busy}
            onClick={onSave}
            className="inline-flex h-8 shrink-0 items-center gap-1.5 rounded-full bg-[var(--accent)] px-3.5 text-[12px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-40"
          >
            {busy && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
            {t("common.save")}

          </button>
        )}
      </div>
    </div>
  );
}
