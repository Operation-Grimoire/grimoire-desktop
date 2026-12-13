import { Channel, invoke } from "@tauri-apps/api/core";
import { useCallback, useEffect, useRef, useState } from "react";
import { useToast } from "../components/Toast";
import { flushReaderBeforeNavigate } from "../utils/readerFlush";

const FIRST_CHECK_DELAY_MS = 10_000;
const CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000;

export type AppUpdatePhase = "idle" | "checking" | "current" | "available" | "downloading" | "installing";

export interface AppUpdate {
  /** Running version, or null until the shell answers. */
  version: string | null;
  /** False in development builds, which have no installer to replace them. */
  canUpdate: boolean;
  phase: AppUpdatePhase;
  availableVersion: string | null;
  /** 0–100 while downloading, or null when the size is unknown. */
  percent: number | null;
  error: string | null;
  check: () => Promise<void>;
  install: () => Promise<void>;
}

export function releaseNotesUrl(version: string): string {
  return `https://github.com/Operation-Grimoire/grimoire-desktop/releases/tag/v${version}`;
}

function messageOf(err: unknown): string {
  return err instanceof Error ? err.message : String(err);
}

/** Owns the app's update state. Use once, at the root, so every surface shows the same progress. */
export function useAppUpdate({ autoCheck }: { autoCheck: boolean }): AppUpdate {
  const [version, setVersion] = useState<string | null>(null);
  const [canUpdate, setCanUpdate] = useState(false);
  const [phase, setPhase] = useState<AppUpdatePhase>("idle");
  const [availableVersion, setAvailableVersion] = useState<string | null>(null);
  const [percent, setPercent] = useState<number | null>(null);
  const [error, setError] = useState<string | null>(null);
  const checkRef = useRef<Promise<string | null> | null>(null);
  const installingRef = useRef(false);
  const { showToast } = useToast();

  useEffect(() => {
    invoke<{ version: string; canUpdate: boolean }>("get_app_version")
      .then((info) => {
        setVersion(info.version);
        setCanUpdate(info.canUpdate);
      })
      .catch((err) => console.error("Could not read the app version", err));
  }, []);

  const runCheck = useCallback(async (background: boolean) => {
    if (installingRef.current) return;
    if (!background) setError(null);
    // Keep offering a known update while looking for a newer one.
    setPhase((prev) => (prev === "available" ? prev : "checking"));
    try {
      checkRef.current ??= invoke<string | null>("check_app_update").finally(() => {
        checkRef.current = null;
      });
      const next = await checkRef.current;
      if (installingRef.current) return;
      setAvailableVersion(next);
      setPhase(next ? "available" : "current");
      setError(null);
    } catch (err) {
      if (installingRef.current) return;
      setPhase((prev) => (prev === "checking" ? "idle" : prev));
      // A failed background check is retried later; only a check the user asked for reports it.
      if (!background) setError(messageOf(err));
    }
  }, []);

  const check = useCallback(() => runCheck(false), [runCheck]);

  const install = useCallback(async () => {
    if (installingRef.current) return;
    installingRef.current = true;
    setError(null);
    setPercent(0);
    setPhase("downloading");
    try {
      const onProgress = new Channel<{ downloaded: number; total: number | null }>();
      onProgress.onmessage = ({ downloaded, total }) =>
        setPercent(total ? Math.min(100, Math.round((downloaded / total) * 100)) : null);
      await invoke<void>("download_app_update", { onProgress });
      setPhase("installing");
      // Installing stops the engine, so hand it the latest reading position first.
      await flushReaderBeforeNavigate();
      await invoke<void>("install_app_update");
    } catch (err) {
      const message = messageOf(err);
      setError(message);
      showToast(message, "error", 8000);
      setPhase("available");
    } finally {
      installingRef.current = false;
    }
  }, [showToast]);

  useEffect(() => {
    if (!canUpdate || !autoCheck) return;
    const first = window.setTimeout(() => void runCheck(true), FIRST_CHECK_DELAY_MS);
    const repeat = window.setInterval(() => void runCheck(true), CHECK_INTERVAL_MS);
    return () => {
      window.clearTimeout(first);
      window.clearInterval(repeat);
    };
  }, [canUpdate, autoCheck, runCheck]);

  return { version, canUpdate, phase, availableVersion, percent, error, check, install };
}
