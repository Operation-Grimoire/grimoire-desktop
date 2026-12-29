use super::*;
use grimoire_platform::desktop::{install_menu, open_external};
use views::settings;

pub(super) fn install(ui: AppHandle<State>) -> impl Sized {
    install_menu(move |id| ui.update(move |s, tx| action(s, tx, &id))).expect("desktop menu")
}

pub(super) fn refresh(s: &State) {
    grimoire_platform::desktop::refresh_menu(|id| s.menu_enabled(id));
}
fn action(s: &mut State, tx: &mut rune::Tx, id: &str) {
    if !s.menu_enabled(id) {
        return;
    }
    let route = match id {
        "app.quit" => return tx.quit(),
        "app.about" => Route::Settings(SettingsTab::About),
        "app.settings" => Route::Settings(SettingsTab::Appearance),
        "app.check_updates" | "help.check_updates" => return settings::manual_check(s),
        "file.import_book" => return settings::choose_file(s, tx, settings::FileAction::Import),
        "file.sync_now" => return s.send(Command::SyncCloudNow),
        "view.toggle_sidebar" => return s.dispatch(ShellAction::Collapse),
        "view.library" => Route::Library,
        "view.updates" => Route::Updates,
        "view.browse" => Route::Browse,
        "view.downloads" => Route::Downloads,
        "view.extensions" => Route::Extensions,
        "window.toggle_maximize" => return tx.toggle_maximized(),
        "help.guided_tour" => Route::Settings(SettingsTab::Tours),
        other => {
            let url = match other {
                "help.website" => "https://grimoireapp.org",
                "help.release_notes" => {
                    "https://github.com/Operation-Grimoire/grimoire-desktop/releases"
                }
                "help.report_issue" => {
                    "https://github.com/Operation-Grimoire/grimoire-desktop/issues/new"
                }
                _ => return,
            };
            s.error = open_external(url).is_err();
            return;
        }
    };
    s.dispatch(ShellAction::Navigate(route));
}
