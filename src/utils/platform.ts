export type Platform = "macos" | "windows" | "linux";

export function detectPlatform(
  platform = globalThis.navigator?.platform ?? "",
  userAgent = globalThis.navigator?.userAgent ?? "",
): Platform {
  for (const hint of [platform, userAgent]) {
    if (/mac|darwin/i.test(hint)) return "macos";
    if (/\bwin/i.test(hint)) return "windows";
    if (/linux/i.test(hint)) return "linux";
  }
  return "linux";
}

export const platform = detectPlatform();
