import { useCallback, useMemo, useState } from "react";
import type { BrowseSource, ReaderState } from "../api/types";
import { coverUrl } from "../api/client";
import { cn } from "@/lib/utils";

/** Each source's extension icon, or null when its repository gives none. */
export function useSourceIcons(rows: ReaderState["extensionRows"], coverBaseUrl: string | null) {
  const byPackage = useMemo(() => new Map(rows.filter((r) => r.iconUrl).map((r) => [r.pkg, r.iconUrl!])), [rows]);
  return useCallback(
    (source: Pick<BrowseSource, "pkg"> | undefined) => {
      const icon = source?.pkg ? byPackage.get(source.pkg) : undefined;
      return icon ? coverUrl(coverBaseUrl, icon) : null;
    },
    [byPackage, coverBaseUrl],
  );
}

const SHAPES = {
  xs: "size-4 rounded-[4px] text-caption leading-none",
  sm: "size-5 rounded-[5px] text-caption",
  md: "size-8 rounded-control text-body",
  lg: "size-9 rounded-control text-body",
};

/** A source's icon, or the first letter of its name when it has none. */
export function SourceIcon({ name, src, size = "sm" }: { name: string; src: string | null; size?: keyof typeof SHAPES }) {
  const [failed, setFailed] = useState<string | null>(null);
  const shape = SHAPES[size];
  if (src && failed !== src) {
    return <img src={src} alt="" onError={() => setFailed(src)} className={cn("shrink-0 object-cover", shape)} />;
  }
  return (
    <span aria-hidden className={cn("flex shrink-0 items-center justify-center bg-highlight font-semibold text-muted-foreground", shape)}>
      {Array.from(name.trim())[0]?.toLocaleUpperCase()}
    </span>
  );
}
