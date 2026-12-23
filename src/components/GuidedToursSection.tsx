import { Button } from "@/components/ui/button";
import { useI18n } from "../i18n";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { GUIDED_TOURS, isTourCompleted, withTourReset } from "../utils/guidedTours";
import { startGuidedTour } from "./GuidedTour";
import { SettingGroup, SettingRow, SettingsPage } from "./SettingRow";
import { useToast } from "./Toast";

/** Settings → Guided tours: start, replay or reset each tour, as Android's More → Tours. */
export function GuidedToursSection() {
  const { t } = useI18n();
  const [prefs, updatePrefs] = useDesktopPrefs();
  const { showToast } = useToast();
  const completed = prefs.completedTours;
  const anyCompleted = GUIDED_TOURS.some((tour) => isTourCompleted(completed, tour));

  return (
    <SettingsPage title={t("tours.section")}>
      <SettingGroup>
        {GUIDED_TOURS.map((tour) => {
          const done = isTourCompleted(completed, tour);
          return (
            <SettingRow key={tour.id} title={t(tour.title)} hint={tour.hint && t(tour.hint)}>
              <Button
                aria-label={t(done ? "tours.replayNamed" : "tours.startNamed", { title: t(tour.title) })}
                onClick={() => {
                  startGuidedTour(tour.id);
                  if (tour.view === "READER") showToast(t("tours.readerStartsLater"), "info");
                }}
              >
                {done ? t("tours.replay") : t("tours.start")}
              </Button>
            </SettingRow>
          );
        })}
      </SettingGroup>
      {anyCompleted && (
        <Button
          variant="ghost"
          className="-ms-3 mt-2"
          onClick={() => {
            updatePrefs({ completedTours: withTourReset(completed) });
            showToast(t("tours.reset"), "success");
          }}
        >
          {t("tours.resetAll")}
        </Button>
      )}
    </SettingsPage>
  );
}
