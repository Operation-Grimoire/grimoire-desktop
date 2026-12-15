import { Channel, invoke } from "@tauri-apps/api/core";
import { useCallback, useEffect, useRef, useState } from "react";
import { useToast } from "../components/Toast";
import { effectiveUpdateChannel, type UpdateChannel } from "../utils/appUpdateChannel";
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
  /** The channel being checked: the user's choice, or the running build's own channel. */
  channel: UpdateChannel;
  /** False when the last check found no feed for the channel yet. */
  channelPublished: boolean;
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

interface UpdateCheck {
  version: string | null;
  channelPublished: boolean;
}

function messageOf(err: unknown): string {
  return err instanceof Error ? err.message : String(err);
}

/** Owns the app's update state. Use once, at the root, so every surface shows the same progress. */
export function useAppUpdate({
  autoCheck,
  channel: chosenChannel,
}: {
  autoCheck: boolean;
  /** The user's channel choice; null follows the running build. */
  channel: UpdateChannel | null;
}): AppUpdate {
  const [version, setVersion] = useState<string | null>(null);
  const [canUpdate, setCanUpdate] = useState(false);
  const [phase, setPhase] = useState<AppUpdatePhase>("idle");
  const [availableVersion, setAvailableVersion] = useState<string | null>(null);
  const [channelPublished, setChannelPublished] = useState(true);
  const availableRef = useRef(availableVersion);
  availableRef.current = availableVersion;
  const [percent, setPercent] = useState<number | null>(null);
  const [error, setError] = useState<string | null>(null);
  const channel = effectiveUpdateChannel(chosenChannel, version);
  const channelRef = useRef(channel);
  channelRef.current = channel;
  const checkRef = useRef<{ channel: UpdateChannel; seq: number; result: Promise<UpdateCheck> } | null>(null);
  // The shell keeps only the newest check, so the webview reports only the newest one too.
  const latestSeqRef = useRef(0);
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
    const channel = channelRef.current;
    let seq = latestSeqRef.current;
    try {
      if (checkRef.current?.channel !== channel) {
        const pending = {
          channel,
          seq: ++latestSeqRef.current,
          result: invoke<UpdateCheck>("check_app_update", { channel }).finally(() => {
            if (checkRef.current === pending) checkRef.current = null;
          }),
        };
        checkRef.current = pending;
      }
      const mine = checkRef.current;
      seq = mine.seq;
      const { version: next, channelPublished: published } = await mine.result;
      // Another check started while this one ran (or the channel changed); that one reports instead.
      if (installingRef.current || seq !== latestSeqRef.current || channel !== channelRef.current) return;
      setAvailableVersion(next);
      setChannelPublished(published);
      setPhase(next ? "available" : "current");
      setError(null);
    } catch (err) {
      // A newer check replaced this one; that check reports instead.
      if (installingRef.current || seq !== latestSeqRef.current || channel !== channelRef.current) return;
      setPhase((prev) => (prev === "checking" ? "idle" : prev));
      // A failed background check is retried later; only a check the user asked for reports it.
      if (!background) setError(messageOf(err));
    }
  }, []);

  const check = useCallback(() => runCheck(false), [runCheck]);

  // Another channel offers other versions: forget what the old one found and look again.
  const lastChannel = useRef<UpdateChannel | null>(null);
  useEffect(() => {
    // Until the version is known the channel is only a guess, so the first real one is the baseline.
    if (version === null) return;
    const previous = lastChannel.current;
    lastChannel.current = channel;
    if (previous === null || previous === channel || installingRef.current) return;
    setAvailableVersion(null);
    setChannelPublished(true);
    setError(null);
    setPhase("idle");
    if (canUpdate && autoCheck) void runCheck(true);
  }, [channel, version, canUpdate, autoCheck, runCheck]);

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
      // The shell installs only this version, so a check that changed it meanwhile cannot slip in another.
      await invoke<void>("download_app_update", { version: availableRef.current, onProgress });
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

  return { version, canUpdate, phase, channel, channelPublished, availableVersion, percent, error, check, install };
}
