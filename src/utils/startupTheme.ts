/** The last theme the engine reported, so the window can open in it while the engine is still starting. */
export interface StartupTheme {
  themeMode: "SYSTEM" | "LIGHT" | "DARK";
  colorTheme: string;
}

const KEY = "grimoire.startup-theme";
const DEFAULT: StartupTheme = { themeMode: "SYSTEM", colorTheme: "DEFAULT" };

export function parseStartupTheme(raw: string | null): StartupTheme {
  try {
    const saved: unknown = JSON.parse(raw ?? "null");
    if (!saved || typeof saved !== "object") return DEFAULT;
    const { themeMode, colorTheme } = saved as Record<string, unknown>;
    return {
      themeMode: themeMode === "LIGHT" || themeMode === "DARK" ? themeMode : "SYSTEM",
      colorTheme: typeof colorTheme === "string" && /^[A-Z_]+$/.test(colorTheme) ? colorTheme : "DEFAULT",
    };
  } catch {
    return DEFAULT;
  }
}

export function readStartupTheme(): StartupTheme {
  try {
    return parseStartupTheme(localStorage.getItem(KEY));
  } catch {
    return DEFAULT;
  }
}

export function saveStartupTheme(theme: StartupTheme) {
  try {
    localStorage.setItem(KEY, JSON.stringify({ themeMode: theme.themeMode, colorTheme: theme.colorTheme }));
  } catch {
    // The next start opens in the system theme.
  }
}

export function isDark(themeMode: string, systemDark: boolean): boolean {
  return themeMode === "DARK" || (themeMode !== "LIGHT" && systemDark);
}

export function applyTheme(dark: boolean, colorTheme: string, amoledBlack: boolean) {
  const root = document.documentElement;
  root.dataset.theme = dark ? "dark" : "light";
  root.dataset.palette = colorTheme;
  if (dark && amoledBlack) root.dataset.amoled = "true";
  else delete root.dataset.amoled;
}
