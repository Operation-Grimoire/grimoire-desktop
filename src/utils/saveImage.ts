import { isTauri } from "@tauri-apps/api/core";
import { save } from "@tauri-apps/plugin-dialog";
import { rpc } from "../api/client.ts";

const startsWith = (bytes: Uint8Array, text: string, at = 0) =>
  [...text].every((char, i) => bytes[at + i] === char.charCodeAt(0));

/** The file extension for an image, from its first bytes, because sources often send a wrong type; null when unknown. */
export function imageExtension(bytes: Uint8Array): string | null {
  if (bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) return "jpg";
  if (startsWith(bytes, "PNG", 1)) return "png";
  if (startsWith(bytes, "GIF8")) return "gif";
  if (startsWith(bytes, "RIFF") && startsWith(bytes, "WEBP", 8)) return "webp";
  if (startsWith(bytes, "ftypavif", 4)) return "avif";
  return null;
}

/** The extension an image address ends in; null when it names no known image type. */
export function extensionFromUrl(url: string): string | null {
  const match = /^(?:data:image\/|https?:\/\/[^?#]*\.)(jpe?g|png|gif|webp|avif)(?:[;?#]|$)/i.exec(url);
  return match ? match[1].toLowerCase().replace("jpeg", "jpg") : null;
}

/** A default file name that every desktop file system accepts. */
export function imageFileName(title: string, extension: string): string {
  const name = title.replace(/[<>:"/\\|?*\u0000-\u001f]/g, "").trim().slice(0, 100).replace(/[. ]+$/, "");
  return `${name || "Grimoire image"}.${extension}`;
}

/**
 * Asks where to save an illustration and saves it there. `src` is what the window shows, `url` the image's own
 * address, which the engine reads from its cache. Returns false when the user cancels.
 */
export async function saveImage({ src, url, alt }: { src: string; url: string; alt: string }): Promise<boolean> {
  // The window already holds the image, so this reads its type without a new download. A web view may
  // refuse to read the local image address from the app's page; then the address has to say the type.
  const blob = await fetch(src).then((r) => (r.ok ? r.blob() : null)).catch(() => null);
  const head = blob && new Uint8Array(await blob.slice(0, 16).arrayBuffer());
  const extension = (head && imageExtension(head)) ?? extensionFromUrl(url) ?? "jpg";
  const name = imageFileName(alt, extension);
  if (isTauri()) {
    const path = await save({ defaultPath: name, filters: [{ name: "Image", extensions: [extension] }] });
    if (!path) return false;
    await rpc("saveImage", { path, url });
    return true;
  }
  // `npm run dev` in a plain browser has no file dialog or engine.
  if (!blob) throw new Error("Could not load this image");
  const link = document.createElement("a");
  link.href = URL.createObjectURL(blob);
  link.download = name;
  link.click();
  URL.revokeObjectURL(link.href);
  return true;
}
