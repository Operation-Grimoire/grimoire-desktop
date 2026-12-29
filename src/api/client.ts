import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import type { DaemonSnapshot, ReaderState, StartupPhase } from "./types";
import { t } from "../i18n/runtime.ts";

type RpcErrorListener = (message: string) => void;
const rpcErrorListeners = new Set<RpcErrorListener>();

const SILENT_BACKGROUND_METHODS = new Set([
  "position",
  "flushPosition",
  "ackChapterAlerts",
  "markCurrentChapterRead",
  "readingPaused",
  "userActive",
]);

export function onRpcError(listener: RpcErrorListener): () => void {
  rpcErrorListeners.add(listener);
  return () => {
    rpcErrorListeners.delete(listener);
  };
}

const INTERNAL_ERROR_PATTERNS = [
  /lock poisoned/i,
  /failed to write to sidecar/i,
  /unknown sidecar error/i,
  /unknown method:/i,
  /JSONObject\[/i,
  /JSONArray\[/i,
  /^[A-Za-z0-9_$.]*(Exception|Error)\b/,
  /\bat\s+[a-z0-9_$.]+\(/i,
];

/** What to tell a reader about [err]: its own message, unless that is internal wording such as a class name. */
export function userError(err: unknown): string {
  const raw = (err instanceof Error ? err.message : String(err ?? "")).trim();
  if (!raw) return t("errors.generic");
  if (raw === "Could not update extensions") return t("errors.actionFailed");
  if (/lock poisoned|failed to write to sidecar|closed before replying|exited unexpectedly/i.test(raw)) {
    return t("errors.engineUnavailable");
  }
  if (INTERNAL_ERROR_PATTERNS.some((pattern) => pattern.test(raw))) {
    return t("errors.actionFailed");
  }
  return raw;
}

function notifyRpcError(err: unknown) {
  const msg = userError(err);
  if (!msg) return;
  for (const listener of rpcErrorListeners) {
    try {
      listener(msg);
    } catch {
      // An observer failure must never mask the original RPC error.
    }
  }
}

export async function getInitialState(): Promise<DaemonSnapshot> {
  return invoke<DaemonSnapshot>("get_initial_state");
}

export async function restartSidecar(): Promise<void> {
  return invoke<void>("restart_sidecar");
}

export interface StorageInfo {
  dataDir: string;
  databaseBytes: number;
  importedBooksBytes: number;
  otherBytes: number;
  coverCacheBytes: number;
  coverCacheFiles: number;
  extensionsBytes: number;
  totalBytes: number;
}

export async function getStorageInfo(): Promise<StorageInfo> {
  return invoke<StorageInfo>("get_storage_info");
}

export async function clearCoverCache(): Promise<StorageInfo> {
  await rpc("clearCoverCache");
  return getStorageInfo();
}

export async function openDataFolder(): Promise<void> {
  try {
    await invoke<void>("open_data_folder");
  } catch (err) {
    notifyRpcError(err);
    throw err;
  }
}

export async function openExternalUrl(url: string): Promise<void> {
  try {
    await invoke<void>("open_external_url", { url });
  } catch (err) {
    notifyRpcError(err);
    throw err;
  }
}

/** Whether closing the window hides it to the system tray. Rejects when there is no tray to open it from again. */
export async function setCloseToTray(enabled: boolean): Promise<void> {
  return invoke<void>("set_close_to_tray", { enabled });
}

/** Asks where to save a PNG and writes it there. Returns false when the user cancels. */
export async function savePng(png: Blob, fileName: string): Promise<boolean> {
  return invoke<boolean>("save_png", new Uint8Array(await png.arrayBuffer()), {
    headers: { "x-file-name": encodeURIComponent(fileName) },
  });
}

export async function rpc<T = void>(method: string, params?: Record<string, unknown>): Promise<T> {
  try {
    return await invoke<T>("rpc_call", { method, params: params ?? {} });
  } catch (err) {
    if (!SILENT_BACKGROUND_METHODS.has(method)) {
      notifyRpcError(err);
    }
    throw err;
  }
}

/**
 * Removes the engine's cookies for source [sourceId]'s sites (the mirror it is on and its other mirrors) and their
 * subdomains, which signs it out there. The sidecar republishes `hasSessionCookies` for every source on those sites.
 * It rejects a source with no website.
 * The source browser keeps its own copy: use `clearSourceCookies` in `sourceBrowser.ts`, which clears both.
 */
export async function clearSourceCookiesRpc(sourceId: string): Promise<void> {
  await rpc("clearSourceCookies", { sourceId });
}

export interface DaemonReadyPayload {
  generation?: number;
  coverBaseUrl: string | null;
  hostApi: string | null;
  dataDir?: string | null;
}

export interface DaemonExitedPayload {
  generation?: number;
  wasReady: boolean;
  message: string;
  details?: string | null;
}

export interface DaemonTimeoutPayload {
  generation?: number;
  phase?: StartupPhase;
  details?: string | null;
  stderrTail?: string[];
}

export function subscribeDaemon(
  onReady: (info: DaemonReadyPayload) => void,
  onState: (state: ReaderState) => void,
  onExited?: (info: DaemonExitedPayload) => void,
  onTimeout?: (info: DaemonTimeoutPayload) => void,
): Promise<() => void> {
  return Promise.all([
    listen<DaemonReadyPayload>("daemon://ready", (e) => onReady(e.payload)),
    listen<ReaderState>("daemon://state", (e) => onState(e.payload)),
    listen<DaemonExitedPayload>("daemon://exited", (e) => onExited?.(e.payload)),
    listen<DaemonTimeoutPayload>("daemon://timeout", (e) => onTimeout?.(e.payload)),
  ]).then(([unlistenReady, unlistenState, unlistenExited, unlistenTimeout]) => () => {
    unlistenReady();
    unlistenState();
    unlistenExited();
    unlistenTimeout();
  });
}

export function coverUrl(coverBaseUrl: string | null, rawUrl: string | null): string | null {
  if (!rawUrl) return null;
  if (/^data:image\/(?:jpeg|png|gif|webp);base64,/.test(rawUrl)) return rawUrl;
  if (!coverBaseUrl) return rawUrl;
  return `${coverBaseUrl}/cover?url=${encodeURIComponent(rawUrl)}`;
}
