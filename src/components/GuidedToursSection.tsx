import { CheckCircle2, Play, RotateCcw } from "lucide-react";
import { useI18n } from "../i18n";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { GUIDED_TOURS, isTourCompleted, withTourReset } from "../utils/guidedTours";
import { startGuidedTour } from "./GuidedTour";
import { SettingRow } from "./SettingRow";
import { useToast } from "./Toast";

/** Settings → Guided tours: start, replay or reset each tour, as Android's More → Tours. */
export function GuidedToursSection() {
  const { t } = useI18n();
  const [prefs, updatePrefs] = useDesktopPrefs();
  const { showToast } = useToast();
  const completed = prefs.completedTours;
  const anyCompleted = GUIDED_TOURS.some((tour) => isTourCompleted(completed, tour));

  return (
    <section className="border-t border-[var(--border-hairline)] pt-6">
      <div className="flex items-center justify-between">
        <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
          {t("tours.section")}
        </h2>
        <button
          type="button"
          disabled={!anyCompleted}
          onClick={() => {
            updatePrefs({ completedTours: withTourReset(completed) });
            showToast(t("tours.reset"), "success");
          }}
          className="inline-flex h-7 items-center gap-1.5 rounded-full px-2.5 text-[12px] font-medium text-[var(--text-secondary)] transition-colors hover:text-[var(--text-primary)] disabled:opacity-40"
        >
          <RotateCcw className="h-3 w-3" />
          {t("tours.resetAll")}
        </button>
      </div>
      <p className="mt-1 text-[12px] text-[var(--text-secondary)]">
        {t("tours.sectionDescription")}
      </p>
      <div className="mt-3 divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60">
        {GUIDED_TOURS.map((tour) => {
          const done = isTourCompleted(completed, tour);
          return (
            <SettingRow
              key={tour.id}
              title={
                <span className="inline-flex items-center gap-1.5">
                  {t(tour.title)}
                  {done && (
                    <CheckCircle2 aria-label={t("tours.completed")} className="h-3.5 w-3.5 text-[var(--accent)]" />
                  )}
                </span>
              }
              subtitle={tour.hint ? `${t(tour.description)} ${t(tour.hint)}` : t(tour.description)}
            >
              <div className="flex shrink-0 items-center gap-1.5">
                {done && (
                  <button
                    type="button"
                    aria-label={t("tours.resetNamed", { title: t(tour.title) })}
                    title={t("tours.markNotTaken")}
                    onClick={() => updatePrefs({ completedTours: withTourReset(completed, tour.id) })}
                    className="flex h-8 w-8 items-center justify-center rounded-full text-[var(--text-muted)] transition-colors hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
                  >
                    <RotateCcw className="h-3.5 w-3.5" />
                  </button>
                )}
                <button
                  type="button"
                  aria-label={t(done ? "tours.replayNamed" : "tours.startNamed", { title: t(tour.title) })}
                  onClick={() => {
                    startGuidedTour(tour.id);
                    if (tour.view === "READER") showToast(t("tours.readerStartsLater"), "info");
                  }}
                  className="inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--accent)] hover:text-[var(--accent)]"
                >
                  <Play className="h-3 w-3" />
                  {done ? t("tours.replay") : t("tours.start")}

                </button>
              </div>
            </SettingRow>
          );
        })}
      </div>
    </section>
  );
}
