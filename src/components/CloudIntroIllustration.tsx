import { cn } from "@/lib/utils";

const WIDTH_FACTORS = [0.58, 0.96, 0.88, 0.94, 0.72, 0.84] as const;

interface ReadingLinesProps {
  left: number;
  top: number;
  width: number;
  lineCount: number;
  activeIndex: number;
  lineSpacing: number;
  lineHeight: number;
  prefix: string;
}

function ReadingLines({
  left,
  top,
  width,
  lineCount,
  activeIndex,
  lineSpacing,
  lineHeight,
  prefix,
}: ReadingLinesProps) {
  return (
    <>
      {Array.from({ length: lineCount }, (_, i) => {
        const y = top + i * lineSpacing;
        const factor = WIDTH_FACTORS[i % WIDTH_FACTORS.length];
        const isActive = i === activeIndex;
        const lineLeft = isActive ? left + 4 : left;
        const lineW = Math.max(4, width * factor - (isActive ? 4 : 0));
        return (
          <g key={`${prefix}-${i}`}>
            {isActive && (
              <rect
                x={left}
                y={y - 1}
                width={2.5}
                height={lineHeight + 2}
                rx={1.25}
                fill="var(--accent-strong)"
              />
            )}
            <rect
              x={lineLeft}
              y={y}
              width={lineW}
              height={lineHeight}
              rx={lineHeight / 2}
              fill={isActive ? "var(--accent)" : "var(--text-secondary)"}
              fillOpacity={isActive ? 1 : i === 0 ? 0.38 : 0.24}
            />
          </g>
        );
      })}
    </>
  );
}

function fourPointStarPath(cx: number, cy: number, radius: number): string {
  const inner = radius * 0.28;
  const d = inner * 0.4;
  return [
    `M ${cx} ${cy - radius}`,
    `Q ${cx + d} ${cy - d} ${cx + radius} ${cy}`,
    `Q ${cx + d} ${cy + d} ${cx} ${cy + radius}`,
    `Q ${cx - d} ${cy + d} ${cx - radius} ${cy}`,
    `Q ${cx - d} ${cy - d} ${cx} ${cy - radius}`,
    "Z",
  ].join(" ");
}

/** Grimoire ghost silhouette matching Android's CloudIntroIllustration (unit = 1.05). */
function ghostPath(unit: number): string {
  const u = (v: number) => Number((v * unit).toFixed(2));
  return [
    `M 0 ${u(-24)}`,
    `C ${u(11)} ${u(-24)} ${u(15)} ${u(-16)} ${u(15)} ${u(-6)}`,
    `C ${u(15)} 0 ${u(22)} ${u(3)} ${u(21)} ${u(8)}`,
    `C ${u(20)} ${u(12)} ${u(15)} ${u(11)} ${u(13)} ${u(8)}`,
    `C ${u(12)} ${u(14)} ${u(7)} ${u(17)} ${u(3)} ${u(19)}`,
    `C ${u(-1)} ${u(21)} ${u(4)} ${u(25)} ${u(0.5)} ${u(29)}`,
    `C ${u(-2.5)} ${u(26)} ${u(-7)} ${u(23)} ${u(-6)} ${u(17)}`,
    `C ${u(-6)} ${u(13.5)} ${u(-9)} ${u(13)} ${u(-13)} ${u(15)}`,
    `C ${u(-17)} ${u(17)} ${u(-21)} ${u(15)} ${u(-19)} ${u(11)}`,
    `C ${u(-17)} ${u(7)} ${u(-14)} ${u(3)} ${u(-14)} ${u(-6)}`,
    `C ${u(-14)} ${u(-16)} ${u(-11)} ${u(-24)} 0 ${u(-24)}`,
    "Z",
  ].join(" ");
}

const GHOST_D = ghostPath(1.05);

/**
 * Theme-colored SVG illustration for the one-time Grimoire Cloud dialog: the Grimoire ghost
 * glides calmly between a phone and a computer carrying the highlighted reading page.
 * Uses Desktop's CSS theme tokens exclusively and freezes cleanly under prefers-reduced-motion.
 */
export function CloudIntroIllustration({
  reducedMotion = false,
  className,
}: {
  reducedMotion?: boolean;
  className?: string;
}) {
  // Layout geometry on a 380x156 stage matching Android's CloudIntroIllustration proportions.
  const phoneW = 50;
  const phoneH = 90;
  const phoneLeft = 51;
  const phoneTop = 39.2;

  const screenW = 108;
  const screenH = 72;
  const screenLeft = 238.6;
  const screenTop = 45.1;
  const dividerX = screenLeft + screenW * 0.5;

  const startX = phoneLeft + phoneW - 1; // 100
  const startY = 78.1;
  const endX = screenLeft + 1; // 239.6
  const endY = 78.85;
  const controlX = (startX + endX) / 2; // 169.8
  const controlY = Math.min(startY, endY) - 34; // 44.1

  return (
    <div
      dir="ltr"
      aria-hidden="true"
      data-reduced-motion={reducedMotion ? "true" : undefined}
      className={cn(
        "cloud-intro-stage relative w-full overflow-hidden rounded-dialog border border-border bg-surface",
        reducedMotion && "cloud-intro-static",
        className,
      )}
    >
      <svg
        viewBox="0 0 380 156"
        className="block h-[148px] w-full"
        role="presentation"
        focusable="false"
      >
        {/* Soft flat tonal backdrop circles */}
        <circle cx={76} cy={90.5} r={40} fill="var(--accent-soft)" />
        <circle cx={292.6} cy={84.2} r={48} fill="var(--accent-soft)" fillOpacity={0.82} />

        {/* Left device: Phone */}
        <g>
          <rect
            x={phoneLeft}
            y={phoneTop}
            width={phoneW}
            height={phoneH}
            rx={10}
            fill="var(--ci-device-fill)"
            stroke="var(--border-strong)"
            strokeWidth={1.5}
          />
          <rect
            x={phoneLeft + (phoneW - 13) / 2}
            y={phoneTop + 5.5}
            width={13}
            height={2.4}
            rx={1.2}
            fill="var(--border-strong)"
          />
          <ReadingLines
            prefix="phone"
            left={phoneLeft + 7}
            top={phoneTop + 16}
            width={phoneW - 14}
            lineCount={6}
            activeIndex={2}
            lineSpacing={10.5}
            lineHeight={3.8}
          />
        </g>

        {/* Right device: Laptop / Desktop open-book spread */}
        <g>
          <rect
            x={screenLeft}
            y={screenTop}
            width={screenW}
            height={screenH}
            rx={8.5}
            fill="var(--ci-device-fill)"
            stroke="var(--border-strong)"
            strokeWidth={1.5}
          />
          <rect
            x={screenLeft - 8}
            y={screenTop + screenH + 2}
            width={screenW + 16}
            height={5.5}
            rx={2.75}
            fill="var(--border-strong)"
          />
          <line
            x1={dividerX}
            y1={screenTop + 9}
            x2={dividerX}
            y2={screenTop + screenH - 9}
            stroke="var(--border-strong)"
            strokeOpacity={0.7}
            strokeWidth={1}
          />
          <ReadingLines
            prefix="left-page"
            left={screenLeft + 9}
            top={screenTop + 12}
            width={screenW * 0.5 - 9 * 1.45}
            lineCount={5}
            activeIndex={-1}
            lineSpacing={10}
            lineHeight={3.5}
          />
          <ReadingLines
            prefix="right-page"
            left={dividerX + 9 * 0.65}
            top={screenTop + 12}
            width={screenW * 0.5 - 9 * 1.45}
            lineCount={5}
            activeIndex={2}
            lineSpacing={10}
            lineHeight={3.5}
          />
        </g>

        {/* Dashed continuity arc + endpoint anchors */}
        <path
          d={`M ${startX} ${startY} Q ${controlX} ${controlY} ${endX} ${endY}`}
          fill="none"
          stroke="var(--accent)"
          strokeOpacity={0.44}
          strokeWidth={1.8}
          strokeLinecap="round"
          strokeDasharray="4.5 5"
        />
        <circle cx={startX} cy={startY} r={3} fill="var(--accent)" />
        <circle cx={endX} cy={endY} r={3} fill="var(--accent)" />

        {/* Subtle geometric stars and dots echoing the app icon */}
        <path
          className="cloud-intro-star"
          d={fourPointStarPath(controlX - 32, controlY + 4, 4.2)}
          fill="var(--accent)"
          fillOpacity={0.62}
        />
        <path
          className="cloud-intro-star-delayed"
          d={fourPointStarPath(controlX + 30, controlY + 2, 3.4)}
          fill="var(--accent-strong)"
          fillOpacity={0.68}
        />
        <circle cx={controlX - 24} cy={controlY + 38} r={1.8} fill="var(--accent)" fillOpacity={0.42} />
        <circle cx={controlX + 26} cy={controlY + 34} r={1.6} fill="var(--accent-strong)" fillOpacity={0.46} />

        {/* Grimoire ghost gliding calmly along the continuity arc with the bookmarked reading page */}
        <g transform="translate(163, 55.3)">
          <g className="cloud-intro-ghost">
            {/* Stage-colored cutout halo so the dashed arc never cuts through the ghost */}
            <path
              d={GHOST_D}
              fill="none"
              stroke="var(--bg-surface)"
              strokeWidth={4.7}
              strokeLinejoin="round"
              strokeLinecap="round"
            />
            <path
              d={GHOST_D}
              fill="var(--ci-ghost-fill)"
              stroke="var(--ci-ghost-stroke)"
              strokeWidth={1.65}
              strokeLinejoin="round"
              strokeLinecap="round"
            />
            {/* Expressive vertical oval eyes oriented toward the destination desktop */}
            <ellipse cx={-4.1} cy={-11.0} rx={2.4} ry={4.2} fill="var(--ci-ghost-eye)" />
            <ellipse cx={5.55} cy={-11.0} rx={2.4} ry={4.2} fill="var(--ci-ghost-eye)" />

            {/* Carried mini book page held near the ghost's outstretched hand */}
            <g transform="rotate(-10 26.25 2.25)">
              <rect
                x={19}
                y={-7}
                width={14.5}
                height={18.5}
                rx={2.8}
                fill="var(--ci-device-fill)"
                stroke="var(--accent)"
                strokeWidth={1.3}
              />
              <rect
                x={21.6}
                y={-3.6}
                width={9.3 * 0.72}
                height={1.9}
                rx={0.95}
                fill="var(--text-secondary)"
                fillOpacity={0.38}
              />
              <rect
                x={21.6}
                y={0.4}
                width={1.6}
                height={2.7}
                rx={0.8}
                fill="var(--accent-strong)"
              />
              <rect
                x={24}
                y={0.8}
                width={(9.3 - 2.4) * 0.92}
                height={1.9}
                rx={0.95}
                fill="var(--accent)"
              />
              <rect
                x={21.6}
                y={5.2}
                width={9.3 * 0.82}
                height={1.9}
                rx={0.95}
                fill="var(--text-secondary)"
                fillOpacity={0.38}
              />
            </g>
          </g>
        </g>
      </svg>
    </div>
  );
}
