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

/** A new hidden shelves PIN: 4 to 8 ASCII digits, the same on every device that syncs. */
export const NEW_PIN = /^[0-9]{4,8}$/;
/** A PIN to unlock with. Up to 12 digits: a PIN set before synced PINs keeps working on this device. */
export const ANY_PIN = /^[0-9]{4,12}$/;
