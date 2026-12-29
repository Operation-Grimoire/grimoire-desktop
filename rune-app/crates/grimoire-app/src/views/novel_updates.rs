use super::*;
use rune::{ScrollSpec, Tx};

fn search(s: &mut State, _: &mut Tx) {
    let query = s.nu_query.text.trim().to_owned();
    if !query.is_empty()
        && s.settings.prefs.show_novel_updates
        && s.startup.state.as_ref().is_some_and(|m| !m.offline)
    {
        s.send(Command::NuSearch { query });
    }
}

pub(super) fn view(s: &State, m: &ReaderState, t: &Theme) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let mut body = col()
        .grow(1.)
        .min_h(0.)
        .gap(12.)
        .px(space::PAGE)
        .child(SectionHeader::build(c, i.t("nu.title"), el()))
        .child(
            row()
                .gap(8.)
                .child(
                    SearchInput::field(&s.nu_query, &i.t("nu.searchPlaceholder"))
                        .on_edit(|s: &mut State| &mut s.nu_query)
                        .on_submit(search)
                        .build(&t.kit)
                        .grow(1.),
                )
                .child(
                    ActionButton::Primary
                        .build(c, i.t("common.search"), search)
                        .disabled(m.offline),
                ),
        );
    if m.offline {
        body = body.child(
            text(i.t("nu.searchOfflineHint"))
                .font(BODY)
                .color(c.text_secondary),
        );
    }
    if let Some(nu) = &m.novel_updates {
        let mut list = col()
            .grow(1.)
            .min_h(0.)
            .gap(6.)
            .scroll(ScrollSpec::default());
        if nu.search.loading {
            list = list.child(text(i.t("nu.searching")).color(c.text_secondary));
        }
        if nu.search.error.is_some() {
            list = list.child(text(i.t("errors.actionFailed")).color(c.warn));
        }
        let series = |title: &str, url: &str| {
            let url = url.to_owned();
            ActionButton::Ghost
                .build(c, title.to_owned(), move |s: &mut State| {
                    s.error = grimoire_platform::desktop::open_external(&url).is_err()
                })
                .disabled(m.offline)
        };
        if nu.search.searched {
            list = list.children(nu.search.results.iter().map(|r| series(&r.title, &r.url)));
        } else {
            list = list.children(nu.bookmarks.iter().map(|b| series(&b.title, &b.url)));
        }
        body = body.child(list);
    }
    body
}
