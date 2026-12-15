import { DownloadQueuePanel } from "../components/DownloadQueuePanel";
import { HeaderBar } from "../components/HeaderBar";
import type { ReaderState } from "../api/types";
import { useI18n } from "../i18n";

export function DownloadsView({
  state,
  coverBaseUrl,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
}) {
  const { t } = useI18n();
  return (
    <div className="flex h-full flex-col">
      <HeaderBar left={<h1 data-tauri-drag-region className="text-[15px] font-semibold">{t("nav.downloads")}</h1>} />
      <div className="flex-1 overflow-y-auto animate-view-enter">
        <div className="mx-auto max-w-[780px] px-6 py-5">
          <DownloadQueuePanel state={state} coverBaseUrl={coverBaseUrl} />
        </div>
      </div>
    </div>
  );
}
