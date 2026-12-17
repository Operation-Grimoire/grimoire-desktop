/** Only line and column numbers cross the bridge, even for an arbitrary rejected value. */
export function uiLocations(error: unknown): string {
  try {
    if (!(error instanceof Error) || typeof error.stack !== "string") return "";
    return Array.from(error.stack.slice(0, 16384).matchAll(/:(\d{1,8}:\d{1,8})\)?$/gm), (m) => m[1])
      .slice(0, 32).join("\n");
  } catch {
    return "";
  }
}

export async function offerBiometric(
  configured: boolean,
  available: () => Promise<boolean>,
  enabled: () => Promise<boolean>,
): Promise<boolean> {
  try {
    return configured && (await available()) === true && (await enabled()) === true;
  } catch {
    return false;
  }
}
