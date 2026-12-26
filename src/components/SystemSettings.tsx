import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { openExternalUrl, rpc } from "../api/client";
import { biometricName, query } from "../api/system";
import type { ReaderState } from "../api/types";
import { useI18n } from "../i18n";
import { HiddenPinSettings, useHiddenShelves } from "./HiddenShelves";
import { Disclosure } from "./Disclosure";
import { SettingGroup, SettingRow, SettingsPage, SwitchRow } from "./SettingRow";
import { useToast } from "./Toast";
import { Button } from "./ui/button";

interface Privacy {
  configured: boolean;
  crashes: boolean;
  analytics: boolean;
  reports: string[];
}

export function PrivacySection({ state }: { state: ReaderState }) {
  const { t } = useI18n();
  const { showToast } = useToast();
  const [privacy, setPrivacy] = useState<Privacy>();
  const [available, setAvailable] = useState(false);
  const [enabled, setEnabled] = useState(false);
  const [saving, setSaving] = useState(false);
  const shelves = useHiddenShelves(state);
  const fail = () => showToast(t("errors.actionFailed"), "error");

  useEffect(() => {
    let active = true;
    void invoke<boolean>("biometric_available").then((ok) => { if (active) setAvailable(ok); }).catch(() => {});
    void query<Privacy>("privacyStatus").then((p) => { if (active) setPrivacy(p); }).catch(() => { if (active) fail(); });
    return () => { active = false; };
  }, []);

  // Biometric unlock goes with a removed PIN, here or on another device: read it again when the PIN changes.
  useEffect(() => {
    let active = true;
    void query<boolean>("biometricStatus").then((on) => { if (active) setEnabled(on); }).catch(() => {});
    return () => { active = false; };
  }, [state.hiddenShelfPinConfigured]);

  function update(method: string, field?: string, enabled?: boolean) {
    setSaving(true);
    void query<Privacy>(method, { field, enabled }).then(setPrivacy).catch(fail).finally(() => setSaving(false));
  }

  return (
    <SettingsPage title={t("privacy.title")}>
      <SettingGroup>
        <SwitchRow
          title={t("nav.incognito")}
          subtitle={t("privacy.incognitoHint")}
          checked={!state.historyRecording}
          onChange={(on) => void rpc("setHistoryRecording", { enabled: !on }).catch(() => {})}
        />
        <HiddenPinSettings state={state} onUnlock={shelves.toggle} />
        {available && state.hiddenShelfPinConfigured && (
          <SwitchRow
            title={biometricName() || t("hidden.biometric")}
            subtitle={!enabled && !state.hiddenShelvesUnlocked && t("hidden.biometricLockedHint")}
            checked={enabled}
            disabled={saving || (!enabled && !state.hiddenShelvesUnlocked)}
            onChange={(enabled) => {
              setSaving(true);
              void query<boolean>("biometricSet", { enabled }).then(setEnabled).catch(fail).finally(() => setSaving(false));
            }}
          />
        )}
        {privacy?.configured &&
          (["crashes", "analytics"] as const).map((field) => (
            <SwitchRow
              key={field}
              title={t(`privacy.${field}`)}
              hint={t(`privacy.${field}Hint`)}
              checked={privacy[field]}
              disabled={saving}
              onChange={(value) => update("privacySet", field, value)}
            />
          ))}
      </SettingGroup>
      {shelves.dialog}
      {privacy && privacy.reports.length > 0 && (
        <SettingGroup
          title={t("privacy.reports")}
          action={
            <Button variant="ghost" disabled={saving} onClick={() => update("clearReports")}>
              {t("common.clear")}
            </Button>
          }
        >
          {privacy.reports.slice().reverse().map((report, i) => (
            <Disclosure key={i} open={i === 0} summary={<bdi>{report.split("\n")[0]}</bdi>} className="py-1.5 text-body">
              <pre className="my-2 max-h-40 select-text overflow-auto rounded-control bg-surface p-3 text-left text-meta" dir="ltr">
                {report.split("\n").slice(1).join("\n")}
              </pre>
              <div className="flex gap-2">
                <Button
                  onClick={() =>
                    void navigator.clipboard
                      .writeText(report)
                      .then(() => showToast(t("privacy.copied"), "success"))
                      .catch(fail)
                  }
                >
                  {t("privacy.copy")}
                </Button>
                <Button onClick={() => void invoke("save_report", { report }).catch(fail)}>{t("common.save")}</Button>
              </div>
            </Disclosure>
          ))}
        </SettingGroup>
      )}
    </SettingsPage>
  );
}

interface GitHubStatus {
  status: "loading" | "starting" | "waiting" | "idle" | "connected" | "disabled" | "failed" | "denied" | "expired" | "storage";
  userCode?: string;
  verificationUri?: string;
  username?: string;
}

export function GitHubSection({ offline }: { offline: boolean }) {
  const { t } = useI18n();
  const { showToast } = useToast();
  const [account, setAccount] = useState<GitHubStatus>({ status: "loading" });
  const [busy, setBusy] = useState(false);
  const { status, userCode, verificationUri, username } = account;
  const pending = status === "starting" || status === "waiting";

  useEffect(() => {
    if (busy || (!pending && status !== "loading")) return;
    let active = true;
    const timer = setTimeout(() => {
      void query<GitHubStatus>("githubStatus")
        .then((next) => { if (active) setAccount(next); })
        .catch(() => { if (active) setAccount({ status: "failed" }); });
    }, status === "loading" ? 250 : 1200);
    return () => { active = false; clearTimeout(timer); };
  }, [account, busy]);

  function act(method: string) {
    setBusy(true);
    void query<GitHubStatus>(method).then(setAccount).catch(() => setAccount({ status: "failed" })).finally(() => setBusy(false));
  }

  const statusText =
    status === "loading" || status === "starting"
      ? t("common.loading")
      : status === "disabled"
        ? t("settings.unavailable")
        : t(`github.${status}`);

  return (
    <SettingsPage title={t("github.title")}>
      <SettingGroup>
        <SettingRow title={username ?? statusText} subtitle={username ? statusText : t("github.hint")}>
          {pending ? (
            <Button disabled={busy} onClick={() => act("githubCancel")}>
              {t("common.cancel")}
            </Button>
          ) : status === "connected" || status === "storage" ? (
            <Button disabled={busy} onClick={() => act("githubSignOut")}>
              {t("cloud.signOut")}
            </Button>
          ) : (
            <Button
              variant="primary"
              disabled={busy || offline || status === "loading" || status === "disabled"}
              onClick={() => act("githubStart")}
            >
              {t("github.connect")}
            </Button>
          )}
        </SettingRow>
        {status === "waiting" && userCode && (
          <div className="mt-4 text-body">
            <p>{t("github.code")}</p>
            <div className="mt-2 flex flex-wrap items-center gap-3">
              <code className="font-mono text-display font-semibold tracking-widest select-text" dir="ltr">
                {userCode}
              </code>
              <Button
                onClick={() =>
                  void navigator.clipboard
                    .writeText(userCode)
                    .then(() => showToast(t("common.done"), "success"))
                    .catch(() => showToast(t("errors.actionFailed"), "error"))
                }
              >
                {t("github.copy")}
              </Button>
              {verificationUri === "https://github.com/login/device" && (
                <Button variant="primary" onClick={() => void openExternalUrl(verificationUri).catch(() => {})}>
                  {t("github.open")}
                </Button>
              )}
            </div>
          </div>
        )}
      </SettingGroup>
    </SettingsPage>
  );
}
