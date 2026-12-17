import { invoke } from "@tauri-apps/api/core";
import { uiLocations } from "../utils/system";

export function query<T>(method: string, params: Record<string, unknown> = {}) {
  return invoke<T>("rpc_call", { method, params });
}

export function reportCrash(error: unknown) {
  const stack = uiLocations(error);
  if (!stack) return;
  void query("uiCrash", { stack }).catch(() => {});
}

export function biometricName() {
  if (/Mac/.test(navigator.platform)) return "Touch ID";
  if (/Win/.test(navigator.platform)) return "Windows Hello";
  return "";
}
