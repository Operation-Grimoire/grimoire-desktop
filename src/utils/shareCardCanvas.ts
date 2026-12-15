import {
  CARD_HEIGHT,
  CARD_WIDTH,
  DEFAULT_PALETTE,
  extractPalette,
  layoutShareCard,
  type CardPalette,
  type Rect,
  type Rgb,
  type ShareCardData,
  type TextRole,
  type TextStyle,
} from "./shareCard.ts";

const FAMILY = '"Inter Variable", "Inter", system-ui, sans-serif';
const COVER_TIMEOUT_MS = 12_000;

const font = (size: number, weight: number) => `${weight} ${size}px ${FAMILY}`;
const rgb = (color: Rgb) => `rgb(${color.join(" ")})`;
const white = (alpha: number) => `rgb(255 255 255 / ${alpha})`;

function loadImage(url: string): Promise<HTMLImageElement | null> {
  return new Promise((resolve) => {
    const image = new Image();
    const finish = (result: HTMLImageElement | null) => {
      window.clearTimeout(timer);
      image.onload = image.onerror = null;
      resolve(result);
    };
    const timer = window.setTimeout(() => {
      finish(null);
      image.src = "";
    }, COVER_TIMEOUT_MS);
    // Without CORS the image would still draw, but the canvas could no longer be exported.
    image.crossOrigin = "anonymous";
    image.onload = () => finish(image.naturalWidth > 0 && image.naturalHeight > 0 ? image : null);
    image.onerror = () => finish(null);
    image.src = url;
  });
}

/** The first address that loads with CORS; null draws the placeholder. */
export async function loadCover(urls: readonly (string | null)[]): Promise<HTMLImageElement | null> {
  for (const url of new Set(urls)) {
    const image = url ? await loadImage(url) : null;
    if (image) return image;
  }
  return null;
}

function coverPalette(cover: HTMLImageElement): CardPalette {
  const canvas = document.createElement("canvas");
  canvas.width = canvas.height = 48;
  const ctx = canvas.getContext("2d", { willReadFrequently: true });
  if (!ctx) return DEFAULT_PALETTE;
  ctx.drawImage(cover, 0, 0, 48, 48);
  return extractPalette(ctx.getImageData(0, 0, 48, 48).data);
}

function roundRect(ctx: CanvasRenderingContext2D, rect: Rect, radius: number) {
  ctx.beginPath();
  ctx.roundRect(rect.x, rect.y, rect.width, rect.height, radius);
}

/** Fills the rectangle, cropping the longer side. */
function drawCropped(ctx: CanvasRenderingContext2D, image: HTMLImageElement, rect: Rect) {
  const scale = Math.max(rect.width / image.naturalWidth, rect.height / image.naturalHeight);
  const width = rect.width / scale;
  const height = rect.height / scale;
  ctx.drawImage(
    image,
    (image.naturalWidth - width) / 2,
    (image.naturalHeight - height) / 2,
    width,
    height,
    rect.x,
    rect.y,
    rect.width,
    rect.height,
  );
}

const TEXT_COLORS: Record<TextRole, string> = {
  title: white(1),
  author: white(0.78),
  meta: white(0.72),
  genres: white(0.72),
  synopsis: white(0.88),
};

export async function drawShareCard(canvas: HTMLCanvasElement, data: ShareCardData, cover: HTMLImageElement | null) {
  // A canvas does not wait for web fonts, and text measured in the fallback font would be laid out wrong.
  const sample = `${data.title}${data.author ?? ""}${data.genres.join("")}${data.synopsis ?? ""}`;
  await Promise.all([400, 500, 700].map((w) => document.fonts.load(font(40, w), sample || "Grimoire").catch(() => [])));

  canvas.width = CARD_WIDTH;
  canvas.height = CARD_HEIGHT;
  const ctx = canvas.getContext("2d");
  if (!ctx) throw new Error("Canvas is unavailable");
  const palette = cover ? coverPalette(cover) : DEFAULT_PALETTE;
  const layout = layoutShareCard(
    data,
    cover ? cover.naturalHeight / cover.naturalWidth : 1.5,
    (text: string, style: TextStyle) => {
      ctx.font = font(style.size, style.weight);
      return ctx.measureText(text).width;
    },
  );

  const background = ctx.createLinearGradient(0, 0, 0, CARD_HEIGHT);
  background.addColorStop(0, rgb(palette.top));
  background.addColorStop(1, rgb(palette.bottom));
  ctx.fillStyle = background;
  ctx.fillRect(0, 0, CARD_WIDTH, CARD_HEIGHT);

  ctx.save();
  ctx.shadowColor = "rgb(0 0 0 / 0.55)";
  ctx.shadowBlur = 48;
  ctx.shadowOffsetY = 24;
  ctx.fillStyle = rgb(palette.bottom);
  roundRect(ctx, layout.cover, 28);
  ctx.fill();
  ctx.restore();

  ctx.save();
  roundRect(ctx, layout.cover, 28);
  ctx.clip();
  if (cover) {
    ctx.imageSmoothingQuality = "high";
    drawCropped(ctx, cover, layout.cover);
  } else {
    ctx.fillStyle = white(0.1);
    ctx.fillRect(layout.cover.x, layout.cover.y, layout.cover.width, layout.cover.height);
    // The title's first letter or sign stands in for the artwork.
    ctx.fillStyle = white(0.35);
    ctx.font = font(220, 700);
    ctx.textAlign = "center";
    ctx.textBaseline = "middle";
    const initial = data.title.match(/[\p{L}\p{N}]/u)?.[0].toUpperCase() ?? "G";
    ctx.fillText(initial, layout.cover.x + layout.cover.width / 2, layout.cover.y + layout.cover.height / 2);
  }
  ctx.restore();

  ctx.textAlign = "left";
  ctx.textBaseline = "middle";
  for (const block of layout.text) {
    ctx.font = font(block.style.size, block.style.weight);
    ctx.fillStyle = TEXT_COLORS[block.role];
    block.lines.forEach((line, i) => ctx.fillText(line, block.x, block.y + (i + 0.5) * block.style.lineHeight));
  }

  ctx.textBaseline = "alphabetic";
  const numbersBaseline = (layout.numbersTop ?? 0) + 98;
  const run = (parts: { text: string; size: number; weight: number; color: string }[], x: number) => {
    let at = x;
    for (const part of parts) {
      ctx.font = font(part.size, part.weight);
      ctx.fillStyle = part.color;
      ctx.fillText(part.text, at, numbersBaseline);
      at += ctx.measureText(part.text).width;
    }
    return at - x;
  };

  if (layout.progress) {
    const { percent, bar, fill, label, labelTop } = layout.progress;
    run(
      [
        { text: percent, size: 130, weight: 700, color: white(1) },
        { text: "  read", size: 34, weight: 400, color: white(0.72) },
      ],
      layout.left,
    );
    ctx.fillStyle = white(0.18);
    roundRect(ctx, bar, bar.height / 2);
    ctx.fill();
    if (fill > 0) {
      ctx.fillStyle = rgb(palette.accent);
      roundRect(ctx, { ...bar, width: fill }, bar.height / 2);
      ctx.fill();
    }
    ctx.font = font(40, 400);
    ctx.fillStyle = white(1);
    ctx.fillText(label, layout.left, labelTop + 36);
  }

  if (layout.rating) {
    const parts = [
      { text: "★ ", size: 84, weight: 400, color: rgb(palette.accent) },
      { text: layout.rating.value, size: 130, weight: 700, color: white(1) },
      { text: "/10", size: 40, weight: 400, color: white(0.72) },
    ];
    const width = parts.reduce((sum, part) => {
      ctx.font = font(part.size, part.weight);
      return sum + ctx.measureText(part.text).width;
    }, 0);
    run(parts, layout.rating.align === "right" ? layout.right - width : layout.left);
  }

  ctx.font = font(32, 500);
  ctx.fillStyle = white(0.72);
  ctx.fillText("Grimoire", layout.left, layout.wordmarkBaseline);
}

export function canvasPng(canvas: HTMLCanvasElement): Promise<Blob> {
  return new Promise((resolve, reject) =>
    canvas.toBlob((blob) => (blob ? resolve(blob) : reject(new Error("The image could not be created"))), "image/png"),
  );
}
