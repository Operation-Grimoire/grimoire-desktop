import { useMemo } from "react";
import type { ReaderState } from "../api/types";
import { rpc } from "../api/client";
import { NovelQuickViewSheet } from "../components/NovelQuickViewSheet";
import { BrowseHome } from "./BrowseHome";
import { SourceCatalog } from "./SourceCatalog";

const openQuickView = (sourceId: string, novelUrl: string) =>
  void rpc("openQuickView", { sourceId, novelUrl }).catch(() => {});

/** Browse: its start page, or the catalog of the source opened from it. */
export function BrowseView({ state, coverBaseUrl }: { state: ReaderState; coverBaseUrl: string | null }) {
  const libraryKeys = useMemo(() => new Set(state.library.map((b) => `${b.sourceId}:${b.novelUrl}`)), [state.library]);
  const source = state.sources.find((s) => s.sourceId === state.browseSource);
  return (
    <div className="flex h-full flex-col">
      {source ? (
        <SourceCatalog
          key={source.sourceId}
          state={state}
          source={source}
          coverBaseUrl={coverBaseUrl}
          libraryKeys={libraryKeys}
          onQuickView={(novelUrl) => openQuickView(source.sourceId, novelUrl)}
        />
      ) : (
        <BrowseHome state={state} coverBaseUrl={coverBaseUrl} libraryKeys={libraryKeys} onQuickView={openQuickView} />
      )}
      {state.quickView && (
        <NovelQuickViewSheet
          key={state.quickView.id}
          view={state.quickView}
          coverBaseUrl={coverBaseUrl}
          libraryKeys={libraryKeys}
          busy={state.busy}
          cloud={state.cloud}
        />
      )}
    </div>
  );
}
