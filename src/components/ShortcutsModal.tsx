import { ModalDialog } from "./ModalDialog";

const SHORTCUT_GROUPS: { title: string; items: { keys: string[]; label: string }[] }[] = [
  {
    title: "Navigation",
    items: [
      { keys: ["Ctrl", "1–7"], label: "Switch sidebar sections" },
      { keys: ["Esc"], label: "Close dialog or go back" },
      { keys: ["Alt", "←"], label: "Go back (also Mouse Back button)" },
      { keys: ["Ctrl", "F"], label: "Focus search in current view (or /)" },
      { keys: ["F11"], label: "Toggle fullscreen window" },
      { keys: ["?"], label: "Show or hide keyboard shortcuts" },
    ],
  },
  {
    title: "Reader",
    items: [
      { keys: ["←", "→"], label: "Previous / next chapter" },
      { keys: ["C"], label: "Toggle chapters drawer" },
      { keys: ["T"], label: "Toggle typography & reader settings" },
      { keys: ["M"], label: "Toggle distraction-free top bar" },
      { keys: ["J", "K"], label: "Scroll down / up smoothly" },
    ],
  },
];

export function ShortcutsModal({ onClose }: { onClose: () => void }) {
  return (
    <ModalDialog
      title="Keyboard shortcuts"
      onClose={onClose}
      widthClass="w-[460px] max-w-[calc(100vw-32px)]"
    >
      <div className="flex flex-col gap-5">
        {SHORTCUT_GROUPS.map((group) => (
          <section key={group.title}>
            <h4 className="mb-2 text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
              {group.title}
            </h4>
            <div className="divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/50">
              {group.items.map((item) => (
                <div
                  key={item.label}
                  className="flex items-center justify-between gap-4 px-3.5 py-2.5 text-[12.5px]"
                >
                  <span className="text-[var(--text-secondary)]">{item.label}</span>
                  <span className="flex shrink-0 items-center gap-1">
                    {item.keys.map((k) => (
                      <kbd
                        key={k}
                        className="rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-1.5 py-0.5 font-mono text-[11px] font-medium text-[var(--text-primary)]"
                      >
                        {k}
                      </kbd>
                    ))}
                  </span>
                </div>
              ))}
            </div>
          </section>
        ))}
      </div>
    </ModalDialog>
  );
}
