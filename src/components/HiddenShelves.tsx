import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { biometricName, query } from "../api/system";
import { offerBiometric } from "../utils/system";
import { Lock, Unlock } from "lucide-react";
import { rpc } from "../api/client";
import type { ReaderState } from "../api/types";
import { useI18n } from "../i18n";
import { Button } from "@/components/ui/button";
import { ModalDialog } from "./ModalDialog";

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
  const inputClass =
    "my-1 block h-9 w-full rounded-control border border-border-strong bg-surface px-3 text-body text-foreground";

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
            if (create && pin !== confirmation) {
              setError(t("hidden.pinMismatch"));
              return;
            }
            setError("");
            void rpc("unlockHiddenShelves", { pin, create }).catch((failure) => setError(String(failure)));
          }}
        >
          <label className="block text-meta text-muted-foreground">
            {create ? t("hidden.pinRange") : t("hidden.pin")}
            <input
              type="password"
              inputMode="numeric"
              pattern="[0-9]{6,12}"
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
                pattern="[0-9]{6,12}"
                required
                value={confirmation}
                onChange={(e) => setConfirmation(e.target.value)}
                className={inputClass}
              />
            </label>
          )}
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
