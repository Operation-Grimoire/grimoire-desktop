import { useEffect, useId, useRef, useState } from "react";
import { Lock, Unlock } from "lucide-react";
import { rpc } from "../api/client";
import type { ReaderState } from "../api/types";
import { useI18n } from "../i18n";

export function HiddenShelvesButton({ state }: { state: ReaderState }) {
  const { t } = useI18n();
  const dialog = useRef<HTMLDialogElement>(null);
  const id = useId();
  const [pin, setPin] = useState("");
  const [confirmation, setConfirmation] = useState("");
  const [error, setError] = useState("");
  const create = !state.hiddenShelfPinConfigured;

  function clear() {
    setPin("");
    setConfirmation("");
    setError("");
  }

  useEffect(() => {
    if (state.hiddenShelvesUnlocked) dialog.current?.close();
  }, [state.hiddenShelvesUnlocked]);

  if (!state.hasHiddenShelves) return null;
  const label = state.hiddenShelvesUnlocked ? t("hidden.lock") : t("hidden.unlock");
  const Icon = state.hiddenShelvesUnlocked ? Unlock : Lock;

  return (
    <>
      <button
        type="button"
        title={label}
        aria-label={label}
        disabled={state.busy}
        onClick={() => {
          if (state.hiddenShelvesUnlocked) void rpc("lockHiddenShelves");
          else dialog.current?.showModal();
        }}
        className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] hover:bg-[var(--row-hover)] disabled:opacity-50"
      >
        <Icon className="h-3.5 w-3.5" />
      </button>
      <dialog
        ref={dialog}
        aria-labelledby={id}
        onClose={clear}
        className="m-auto w-[360px] rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-5 text-[var(--text-primary)] shadow-2xl backdrop:bg-black/55"
      >
        <form
          onSubmit={(event) => {
            event.preventDefault();
            if (create && pin !== confirmation) {
              setError(t("hidden.pinMismatch"));
              return;
            }
            setError("");
            void rpc("unlockHiddenShelves", { pin, create }).catch((failure) => setError(String(failure)));
          }}
        >
          <h2 id={id} className="mb-3 text-[15px] font-semibold">
            {create ? t("hidden.setPinTitle") : t("hidden.unlock")}
          </h2>
          <label className="block text-sm">
            {create ? t("hidden.pinRange") : t("hidden.pin")}
            <input type="password" inputMode="numeric" pattern="[0-9]{6,12}" required value={pin}
              onChange={(e) => setPin(e.target.value)}
              className="my-1 block w-full rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] px-3 py-2" />
          </label>
          {create && (
            <label className="mt-2 block text-sm">
              {t("hidden.confirmPin")}
              <input type="password" inputMode="numeric" pattern="[0-9]{6,12}" required value={confirmation}
                onChange={(e) => setConfirmation(e.target.value)}
                className="my-1 block w-full rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] px-3 py-2" />
            </label>
          )}
          {error && <p role="alert" className="mt-2 text-sm text-[var(--danger)]">{error}</p>}
          <div className="mt-4 flex justify-end gap-2">
            <button type="button" onClick={() => dialog.current?.close()} className="rounded-full px-3 py-1.5 text-sm">{t("common.cancel")}</button>
            <button type="submit" disabled={state.busy}
              className="rounded-full bg-[var(--accent)] px-4 py-1.5 text-sm text-[var(--accent-fg)] disabled:opacity-50">
              {create ? t("hidden.setPinAndUnlock") : t("hidden.unlockAction")}

            </button>
          </div>
        </form>
      </dialog>
    </>
  );
}
