import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import type { DaemonSnapshot, ReaderState } from "./types";

type RpcErrorListener = (message: string) => void;
const rpcErrorListeners = new Set<RpcErrorListener>();

export function onRpcError(listener: RpcErrorListener): () => void {
  rpcErrorListeners.add(listener);
  return () => {
    rpcErrorListeners.delete(listener);
  };
}

function notifyRpcError(err: unknown) {
  const msg = err instanceof Error ? err.message : String(err);
  if (!msg) return;
  for (const listener of rpcErrorListeners) {
    listener(msg);
  }
}

export async function getInitialState(): Promise<DaemonSnapshot> {
  return invoke<DaemonSnapshot>("get_initial_state");
}

export async function restartSidecar(): Promise<void> {
  return invoke<void>("restart_sidecar");
}

export async function openExternalUrl(url: string): Promise<void> {
  return invoke<void>("open_external_url", { url });
}

export async function rpc(method: string, params?: Record<string, unknown>): Promise<void> {
  try {
    await invoke<void>("rpc_call", { method, params: params ?? {} });
  } catch (err) {
    // Silent background writes like position pings should not spam toasts on shutdown.
    if (method !== "position" && method !== "flushPosition" && method !== "ackChapterAlerts") {
      notifyRpcError(err);
    }
    throw err;
  }
}

export function subscribeDaemon(
  onReady: (info: { coverBaseUrl: string | null; hostApi: string | null }) => void,
  onState: (state: ReaderState) => void,
  onExited?: (info: { wasReady: boolean; message: string }) => void,
): Promise<() => void> {
  return Promise.all([
    listen<{ coverBaseUrl: string | null; hostApi: string | null }>("daemon://ready", (e) =>
      onReady(e.payload),
    ),
    listen<ReaderState>("daemon://state", (e) => onState(e.payload)),
    listen<{ wasReady: boolean; message: string }>("daemon://exited", (e) =>
      onExited?.(e.payload),
    ),
  ]).then(([unlistenReady, unlistenState, unlistenExited]) => () => {
    unlistenReady();
    unlistenState();
    unlistenExited();
  });
}

export function coverUrl(coverBaseUrl: string | null, rawUrl: string | null): string | null {
  if (!rawUrl) return null;
  if (/^data:image\/(?:jpeg|png|gif|webp);base64,/.test(rawUrl)) return rawUrl;
  if (!coverBaseUrl) return rawUrl;
  return `${coverBaseUrl}/cover?url=${encodeURIComponent(rawUrl)}`;
}
