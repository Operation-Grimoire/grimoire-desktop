import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { biometricName, query } from "../api/system";
import { ANY_PIN, NEW_PIN, offerBiometric } from "../utils/system";
import { Lock, Unlock } from "lucide-react";
import { openExternalUrl, rpc } from "../api/client";
import type { ReaderState } from "../api/types";
import { useI18n } from "../i18n";
import { Button } from "@/components/ui/button";
import { cn } from "@/lib/utils";
import { ModalDialog } from "./ModalDialog";
import { SettingRow } from "./SettingRow";
import { textField } from "./page";
import { useToast } from "./Toast";

const CLOUD_SITE = "cloud.grimoireapp.org";
const CLOUD_URL = `https://${CLOUD_SITE}`;
const SITE_TOKEN = "{site}";

/**
 * Whether removing a forgotten PIN on cloud.grimoireapp.org applies to this dialog:
 * the user must be signed in with sync active (not off or paused on an account-switch choice),
 * and on unlock the existing PIN must be in the synced format (legacy local-only or 9–12 digit
 * PINs are never sent to the account).
 */
export function canRecoverPinInCloud(
  cloud: ReaderState["cloud"],
  hiddenShelfPinSynced: boolean | undefined,
  mode: "create" | "unlock",
): boolean {
  if (!cloud?.email || cloud.accountMismatch || cloud.syncStatus === "off") return false;
  return mode === "create" ? true : hiddenShelfPinSynced === true;
}

/**
 * Recovery guidance for hidden categories PIN dialogs. Signed-in users whose PIN syncs to their
 * account are told they can remove a forgotten PIN on cloud.grimoireapp.org (with a clickable
 * link); signed-out or local-only users see local-only guidance on PIN creation and nothing extra
 * on unlock.
 */
export function PinRecoveryHint({
  cloudRecovery,
  mode,
  className,
}: {
  cloudRecovery: boolean;
  mode: "create" | "unlock";
  className?: string;
}) {
  const { t } = useI18n();
  if (mode === "unlock" && !cloudRecovery) return null;
  if (!cloudRecovery) {
    return <p className={cn("text-meta text-muted-foreground", className)}>{t("library.pinCreateHint")}</p>;
  }
  const template = t(mode === "create" ? "library.pinCreateHintSynced" : "hidden.pinForgotSynced", { site: SITE_TOKEN });
  const parts = template.split(SITE_TOKEN);
  return (
    <p className={cn("text-meta text-muted-foreground", className)}>
      {parts.map((part, index) => (
        <span key={index}>
          {part}
          {index < parts.length - 1 && (
            <button
              type="button"
              onClick={() => void openExternalUrl(CLOUD_URL).catch(() => {})}
              className="font-medium text-accent hover:underline"
            >
              <bdi dir="ltr">{CLOUD_SITE}</bdi>
            </button>
          )}
        </span>
      ))}
    </p>
  );
}

const inputClass = `my-1 block w-full ${textField}`;

/**
 * Hidden shelves lock / unlock as a menu action: [toggle] locks them, or opens the PIN dialog
 * (rendered by whoever uses the hook, via [dialog]) to unlock them.
 */
export function useHiddenShelves(state: ReaderState) {
  const { t } = useI18n();
  const [open, setOpen] = useState(false);
  const [pin, setPin] = useState("");
  const [confirmation, setConfirmation] = useState("");
  const [error, setError] = useState("");
  const create = !state.hiddenShelfPinConfigured;
  const cloudRecovery = canRecoverPinInCloud(state.cloud, state.hiddenShelfPinSynced, create ? "create" : "unlock");

  const [offer, setOffer] = useState(false);
  const [prompting, setPrompting] = useState(false);
  useEffect(() => {
    let active = true;
    void offerBiometric(open && !create, () => invoke("biometric_available"), () => query("biometricStatus"))
      .then((value) => { if (active) setOffer(value); });
    return () => { active = false; };
  }, [open, create]);

  function close() {
    if (prompting) return;
    setOpen(false);
    setPin("");
    setConfirmation("");
    setError("");
  }

  useEffect(() => {
    if (state.hiddenShelvesUnlocked && !prompting) close();
  }, [state.hiddenShelvesUnlocked, prompting]);

  const label = state.hiddenShelvesUnlocked ? t("hidden.lock") : t("hidden.unlock");

  return {
    available: state.hasHiddenShelves,
    label,
    Icon: state.hiddenShelvesUnlocked ? Unlock : Lock,
    toggle: () => {
      if (state.hiddenShelvesUnlocked) void rpc("lockHiddenShelves");
      else setOpen(true);
    },
    dialog: open ? (
      <ModalDialog title={create ? t("hidden.setPinTitle") : t("hidden.unlock")} onClose={close} widthClass="w-[360px] max-w-[calc(100vw-32px)]">
        <form
          onSubmit={(event) => {
            event.preventDefault();
            if (prompting) return;
            if (!(create ? NEW_PIN : ANY_PIN).test(pin)) {
              setError(t("library.pinDigits"));
              return;
            }
            if (create && pin !== confirmation) {
              setError(t("hidden.pinMismatch"));
              return;
            }
            setError("");
            void rpc("unlockHiddenShelves", { pin, create }).catch((failure) => setError(String(failure)));
          }}
        >
          {create && <PinRecoveryHint cloudRecovery={cloudRecovery} mode="create" className="mb-3" />}
          <label className="block text-meta text-muted-foreground">
            {create ? t("hidden.pinRange") : t("hidden.pin")}
            <input
              type="password"
              inputMode="numeric"
              pattern={create ? "[0-9]{4,8}" : "[0-9]{4,12}"}
              maxLength={create ? 8 : 12}
              required
              autoFocus
              value={pin}
              onChange={(e) => setPin(e.target.value)}
              className={inputClass}
            />
          </label>
          {create && (
            <label className="mt-2 block text-meta text-muted-foreground">
              {t("hidden.confirmPin")}
              <input
                type="password"
                inputMode="numeric"
                pattern="[0-9]{4,8}"
                maxLength={8}
                required
                value={confirmation}
                onChange={(e) => setConfirmation(e.target.value)}
                className={inputClass}
              />
            </label>
          )}
          {!create && <PinRecoveryHint cloudRecovery={cloudRecovery} mode="unlock" className="mt-2" />}
          {error && (
            <p role="alert" className="mt-2 text-meta text-destructive">
              {error}
            </p>
          )}
          {offer && !create && (
            <Button className="mt-3 w-full" disabled={prompting || state.busy} onClick={async () => {
              setPrompting(true);
              const verified = await invoke<boolean>("biometric_authenticate", { reason: t("hidden.unlock") }).catch(() => false);
              setPrompting(false);
              if (!verified) setError(t("hidden.biometricFallback"));
            }}>
              {biometricName() || t("hidden.biometric")}
            </Button>
          )}
          <div className="mt-4 flex justify-end gap-2">
            <Button variant="ghost" onClick={close}>
              {t("common.cancel")}
            </Button>
            <Button type="submit" variant="primary" disabled={state.busy || prompting}>
              {create ? t("hidden.setPinAndUnlock") : t("hidden.unlockAction")}
            </Button>
          </div>
        </form>
      </ModalDialog>
    ) : null,
  };
}

/**
 * The PIN row of Settings: change it or remove it while hidden shelves are unlocked. Removing it keeps
 * hidden shelves hidden; a new PIN shows them again. Both go to the account's other devices when syncing.
 */
export function HiddenPinSettings({ state, onUnlock }: { state: ReaderState; onUnlock: () => void }) {
  const { t } = useI18n();
  const { showToast } = useToast();
  const [dialog, setDialog] = useState<"change" | "remove" | null>(null);
  const [pin, setPin] = useState("");
  const [confirmation, setConfirmation] = useState("");
  const [error, setError] = useState("");
  const [done, setDone] = useState<string | null>(null);
  const unlocked = state.hiddenShelvesUnlocked && state.hiddenShelfPinConfigured;

  function close() {
    setDialog(null);
    setPin("");
    setConfirmation("");
    setError("");
  }

  // Another device's PIN can lock the shelves while a dialog is open: it closes.
  useEffect(() => {
    if (!unlocked) close();
  }, [unlocked]);

  // The change is acknowledged when it starts; the toast waits until it is stored.
  useEffect(() => {
    if (done && !state.busy) {
      if (!state.error) showToast(done, "success");
      setDone(null);
    }
  }, [done, state.busy, state.error]);

  function run(method: string, params: Record<string, unknown>, message: string) {
    void rpc(method, params).then(() => {
      setDone(message);
      close();
    }).catch((failure) => setError(String(failure)));
  }

  return (
    <>
      <SettingRow title={t("hidden.pinTitle")} hint={t(state.hiddenShelfPinConfigured ? "hidden.pinSyncedHint" : "hidden.noPinHint")}>
        {unlocked ? (
          <div className="flex items-center gap-2">
            <Button disabled={state.busy} onClick={() => setDialog("change")}>{t("hidden.changePin")}</Button>
            <Button disabled={state.busy} onClick={() => setDialog("remove")}>{t("hidden.removePin")}</Button>
          </div>
        ) : (
          <Button disabled={state.busy} onClick={onUnlock}>
            {t(state.hiddenShelfPinConfigured ? "hidden.unlockAction" : "hidden.setPinAndUnlock")}
          </Button>
        )}
      </SettingRow>
      {dialog === "change" && (
        <ModalDialog title={t("hidden.changePin")} onClose={close} widthClass="w-[360px] max-w-[calc(100vw-32px)]">
          <form
            onSubmit={(event) => {
              event.preventDefault();
              if (!NEW_PIN.test(pin)) return setError(t("library.pinDigits"));
              if (pin !== confirmation) return setError(t("hidden.pinMismatch"));
              setError("");
              run("changeHiddenShelfPin", { pin }, t("hidden.pinChanged"));
            }}
          >
            <label className="block text-meta text-muted-foreground">
              {t("hidden.pinRange")}
              <input type="password" inputMode="numeric" pattern="[0-9]{4,8}" maxLength={8} required autoFocus
                value={pin} onChange={(e) => setPin(e.target.value)} className={inputClass} />
            </label>
            <label className="mt-2 block text-meta text-muted-foreground">
              {t("hidden.confirmPin")}
              <input type="password" inputMode="numeric" pattern="[0-9]{4,8}" maxLength={8} required
                value={confirmation} onChange={(e) => setConfirmation(e.target.value)} className={inputClass} />
            </label>
            {error && <p role="alert" className="mt-2 text-meta text-destructive">{error}</p>}
            <div className="mt-4 flex justify-end gap-2">
              <Button variant="ghost" onClick={close}>{t("common.cancel")}</Button>
              <Button type="submit" variant="primary" disabled={state.busy}>{t("hidden.savePin")}</Button>
            </div>
          </form>
        </ModalDialog>
      )}
      {dialog === "remove" && (
        <ModalDialog title={t("hidden.removePinTitle")} onClose={close} widthClass="w-[400px] max-w-[calc(100vw-32px)]">
          <p className="text-body text-muted-foreground">{t("hidden.removePinMessage")}</p>
          {error && <p role="alert" className="mt-2 text-meta text-destructive">{error}</p>}
          <div className="mt-4 flex justify-end gap-2">
            <Button variant="ghost" onClick={close}>{t("common.cancel")}</Button>
            <Button variant="destructive" disabled={state.busy} onClick={() => run("removeHiddenShelfPin", {}, t("hidden.pinRemoved"))}>
              {t("hidden.removePin")}
            </Button>
          </div>
        </ModalDialog>
      )}
    </>
  );
}
