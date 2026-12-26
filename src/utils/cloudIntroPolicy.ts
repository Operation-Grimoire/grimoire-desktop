import type { CloudAccount } from "./cloudAccount.ts";
import type { ReadAloudPhase } from "./readAloud.ts";

/** Calm wait after quiet Library load before showing the one-time Grimoire Cloud popup. */
export const CLOUD_INTRO_SETTLE_MS = 1200;

/**
 * Selector for open interactive overlays (dialogs, alert dialogs, menus, listboxes, popovers,
 * guided tours) that block the one-time Grimoire Cloud intro dialog from appearing.
 */
export const BLOCKING_OVERLAY_SELECTOR =
  '[role="dialog"], [role="alertdialog"], [role="menu"], [role="listbox"], dialog[open], [data-slot="popover-content"], [data-guided-tour]';

/** Inputs deciding whether the one-time Grimoire Cloud intro dialog may appear right now. */
export interface CloudIntroEligibility {
  /** Grimoire Cloud account feature is configured in engine state. */
  cloudAvailable: boolean;
  /** Cloud session restore is still running; wait until settled. */
  cloudLoading: boolean;
  /** User is already signed in to Grimoire Cloud. */
  signedIn: boolean;
  /** Browser sign-in flow is currently in progress. */
  signingIn: boolean;
  /** Saved session could not be read or cleared cleanly, so signed-out state is uncertain. */
  restoreFailed: boolean;
  /** One-time dialog has already been shown on this device. */
  alreadySeen: boolean;
  /** First-run Welcome modal is open now or appeared earlier in this launch. */
  welcomeActiveOrShown: boolean;
  /** App is currently on the landing Library view (never Reader or another view). */
  isOnLandingScreen: boolean;
  /** User already navigated away from Library during this startup before the dialog appeared. */
  leftLandingBeforeShow: boolean;
  /** An exclusion already fired after startup settled, deferring this prompt to a future quiet start. */
  deferredThisSession?: boolean;
  /** App launched quietly without deep links, file arguments, or pending import/repo actions. */
  launchedQuietly: boolean;
  /** Neither Desktop offline mode nor browser navigator.onLine reports offline. */
  online: boolean;
  /** A guided tour is running or queued. */
  tourActive: boolean;
  /** Another modal, dialog, PIN prompt, migration, import/restore preview, or overlay is open. */
  otherModalOpen: boolean;
  /** A fatal error, engine exit/restart banner, active error toast, or browser challenge is shown. */
  errorVisible: boolean;
  /** Read-aloud playback is currently active. */
  readAloudActive: boolean;
}

/**
 * Pure gating rule for the one-time Grimoire Cloud sign-in dialog.
 * Every exclusion waits for a future quiet start without consuming `cloudIntroSeen`.
 */
export function shouldShowCloudIntro(input: CloudIntroEligibility): boolean {
  return (
    input.cloudAvailable &&
    !input.cloudLoading &&
    !input.signedIn &&
    !input.signingIn &&
    !input.restoreFailed &&
    !input.alreadySeen &&
    !input.welcomeActiveOrShown &&
    input.isOnLandingScreen &&
    !input.leftLandingBeforeShow &&
    !input.deferredThisSession &&
    input.launchedQuietly &&
    input.online &&
    !input.tourActive &&
    !input.otherModalOpen &&
    !input.errorVisible &&
    !input.readAloudActive
  );
}

/**
 * True once initial startup auth and launch-quietness checks have settled and any exclusion blocks
 * showing the dialog now. Latching this for the session ensures offline starts, signed-in sessions
 * that later expire, modals, tours, errors, and read-aloud all wait for a future quiet start
 * instead of popping up mid-session once a blocker clears.
 */
export function shouldDeferCloudIntroSession(
  input: CloudIntroEligibility,
  settled: boolean,
): boolean {
  return settled && !shouldShowCloudIntro(input);
}

/** Extracts settled cloud account gating flags from `ReaderState.cloud`. */
export function cloudAccountGate(cloud: CloudAccount | undefined): Pick<
  CloudIntroEligibility,
  "cloudAvailable" | "cloudLoading" | "signedIn" | "signingIn" | "restoreFailed"
> {
  if (!cloud) {
    return {
      cloudAvailable: false,
      cloudLoading: false,
      signedIn: false,
      signingIn: false,
      restoreFailed: false,
    };
  }
  return {
    cloudAvailable: true,
    cloudLoading: cloud.loading === true,
    signedIn: Boolean(cloud.email),
    signingIn: cloud.signingIn === true,
    restoreFailed: cloud.error === "restore" || cloud.error === "clear" || cloud.error === "disconnected",
  };
}

/** True while Read Aloud is actively playing or loading audio. */
export function isReadAloudBlocking(phase: ReadAloudPhase | undefined): boolean {
  return phase === "playing" || phase === "loading";
}

/**
 * True when any dialog, alert, menu, popover, or guided tour other than the Cloud Intro dialog
 * itself is mounted in the document.
 */
export function hasBlockingOverlay(doc: Pick<Document, "querySelectorAll"> | null | undefined): boolean {
  if (!doc) return false;
  const nodes = doc.querySelectorAll(BLOCKING_OVERLAY_SELECTOR);
  for (const node of nodes) {
    if (typeof node.closest === "function" && node.closest("[data-cloud-intro]")) continue;
    return true;
  }
  return false;
}
