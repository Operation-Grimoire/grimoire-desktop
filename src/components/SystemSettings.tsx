import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { Copy, ExternalLink, FileText, Fingerprint, Github, Save, Trash2 } from "lucide-react";
import { openExternalUrl } from "../api/client";
import { biometricName, query } from "../api/system";
import type { ReaderState } from "../api/types";
import { useI18n } from "../i18n";
import { HiddenPinSettings, useHiddenShelves } from "./HiddenShelves";
import { SettingRow } from "./SettingRow";
import { useToast } from "./Toast";
import { ToggleSwitch } from "./ToggleSwitch";
import { Button } from "./ui/button";

const panel = "mt-4 divide-y divide-border rounded-xl border border-border bg-surface";
const hint = "text-meta text-muted-foreground";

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
    <section>
      <h2>{t("privacy.title")}</h2>
      <div className={panel}>
        <SettingRow
          title={<span className="flex items-center gap-2"><Fingerprint size={16} />{t("hidden.unlock")}</span>}
          subtitle={(biometricName() || t("hidden.biometric")) + " · " + (available ? t("hidden.pinRange") : t("settings.unavailable"))}
        >
          <div className="flex items-center gap-3">
            {available && !enabled && !state.hiddenShelvesUnlocked && (
              <Button size="sm" onClick={shelves.toggle}>{state.hiddenShelfPinConfigured ? t("hidden.unlockAction") : t("hidden.setPinTitle")}</Button>
            )}
            <ToggleSwitch label={t("hidden.biometric")} checked={enabled}
              disabled={saving || (!enabled && (!available || !state.hiddenShelvesUnlocked))}
              onChange={(enabled) => {
                setSaving(true);
                void query<boolean>("biometricSet", { enabled }).then(setEnabled).catch(fail).finally(() => setSaving(false));
              }} />
          </div>
        </SettingRow>
        <HiddenPinSettings state={state} />
      </div>
      {shelves.dialog}
      <div className={panel}>
        {(["crashes", "analytics"] as const).map((field) => (
          <SettingRow key={field} title={t(`privacy.${field}`)} subtitle={t(`privacy.${field}Hint`)}>
            <ToggleSwitch label={t(`privacy.${field}`)} checked={privacy?.[field] ?? false}
              disabled={!privacy?.configured || saving} onChange={(value) => update("privacySet", field, value)} />
          </SettingRow>
        ))}
      </div>
      {privacy && !privacy.configured && <p className="mt-2 text-meta text-muted-foreground">Aptabase · {t("settings.unavailable")}</p>}
      <div className="mt-7 flex items-center justify-between">
        <h3 className="text-body font-semibold">{t("privacy.reports")}</h3>
        <Button size="sm" variant="ghost" disabled={!privacy?.reports.length || saving} onClick={() => update("clearReports")}>
          <Trash2 />{t("common.clear")}
        </Button>
      </div>
      <div className={panel}>
        {!privacy?.reports.length && <p className="p-4 text-body text-muted-foreground">{t(privacy ? "privacy.empty" : "common.loading")}</p>}
        {privacy?.reports.slice().reverse().map((report, i) => (
          <details className="p-4 text-meta" key={i} open={i === 0}>
            <summary className="cursor-pointer font-medium"><FileText className="mx-2 inline size-4" />{report.split("\n")[0]}</summary>
            <pre className="my-3 max-h-40 select-text overflow-auto rounded-control bg-background p-3" dir="ltr">{report.split("\n").slice(1).join("\n")}</pre>
            <div className="flex gap-2">
              <Button onClick={() => void navigator.clipboard.writeText(report).then(() => showToast(t("privacy.copied"), "success")).catch(fail)}>
                <Copy />{t("privacy.copy")}
              </Button>
              <Button onClick={() => void invoke("save_report", { report }).catch(fail)}><Save />{t("common.save")}</Button>
            </div>
          </details>
        ))}
      </div>
    </section>
  );
}

interface GitHubStatus {
  status: "loading" | "starting" | "waiting" | "idle" | "connected" | "disabled" | "failed" | "denied" | "expired" | "storage";
  userCode?: string;
  verificationUri?: string;
  username?: string;
  quota?: string;
}

export function GitHubSection({ offline }: { offline: boolean }) {
  const { t } = useI18n();
  const { showToast } = useToast();
  const [account, setAccount] = useState<GitHubStatus>({ status: "loading" });
  const [busy, setBusy] = useState(false);
  const { status, userCode, verificationUri, username, quota } = account;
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

  return (
    <section>
      <h2>{t("github.title")}</h2>
      <div className={panel}>
        <div className="flex items-start gap-3 p-4">
          <Github className="mt-1 size-5 shrink-0" />
          <div>
            <h3 className="text-body font-medium">{t("settings.extensions")}</h3>
            <p className={hint}>{t("github.hint")}</p>
          </div>
        </div>
        <div className="space-y-4 p-4 text-body">
          {status === "waiting" && userCode && (
            <div>
              <p>{t("github.code")}</p>
              <div className="my-3 flex flex-wrap items-center gap-3">
                <code className="select-text rounded-control bg-background px-4 py-2 text-xl font-semibold tracking-widest" dir="ltr">{userCode}</code>
                <Button onClick={() => void navigator.clipboard.writeText(userCode).then(() => showToast(t("common.done"), "success"))
                  .catch(() => showToast(t("errors.actionFailed"), "error"))}><Copy />{t("github.copy")}</Button>
              </div>
              {verificationUri === "https://github.com/login/device" && (
                <Button variant="primary" onClick={() => void openExternalUrl(verificationUri).catch(() => {})}>
                  <ExternalLink />{t("github.open")}
                </Button>
              )}
            </div>
          )}
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div role="status" className={hint}>
              {status === "loading" || status === "starting" ? t("common.loading") : t(`github.${status}`)}
              {username && <strong className="ms-2 text-foreground">@{username}</strong>}
              {quota && <span className="ms-2 tabular-nums" dir="ltr">API · {quota}</span>}
            </div>
            {pending ? <Button disabled={busy} onClick={() => act("githubCancel")}>{t("common.cancel")}</Button>
              : status === "connected" || status === "storage"
                ? <Button disabled={busy} onClick={() => act("githubSignOut")}>{t("cloud.signOut")}</Button>
                : <Button variant="primary" disabled={busy || offline || status === "loading" || status === "disabled"}
                    onClick={() => act("githubStart")}>{t("github.connect")}</Button>}
          </div>
        </div>
      </div>
    </section>
  );
}
