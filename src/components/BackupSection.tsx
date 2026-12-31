import { useState } from "react";
import { open, save } from "@tauri-apps/plugin-dialog";
import { Button } from "@/components/ui/button";
import type { AutoBackupSettings, ReaderState } from "../api/types";
import { rpc } from "../api/client";
import { t as translate, useI18n, type MessageKey } from "../i18n";
import { formatDateTime } from "../utils/format";
import { ConfirmDialog } from "./ConfirmDialog";
import { OptionSelect } from "./OptionSelect";
import { SettingGroup, SettingRow, SettingsPage, SwitchRow } from "./SettingRow";

const AUTO_INTERVALS: { hours: number; label?: MessageKey }[] = [
  { hours: 6 },
  { hours: 12 },
  { hours: 24, label: "backup.daily" },
  { hours: 72, label: "backup.everyThreeDays" },
  { hours: 168, label: "backup.weekly" },
];

const backupFilters = () => [{ name: translate("backup.fileType"), extensions: ["gz", "json"] }];

function defaultName(): string {
  const d = new Date();
  const pad = (n: number) => String(n).padStart(2, "0");
  return (
    `grimoire_backup_${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}_` +
    `${pad(d.getHours())}${pad(d.getMinutes())}${pad(d.getSeconds())}.json.gz`
  );
}

/** Android-compatible backup file: create one, or restore one from either app. */
export function BackupSection({ state }: { state: ReaderState }) {
  const { t } = useI18n();
  const preview = state.backupPreview;
  const [remove, setRemove] = useState(false);

  const createBackup = async () => {
    const path = await save({ defaultPath: defaultName(), filters: backupFilters() });
    if (path) rpc("createBackup", { path });
  };

  const chooseRestore = async () => {
    const path = await open({ multiple: false, directory: false, filters: backupFilters() });
    if (typeof path === "string") void rpc("prepareRestore", { path });
  };

  return (
    <SettingsPage title={t("backup.title")} hint={t("backup.description")}>
      <div className="mt-4 flex flex-wrap gap-2">
        <Button variant="primary" disabled={state.busy} onClick={createBackup}>
          {t("backup.create")}
        </Button>
        <Button disabled={state.busy} onClick={chooseRestore}>
          {t("backup.restore")}
        </Button>
      </div>

      {state.backupNotice && (
        <div role="status" className="mt-3 text-body whitespace-pre-line text-muted-foreground">
          {/* Older engines may still supply a full address in the restore summary. */}
          {state.backupNotice.replace(/https?:\/\/[^\s]+/giu, (address) => {
            try { return new URL(address).hostname; } catch { return ""; }
          })}
        </div>
      )}

      {!!state.reviewed && <p role="status" className="mt-3">{t("review.restored", { count: state.reviewed })}</p>}
      {state.backupReview && <p className="mt-3 text-muted-foreground">{t("review.hint", { title: t("review.title") })}</p>}
      {!!state.omissions && <SettingGroup title={t("review.incomplete")}>
        <p role="status">{t(state.keptComplete ? "review.omitted" : "review.count", { count: state.omissions })}</p>
        {state.omissionWarning && <Button onClick={() => void rpc("acknowledgeOmissions")}>{t("common.done")}</Button>}
      </SettingGroup>}
      {state.upgradeAvailable && <SettingGroup title={t("review.upgrade")}>
        <p>{t("review.privacy")}</p>
        <div className="flex gap-2">
          <Button onClick={async () => {
            const path = await save({defaultPath: "before-upgrade.json.gz", filters: backupFilters()});
            if (path) void rpc("exportUpgrade", {path});
          }}>{t("common.save")}</Button>
          <Button onClick={() => setRemove(true)}>{t("common.delete")}</Button>
        </div>
        {remove && <ConfirmDialog title={t("review.upgrade")} message={t("review.remove")}
          confirmLabel={t("common.delete")} onCancel={() => setRemove(false)}
          onConfirm={() => { setRemove(false); void rpc("deleteUpgrade"); }} />}
      </SettingGroup>}
      {state.partialExport && <ConfirmDialog title={t("backup.create")}
        message={[t("review.count", { count: state.partialOmissions ?? 0 }), t("review.partial")].join(" ")}
        confirmLabel={t("common.save")} tone="accent" onCancel={() => void rpc("cancelPartial")}
        onConfirm={() => void rpc("confirmPartial")} />}
      <AutomaticBackups state={state} />

      {preview && (
        <ConfirmDialog
          title={t("backup.restoreTitle")}
          message={[
            t("backup.restoreNovels", { file: preview.fileName, count: preview.novels }),
            preview.hiddenShelves > 0 && t("backup.restoreHidden", { count: preview.hiddenShelves }),
            preview.readerPreferences > 0 && t("backup.restoreReaderPrefs", { count: preview.readerPreferences }),
            preview.localBooks > 0 && t("backup.restoreLocalBooks", { count: preview.localBooks }),
          ].filter(Boolean).join(" ")}
          confirmLabel={t("backup.restoreAction")}
          tone="accent"
          onCancel={() => void rpc("cancelRestore")}
          onConfirm={() => void rpc("confirmRestore")}
        />
      )}
    </SettingsPage>
  );
}

/** Backs up into a chosen folder on a schedule while the app is open, keeping the newest seven. */
function AutomaticBackups({ state }: { state: ReaderState }) {
  const { t } = useI18n();
  const settings = state.autoBackup;
  const last = state.lastAutoBackup;
  const save = (change: Partial<Omit<AutoBackupSettings, "nextAt">>) => rpc("setAutoBackupSettings", change);
  const intervals = (
    AUTO_INTERVALS.some((i) => i.hours === settings.intervalHours)
      ? AUTO_INTERVALS
      : [...AUTO_INTERVALS, { hours: settings.intervalHours }]
  ).map((i) => ({ hours: i.hours, label: i.label ? t(i.label) : t("backup.everyHours", { count: i.hours }) }));

  const chooseFolder = async (): Promise<string | null> => {
    const folder = await open({ directory: true, multiple: false, defaultPath: settings.folder || undefined });
    return typeof folder === "string" ? folder : null;
  };

  const toggle = async (enabled: boolean) => {
    if (enabled && !settings.folder) {
      const folder = await chooseFolder();
      if (folder) save({ enabled: true, folder });
      return;
    }
    save({ enabled });
  };

  return (
    <SettingGroup title={t("backup.automaticTitle")}>
      <SwitchRow
        title={t("backup.automatic")}
        hint={t("backup.automaticDescription")}
        subtitle={
          settings.enabled &&
          settings.nextAt != null &&
          settings.nextAt > Date.now() &&
          t("backup.next", { time: formatDateTime(settings.nextAt) })
        }
        checked={settings.enabled}
        onChange={toggle}
      />
      {settings.enabled && (
        <SettingRow title={t("backup.frequency")}>
          <OptionSelect
            label={t("backup.frequencyAria")}
            value={String(settings.intervalHours)}
            onChange={(value) => save({ intervalHours: Number(value) })}
            options={intervals.map((i) => ({ value: String(i.hours), label: i.label }))}
          />
        </SettingRow>
      )}
      {settings.folder && (
        <>
          <SettingRow
            title={t("backup.folder")}
            subtitle={<bdi dir="ltr" className="font-mono break-all select-text">{settings.folder}</bdi>}
          >
            <Button
              onClick={async () => {
                const folder = await chooseFolder();
                if (folder) save({ folder });
              }}
            >
              {t("backup.change")}
            </Button>
          </SettingRow>
          <div className="mt-3 flex items-center gap-4">
            <Button disabled={state.autoBackupRunning} onClick={() => rpc("backUpNow")}>
              {state.autoBackupRunning ? t("backup.backingUp") : t("backup.backUpNow")}
            </Button>
            {last && (
              <div role="status" className="min-w-0 text-meta text-muted-foreground">
                <div className={last.success ? undefined : "text-destructive"}>{last.message}</div>
                <div className="tabular-nums">{formatDateTime(last.at)}</div>
              </div>
            )}
          </div>
        </>
      )}
    </SettingGroup>
  );
}
