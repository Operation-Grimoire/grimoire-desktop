import type { MessageKey } from "../i18n/en.ts";

/** Update channels, from the most to the least tested. The shell accepts only these names. */
export const UPDATE_CHANNELS = ["stable", "beta", "alpha"] as const;
export type UpdateChannel = (typeof UPDATE_CHANNELS)[number];

export const UPDATE_CHANNEL_INFO: Record<UpdateChannel, { label: MessageKey; description: MessageKey }> = {
  stable: { label: "settings.channelStable", description: "settings.channelStableHint" },
  beta: { label: "settings.channelBeta", description: "settings.channelBetaHint" },
  alpha: { label: "settings.channelAlpha", description: "settings.channelAlphaHint" },
};

export function isUpdateChannel(value: unknown): value is UpdateChannel {
  return typeof value === "string" && (UPDATE_CHANNELS as readonly string[]).includes(value);
}

/** The channel a build was published on: `0.2.0-alpha.3` is alpha, `0.2.0-rc.1` beta, `0.2.0` stable. */
export function channelForVersion(version: string | null | undefined): UpdateChannel {
  const pre = /^\d+\.\d+\.\d+-([0-9A-Za-z]+)/.exec(version ?? "")?.[1]?.toLowerCase();
  if (!pre) return version ? "stable" : "alpha";
  if (pre === "beta" || pre === "rc") return "beta";
  return "alpha";
}

/**
 * The channel to check. A choice the user made wins; otherwise the running build's own channel,
 * so people on alpha builds keep receiving alphas without touching Settings.
 */
export function effectiveUpdateChannel(chosen: UpdateChannel | null, version: string | null): UpdateChannel {
  return chosen ?? channelForVersion(version);
}

/** Whether the sidebar should offer `available`. A skipped version stays quiet until a different one appears. */
export function shouldOfferUpdate(available: string | null, skipped: string): boolean {
  return Boolean(available) && available !== skipped;
}
