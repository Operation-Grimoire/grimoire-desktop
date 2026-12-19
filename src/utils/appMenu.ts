import type { ViewName } from "../api/types";

export const APP_MENU_ACTION_EVENT = "app-menu-action";

export const APP_MENU_ACTIONS = [
  "about",
  "check-updates",
  "settings",
  "import-book",
  "sync-now",
  "toggle-sidebar",
  "nav-library",
  "nav-updates",
  "nav-browse",
  "nav-downloads",
  "nav-extensions",
  "guided-tour",
] as const;

export type AppMenuAction = (typeof APP_MENU_ACTIONS)[number];

const ACTION_SET = new Set<string>(APP_MENU_ACTIONS);

export function isAppMenuAction(value: unknown): value is AppMenuAction {
  return typeof value === "string" && ACTION_SET.has(value);
}

export function navViewForMenuAction(action: AppMenuAction): ViewName | null {
  switch (action) {
    case "nav-library":
      return "LIBRARY";
    case "nav-updates":
      return "UPDATES";
    case "nav-browse":
      return "BROWSE";
    case "nav-downloads":
      return "DOWNLOADS";
    case "nav-extensions":
      return "EXTENSIONS";
    default:
      return null;
  }
}
