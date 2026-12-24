import { useI18n } from "../i18n";
import { NAV_VIEWS, navOrder, type NavOptions } from "../utils/navOrder";
import { ModalDialog } from "./ModalDialog";

const IS_MAC =
  typeof navigator !== "undefined" && /Mac|iPhone|iPad|iPod/i.test(navigator.platform || navigator.userAgent);
const MOD_KEY = IS_MAC ? "Cmd" : "Ctrl";

interface ShortcutGroup {
  title: string;
  items: { keys: string[]; label: string }[];
}

export function ShortcutsModal({ nav, onClose }: { nav: NavOptions; onClose: () => void }) {
  const { t } = useI18n();
  return (
    <ModalDialog title={t("shortcuts.title")} onClose={onClose} widthClass="w-[760px] max-w-[calc(100vw-32px)]">
      <ShortcutList nav={nav} />
    </ModalDialog>
  );
}

/** Every shortcut. [nav] is what the sidebar shows, so the section numbers match it. */
export function ShortcutList({ nav }: { nav: NavOptions }) {
  const { t } = useI18n();
  const [sections, navigation, reader]: ShortcutGroup[] = [
    {
      title: t("shortcuts.switchSections"),
      items: navOrder(nav).map((view, i) => ({ keys: [MOD_KEY, String(i + 1)], label: t(NAV_VIEWS[view].label) })),
    },
    {
      title: t("shortcuts.navigation"),
      items: [
        { keys: ["Esc"], label: t("shortcuts.closeOrBack") },
        {
          keys: IS_MAC ? ["Cmd", "["] : ["Alt", "←"],
          label: IS_MAC ? t("shortcuts.backMac") : t("shortcuts.back"),
        },
        { keys: [MOD_KEY, "F"], label: t("shortcuts.focusSearch") },
        { keys: ["F11"], label: t("shortcuts.fullscreen") },
        { keys: ["?"], label: t("shortcuts.toggleHelp") },
      ],
    },
    {
      title: t("shortcuts.reader"),
      items: [
        { keys: ["←", "→"], label: t("shortcuts.prevNextChapter") },
        { keys: [MOD_KEY, "F"], label: t("shortcuts.findInChapter") },
        { keys: ["R"], label: t("shortcuts.toggleReadAloud") },
        { keys: ["P"], label: t("shortcuts.playPause") },
        { keys: [",", "."], label: t("shortcuts.prevNextParagraph") },
        { keys: ["C"], label: t("shortcuts.chaptersDrawer") },
        { keys: ["T"], label: t("shortcuts.readerSettings") },
        { keys: ["M"], label: t("shortcuts.distractionFree") },
        { keys: ["J", "K"], label: t("shortcuts.scroll") },
      ],
    },
  ];

  const group = ({ title, items }: ShortcutGroup) => (
    <section key={title}>
      <h3 className="mb-1 text-body font-semibold">{title}</h3>
      {items.map((item) => (
        <div key={item.label} className="flex items-center justify-between gap-4 py-0.5 text-body">
          <span className="text-muted-foreground">{item.label}</span>
          <span className="flex shrink-0 items-center gap-1">
            {item.keys.map((k) => (
              <kbd
                key={k}
                className="flex h-6 min-w-6 items-center justify-center rounded-control bg-highlight px-1.5 font-mono text-meta text-foreground"
              >
                {k}
              </kbd>
            ))}
          </span>
        </div>
      ))}
    </section>
  );

  return (
    // Two columns, so every shortcut shows at once instead of the last few sitting below the fold.
    <div className="grid gap-x-10 gap-y-5 sm:grid-cols-2">
      <div className="flex flex-col gap-5">{[sections, navigation].map(group)}</div>
      {group(reader)}
    </div>
  );
}
