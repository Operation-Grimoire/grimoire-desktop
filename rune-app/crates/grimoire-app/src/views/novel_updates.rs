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
    if !s.settings.prefs.show_novel_updates {
        return el();
    }
    let Some(nu) = &m.novel_updates else {
        return body;
    };
    use grimoire_core::NuTab;
    let mut tabs = row().gap(8.);
    for (tab, key) in [
        (NuTab::Search, "nu.searchLabel"),
        (NuTab::Bookmarks, "nu.saved"),
    ] {
        tabs = tabs.child(
            ActionButton::Secondary
                .build(c, i.t(key), move |s: &mut State| {
                    s.send(Command::NuTab { tab })
                })
                .disabled(nu.tab == tab && nu.series.is_none()),
        );
    }
    body = body.child(tabs);
    let mut list = col()
        .grow(1.)
        .min_h(0.)
        .gap(10.)
        .scroll(ScrollSpec::default());
    if let Some(panel) = &nu.series {
        list = list.child(
            ActionButton::Ghost
                .build(c, i.t("common.back"), |s: &mut State| {
                    s.send(Command::NuCloseSeries)
                })
                .key("nu-back"),
        );
        if panel.loading {
            list = list.child(browse::note(t, i.t("nu.loadingSeries")));
        }
        if let Some(error) = &panel.error {
            list = list.child(browse::note(t, error.clone()));
        }
        if let Some(series) = &panel.series {
            list = list.child(series_page(s, m, t, series, nu));
        }
    } else if nu.tab == NuTab::Bookmarks {
        if nu.bookmarks.is_empty() {
            list = list.child(browse::note(t, i.t("nu.nothingSavedHint")));
        }
        for b in &nu.bookmarks {
            let slug = b.slug.clone();
            list = list.child(
                row()
                    .gap(8.)
                    .child(open(t, m, &b.title, &slug).grow(1.).min_w(0.))
                    .child(ActionButton::Ghost.build(
                        c,
                        i.t("nu.removeFromSaved"),
                        move |s: &mut State| {
                            s.send(Command::NuRemoveBookmark { slug: slug.clone() })
                        },
                    )),
            );
        }
    } else {
        if nu.search.loading {
            list = list.child(browse::note(t, i.t("nu.searching")));
        }
        if let Some(error) = &nu.search.error {
            list = list.child(browse::note(t, error.clone()));
        } else if nu.search.searched && nu.search.results.is_empty() {
            list = list.child(browse::note(
                t,
                i.t_args("nu.noSearchMatch", &[("query", &nu.search.query)]),
            ));
        }
        for r in &nu.search.results {
            list = list.child(open(t, m, &r.title, &r.slug));
        }
    }
    body = body.child(list);
    body
}

use grimoire_core::{BookRef, NovelUpdatesState, NuSeries};
fn open(t: &Theme, m: &ReaderState, title: &str, slug: &str) -> El {
    let slug = slug.to_owned();
    ActionButton::Ghost
        .build(&t.colors, title.to_owned(), move |s: &mut State| {
            s.send(Command::NuOpenSeries { slug: slug.clone() })
        })
        .disabled(m.offline)
}
fn bookmark(series: &NuSeries, saved: bool) -> Command {
    if saved {
        Command::NuRemoveBookmark {
            slug: series.slug.clone(),
        }
    } else {
        Command::NuSaveBookmark {
            slug: series.slug.clone(),
            title: series.title.clone(),
            url: series.url.clone(),
            cover_url: series.cover_url.clone(),
        }
    }
}
pub(super) fn link(
    t: &Theme,
    key: BookRef,
    slug: &str,
    title: &str,
    label: String,
    linked: bool,
) -> El {
    let (slug, title) = (slug.to_owned(), title.to_owned());
    ActionButton::Secondary.build(&t.colors, label, move |s: &mut State| {
        let BookRef {
            source_id,
            novel_url,
        } = key.clone();
        s.send(if linked {
            Command::NuUnlink {
                source_id,
                novel_url,
            }
        } else {
            Command::NuLink {
                source_id,
                novel_url,
                slug: slug.clone(),
                title: title.clone(),
            }
        });
    })
}
fn series_page(s: &State, m: &ReaderState, t: &Theme, sr: &NuSeries, nu: &NovelUpdatesState) -> El {
    let (i, c) = (&s.i18n, &t.colors);
    let saved = nu.bookmarks.iter().any(|b| b.slug == sr.slug);
    let meta = NuSeries {
        title: sr.title.clone(),
        url: sr.url.clone(),
        slug: sr.slug.clone(),
        cover_url: sr.cover_url.clone(),
        ..Default::default()
    };
    let mut page = col()
        .gap(10.)
        .w_full()
        .child(
            text(sr.title.clone())
                .font(BODY)
                .color(c.text_primary)
                .wrap(),
        )
        .child(
            ActionButton::Primary
                .build(
                    c,
                    i.t(if saved {
                        "nu.removeFromSaved"
                    } else {
                        "nu.save"
                    }),
                    move |s: &mut State| s.send(bookmark(&meta, saved)),
                )
                .key("nu-bookmark"),
        );
    if let Some(description) = &sr.description {
        page = page.child(browse::note(t, description.clone()));
    }
    for (key, value) in [
        ("nu.factType", sr.r#type.clone()),
        ("detail.fieldAuthor", Some(sr.authors.join(", "))),
        ("nu.factArtist", Some(sr.artists.join(", "))),
        ("nu.factLanguage", sr.language.clone()),
        ("nu.factYear", sr.year.clone()),
        ("nu.factStatusInOrigin", sr.status.clone()),
        ("nu.factReleaseFrequency", sr.release_frequency.clone()),
        (
            "nu.factReadingLists",
            sr.reading_list_count.map(|n| n.to_string()),
        ),
        (
            "nu.factOriginalPublisher",
            Some(sr.original_publishers.join(", ")),
        ),
        (
            "nu.factEnglishPublisher",
            Some(sr.english_publishers.join(", ")),
        ),
        (
            "nu.factLicensed",
            sr.licensed.map(|v| i.t(if v { "nu.yes" } else { "nu.no" })),
        ),
        (
            "nu.factCompletelyTranslated",
            sr.completely_translated
                .map(|v| i.t(if v { "nu.yes" } else { "nu.no" })),
        ),
        ("nu.alsoKnownAs", Some(sr.associated_names.join(", "))),
        ("nu.genres", Some(sr.genres.join(", "))),
        ("nu.tags", Some(sr.tags.join(", "))),
    ] {
        if let Some(v) = value.filter(|v| !v.is_empty()) {
            page = page.child(browse::note(t, format!("{} · {v}", i.t(key))));
        }
    }
    if let Some(rating) = sr.rating {
        page = page.child(browse::note(
            t,
            i.t_args("nu.ratingLabel", &[("rating", &rating.to_string())]),
        ));
    }
    if !sr.releases.is_empty() {
        page = page.child(browse::note(t, i.t("nu.latestReleases")));
    }
    for r in &sr.releases {
        page = page.child(browse::note(
            t,
            format!("{} · {} · {}", r.date, r.group, r.chapter),
        ));
    }
    if !sr.recommendations.is_empty() {
        page = page.child(browse::note(t, i.t("nu.recommended")));
    }
    for r in &sr.recommendations {
        page = page.child(open(t, m, &r.title, &r.slug));
    }
    if !sr.reviews.is_empty() {
        page = page.child(browse::note(t, i.t("nu.reviews")));
    }
    for r in &sr.reviews {
        page = page.child(browse::note(t, format!("{} · {}", r.author, r.body)));
    }
    page = page.child(browse::note(t, i.t("nu.linkToLibrary"))).child(
        SearchInput::field(&s.nu_filter, &i.t("nu.filterLibrary"))
            .on_edit(|s: &mut State| &mut s.nu_filter)
            .build(&t.kit),
    );
    let filter = s.nu_filter.text.trim().to_lowercase();
    for book in m
        .library
        .iter()
        .filter(|b| b.favorite && b.novel.title.to_lowercase().contains(&filter))
        .take(30)
    {
        let linked = nu.links.iter().any(|l| {
            l.source_id == book.source_id && l.novel_url == book.novel_url && l.slug == sr.slug
        });
        let label = format!(
            "{} · {}",
            i.t(if linked { "nu.unlink" } else { "nu.link" }),
            book.novel.title
        );
        page = page.child(link(t, book.into(), &sr.slug, &sr.title, label, linked));
    }
    page
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn bookmark_and_series_contracts() {
        let sr = NuSeries {
            slug: "series".into(),
            ..Default::default()
        };
        for (cmd, method) in [
            (bookmark(&sr, false), "nuSaveBookmark"),
            (bookmark(&sr, true), "nuRemoveBookmark"),
            (Command::NuCloseSeries, "nuCloseSeries"),
            (
                Command::NuTab {
                    tab: grimoire_core::NuTab::Bookmarks,
                },
                "showNovelUpdates",
            ),
        ] {
            assert_eq!(serde_json::json!(cmd)["method"], method);
        }
    }
}
