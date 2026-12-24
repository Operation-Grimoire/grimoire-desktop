// The logo shown inside the app, taken from src-tauri/icons/icon.svg by `npm run icons`.

/** Replaces the one match of [pattern], so a change to icon.svg that breaks the logo is an error. */
function replaceOnce(svg, pattern, replacement) {
  if (svg.split(pattern).length !== 2) throw new Error(`icon.svg must have one ${pattern}`);
  return svg.replace(pattern, replacement);
}

/** Corners as round as the macOS icon's, whatever the size. */
const CORNER = 230 / 1024;

/** The icon without its embedded 230 KB shading image, whose colors the ghost's own gradient already has. */
function logo(iconSvg, inset) {
  const size = 1024 - 2 * inset;
  let svg = replaceOnce(iconSvg, /\s*<g clip-path="url\(#clippath\)">\s*<image [^>]*\/>\s*<\/g>/, "");
  svg = replaceOnce(svg, /\s*<clipPath id="clippath">.*?<\/clipPath>/s, "");
  svg = replaceOnce(svg, 'viewBox="0 0 1024 1024"', `viewBox="${inset} ${inset} ${size} ${size}"`);
  svg = replaceOnce(
    svg,
    '<rect id="plate" width="1024" height="1024" rx="69"',
    `<rect id="plate" x="${inset}" y="${inset}" width="${size}" height="${size}" rx="${Math.round(size * CORNER)}"`,
  );
  return `${svg.trimEnd()}\n`;
}

/** File name in src/assets to its content. The small logo is cropped closer, so it still reads at 28px. */
export function appLogos(iconSvg) {
  return { "logo.svg": logo(iconSvg, 0), "logo-small.svg": logo(iconSvg, 72) };
}
