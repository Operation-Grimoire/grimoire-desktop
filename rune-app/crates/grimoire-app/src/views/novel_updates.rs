//! NovelUpdates search, saved series and the series page.
use super::*;
use grimoire_core::{BookRef, Command, NovelUpdatesState, NuSeries, NuTab};
use grimoire_theme::components::{
    ActionButton, ActionSize, BookCard, BookCover, CoverThumb, EmptyState, IconButton,
    IconButtonKind, PageColumn, PageHeader, PageToolbar, SearchInput, SegmentedTabs, StatusBanner,
};
use grimoire_theme::{BODY, Colors, DISPLAY, META, TITLE, Theme, icons, radius};
use rune::{Direction, El, IntoPressHandler, LoopSpec, ScrollSpec, TextEdit, TextStyle, Tx, col, el, icon, row, text};
use rune_headless::Button as HeadlessButton;
use rune_kit::{MenuItem, Placement};
use std::cell::RefCell;
use std::collections::HashSet;

#[derive(Clone, Copy, Default, PartialEq, Eq)]
enum Sort {
    #[default]
    Newest,
    Oldest,
    Title,
}

impl Sort {
    fn keys(self) -> &'static str {
        match self {
            Self::Newest => "nu.sortNewest",
            Self::Oldest => "nu.sortOldest",
            Self::Title => "library.sortTitle",
        }
    }
    fn ascending(self) -> bool {
        !matches!(self, Self::Newest)
    }
}

#[derive(Default)]
struct Ui {
    sort: Sort,
    sort_open: bool,
    description_open: bool,
    releases_all: bool,
    reviews_open: HashSet<String>,
    picker_open: bool,
}

thread_local! {
    static UI: RefCell<Ui> = RefCell::new(Ui::default());
}

fn ui<R>(f: impl FnOnce(&mut Ui) -> R) -> R {
    UI.with(|cell| f(&mut cell.borrow_mut()))
}

fn search(s: &mut State, _: &mut Tx) {
    let query = s.nu_query.text.trim().to_owned();
    if !query.is_empty()
        && s.settings.prefs.show_novel_updates
        && s.startup.state.as_ref().is_some_and(|m| !m.offline && !m.busy)
    {
        s.send(Command::NuSearch { query });
    }
}

fn nu_url(url: &str) -> bool {
    url::Url::parse(url).is_ok_and(|parsed| {
        parsed.scheme() == "https"
            && parsed
                .host_str()
                .is_some_and(|host| host.eq_ignore_ascii_case("novelupdates.com") || host.eq_ignore_ascii_case("www.novelupdates.com"))
    })
}

fn group_digits(value: i64) -> String {
    let digits = value.abs().to_string();
    let mut out = String::new();
    for (index, ch) in digits.chars().enumerate() {
        if index > 0 && (digits.len() - index).is_multiple_of(3) {
            out.push(',');
        }
        out.push(ch);
    }
    if value < 0 {
        format!("-{out}")
    } else {
        out
    }
}

fn rating_label(i: &I18n, rating: Option<f64>, votes: Option<i64>) -> Option<String> {
    let rating = rating.filter(|r| r.is_finite())?;
    let mut label = format!("{rating:.1} / 5");
    if let Some(votes) = votes.filter(|v| *v > 0) {
        let count = group_digits(votes);
        label.push_str(&format!(" ({})", i.t_args("nu.votes", &[("count", &count)])));
    }
    Some(label)
}

fn rating_badge(c: &Colors, label: String) -> El {
    row()
        .gap(4.)
        .center_y()
        .child(icon(&icons::STAR_FILLED, 13.).color(c.premium_gold).a11y_hidden())
        .child(text(label).font(META).color(c.text_secondary))
}

fn action_text<M>(
    c: &Colors,
    key: impl Into<String>,
    label: String,
    press: impl IntoPressHandler<M>,
) -> El {
    let face = row()
        .px(2.)
        .py(1.)
        .radius(radius::CONTROL)
        .hover_fill(c.row_hover)
        .focus_ring(2., 1., c.focus_ring)
        .hover_group()
        .child(
            text(label.clone())
                .font(TextStyle {
                    weight: 600.,
                    ..META
                })
                .color(c.accent)
                .group_color(c.accent_strong),
        );
    HeadlessButton::new(face)
        .label(label)
        .on_press(press)
        .build()
        .key(key.into())
}

fn cover_art(s: &State, t: &Theme, url: Option<&str>, w: f32, h: f32) -> El {
    let c = &t.colors;
    let glyph = (w.min(h) * 0.24).clamp(14., 32.);
    let fallback = icon(&icons::BOOK_OPEN, glyph).color(c.text_muted).a11y_hidden();
    browse::picture(s, url, true, el().size(w, h).center(), fallback)
}

fn cover(s: &State, t: &Theme, url: Option<&str>, w: f32, h: f32) -> El {
    let face = BookCover::new(w, h);
    face.content(cover_art(s, t, url, w, h)).build(&t.colors)
}

fn thumb(s: &State, t: &Theme, url: Option<&str>, w: f32, h: f32) -> El {
    CoverThumb::new(Some(cover_art(s, t, url, w, h)))
        .width(w)
        .height(h)
        .build(&t.colors)
}

fn loading_row(c: &Colors, label: String, key: &str) -> El {
    row()
        .key(key)
        .gap(8.)
        .center_y()
        .py(6.)
        .role("status")
        .child(
            icon(&icons::LOADER, 15.)
                .color(c.text_secondary)
                .looping(LoopSpec::rotation(0.9))
                .a11y_hidden(),
        )
        .child(text(label).font(BODY).color(c.text_secondary))
}

fn exceeds_lines(value: &str, lines: usize) -> bool {
    let content = rune::memo::layout_size("content").map_or(1052., |size| size[0]);
    let width = (content.min(960.) - 48.).max(240.);
    let per_line = (width / 7.5).floor().max(16.) as usize;
    let count: usize = value
        .split('\n')
        .map(|paragraph| {
            let chars = paragraph.chars().count();
            if chars == 0 {
                1
            } else {
                chars.div_ceil(per_line)
            }
        })
        .sum();
    count > lines
}

fn toolbar(s: &State, m: &ReaderState, t: &Theme, nu: &NovelUpdatesState, layer: &mut Vec<El>) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let labels = [
        i.t("common.search"),
        format!("{} {}", i.t("nu.saved"), nu.bookmarks.len()),
    ];
    let selected = if nu.tab == NuTab::Bookmarks { 1 } else { 0 };
    let tabs = SegmentedTabs::new(&labels, Some(selected))
        .key("nu-tabs")
        .build(c, move |s: &mut State, index| {
            let tab = if index == 1 {
                NuTab::Bookmarks
            } else {
                NuTab::Search
            };
            s.send(Command::NuTab { tab });
        });
    let mut toolbar = PageToolbar::new().child(tabs);
    if nu.tab == NuTab::Search {
        let placeholder = i.t(if m.offline {
            "nu.goOnlineToSearch"
        } else {
            "nu.searchPlaceholder"
        });
        let field = SearchInput::field(&s.nu_query, &placeholder)
            .width(Some(300.))
            .disabled(m.offline)
            .on_edit(|s: &mut State| &mut s.nu_query)
            .on_submit(search)
            .build(&t.kit)
            .key("nu-search");
        toolbar = toolbar.child(
            row()
                .grow(1.)
                .justify_end()
                .gap(8.)
                .center_y()
                .flex_wrap()
                .child(field)
                .child(
                    ActionButton::Primary
                        .sm()
                        .build(c, i.t("common.search"), search)
                        .disabled(m.offline || m.busy || s.nu_query.text.trim().is_empty())
                        .key("nu-search-go"),
                ),
        );
    } else if !nu.bookmarks.is_empty() {
        let filter = SearchInput::field(&s.nu_filter, &i.t("nu.filterSaved"))
            .width(Some(220.))
            .on_edit(|s: &mut State| &mut s.nu_filter)
            .build(&t.kit)
            .key("nu-saved-filter");
        let sort = ui(|u| u.sort);
        let trigger = ActionButton::Secondary
            .sm()
            .trailing_icon(if sort.ascending() {
                &icons::ARROW_UP
            } else {
                &icons::ARROW_DOWN
            })
            .build(c, i.t(sort.keys()), move |s: &mut State| {
                ui(|u| {
                    u.sort_open = true;
                });
                let _ = s;
            })
            .key("nu-sort");
        let menu_open = ui(|u| u.sort_open);
        let mut menu = Menu::new("nu-sort-menu")
            .label(i.t("nu.sortSaved"))
            .trigger(trigger)
            .open(menu_open)
            .placement(Placement::BottomEnd)
            .on_close(|_: &mut State| {
                ui(|u| u.sort_open = false);
            });
        for (value, key) in [
            (Sort::Newest, "nu.sortNewest"),
            (Sort::Oldest, "nu.sortOldest"),
            (Sort::Title, "library.sortTitle"),
        ] {
            menu = menu.item(
                MenuItem::new(i.t(key))
                    .key(format!("nu-sort-{key}"))
                    .radio(sort == value)
                    .on_select(move |s: &mut State| {
                        let _ = s;
                        ui(|u| {
                            u.sort = value;
                            u.sort_open = false;
                        });
                    }),
            );
        }
        let sort_menu = menu.build(&t.kit, layer);
        toolbar = toolbar.child(
            row()
                .grow(1.)
                .justify_end()
                .gap(8.)
                .center_y()
                .flex_wrap()
                .child(filter)
                .child(sort_menu),
        );
    }
    toolbar.build()
}

fn content_state(i: &I18n, c: &Colors, offline: bool) -> El {
    if offline {
        EmptyState::new(&icons::WIFI_OFF, c, i.t("nu.goOnlineToSearch"))
            .detail(i.t("nu.searchOfflineHint"))
            .build(c)
            .key("nu-offline")
    } else {
        EmptyState::new(&icons::SEARCH, c, i.t("nu.searchLabel"))
            .build(c)
            .key("nu-initial")
    }
}

fn search_results(s: &State, m: &ReaderState, t: &Theme, nu: &NovelUpdatesState) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let state = &nu.search;
    let mut body = col().w_full().gap(8.);
    if state.loading {
        body = body.child(loading_row(c, i.t("nu.searching"), "nu-searching"));
    }
    if let Some(error) = &state.error {
        body = body.child(
            StatusBanner::danger()
                .key("nu-search-error")
                .message(error.clone())
                .icon(&icons::ALERT_CIRCLE)
                .build(c, &t.kit),
        );
    } else if state.searched && state.results.is_empty() && !state.loading {
        let title = i.t_args("nu.noSearchMatch", &[("query", &state.query)]);
        return body.child(
            EmptyState::new(&icons::SEARCH_X, c, title)
                .build(c)
                .key("nu-no-search-match"),
        );
    }
    if !state.searched && !state.loading && state.error.is_none() {
        return body.child(content_state(i, c, m.offline));
    }
    for (index, result) in state.results.iter().enumerate() {
        let slug = result.slug.clone();
        let title = result.title.clone();
        let mut meta = row().gap(12.).center_y().flex_wrap();
        if let Some(rating) = result.rating.filter(|v| v.is_finite()) {
            meta = meta.child(
                row()
                    .gap(4.)
                    .center_y()
                    .child(icon(&icons::STAR_FILLED, 12.).color(c.premium_gold).a11y_hidden())
                    .child(
                        text(format!("{rating:.1}"))
                            .font(META)
                            .color(c.text_secondary),
                    ),
            );
        }
        if let Some(language) = result.language.as_deref().filter(|v| !v.trim().is_empty()) {
            meta = meta.child(text(language.to_owned()).font(META).color(c.text_secondary));
        }
        if let Some(stats) = result.stats.as_deref().filter(|v| !v.trim().is_empty()) {
            meta = meta.child(
                text(stats.to_owned())
                    .font(META)
                    .color(c.text_secondary)
                    .truncate(),
            );
        }
        let mut face = row()
            .w_full()
            .min_h(72.)
            .gap(12.)
            .center_y()
            .px(10.)
            .py(6.)
            .radius(radius::CONTROL)
            .hover_fill(c.row_hover)
            .focus_ring(2., 1., c.focus_ring)
            .hover_group()
            .child(thumb(s, t, result.cover_url.as_deref(), 42., 60.))
            .child(
                col()
                    .grow(1.)
                    .min_w(0.)
                    .gap(2.)
                    .child(
                        text(result.title.clone())
                            .font(TextStyle {
                                weight: 500.,
                                ..BODY
                            })
                            .color(c.text_primary)
                            .dir(Direction::Auto)
                            .truncate(),
                    )
                    .child(meta),
            );
        let offline = m.offline;
        if offline {
            face = face.opacity(0.55).help(i.t("nu.goOnlineToOpen"));
        }
        body = body.child(
            HeadlessButton::new(face)
                .label(title)
                .disabled(offline)
                .on_press(move |s: &mut State| {
                    if !offline {
                        s.send(Command::NuOpenSeries { slug: slug.clone() });
                    }
                })
                .build()
                .key(format!("nu-result-{index}")),
        );
    }
    body
}

fn filter_bookmarks<'a>(s: &State, nu: &'a NovelUpdatesState) -> Vec<&'a grimoire_core::NuBookmark> {
    let query = s.nu_filter.text.trim().to_lowercase();
    let mut rows: Vec<_> = nu
        .bookmarks
        .iter()
        .filter(|b| {
            query.is_empty()
                || b.title.to_lowercase().contains(&query)
                || b.slug.to_lowercase().contains(&query)
        })
        .collect();
    match ui(|u| u.sort) {
        Sort::Newest => rows.sort_by_key(|b| std::cmp::Reverse(b.added_at)),
        Sort::Oldest => rows.sort_by_key(|b| b.added_at),
        Sort::Title => rows.sort_by_key(|b| b.title.to_lowercase()),
    }
    rows
}

fn bookmarks(s: &State, m: &ReaderState, t: &Theme, nu: &NovelUpdatesState) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    if nu.bookmarks.is_empty() {
        return EmptyState::new(&icons::BOOKMARK, c, i.t("nu.nothingSaved"))
            .detail(i.t("nu.nothingSavedHint"))
            .build(c)
            .key("nu-empty-saved");
    }
    let rows = filter_bookmarks(s, nu);
    if rows.is_empty() {
        let title = i.t_args(
            "nu.noSavedMatch",
            &[("query", s.nu_filter.text.trim())],
        );
        return EmptyState::new(&icons::SEARCH_X, c, title)
            .build(c)
            .key("nu-no-saved-match");
    }
    let offline = m.offline;
    row()
        .key("nu-saved-grid")
        .w_full()
        .flex_wrap()
        .gap(16.)
        .children(rows.into_iter().map(|b| {
            let slug = b.slug.clone();
            let remove_slug = b.slug.clone();
            let width = 148.;
            let mut card = BookCard::new(&b.title, cover_art(s, t, b.cover_url.as_deref(), width, (width * 1.5).round()))
                .width(width)
                .key(format!("nu-saved-{}", b.slug))
                .build(c, move |s: &mut State| {
                    if !offline {
                        s.send(Command::NuOpenSeries { slug: slug.clone() });
                    }
                });
            if offline {
                card = card
                    .disabled(true)
                    .opacity(0.55)
                    .help(i.t("nu.goOnlineToOpen"));
            }
            let remove = IconButton::new(
                &icons::TRASH,
                i.t_args("nu.removeNamedFromSaved", &[("title", &b.title)]),
            )
            .variant(IconButtonKind::Danger)
            .size(ActionSize::Sm)
            .tooltip(i.t("nu.removeFromSaved"))
            .key(format!("nu-remove-{}", b.slug))
            .build(c, move |s: &mut State| {
                s.send(Command::NuRemoveBookmark {
                    slug: remove_slug.clone(),
                });
            });
            let x = if i.is_rtl() { 6. } else { width - 34. };
            el()
                .hover_group()
                .child(card)
                .child(remove.absolute(x, 6.).group_opacity(0.0, 1.0))
        }))
}

fn section(c: &Colors, title: String, children: Vec<El>) -> El {
    col()
        .w_full()
        .gap(6.)
        .child(
            text(title)
                .role("heading")
                .font(TITLE)
                .color(c.text_primary),
        )
        .children(children)
}

fn plain_list(c: &Colors, items: &[String]) -> El {
    row()
        .w_full()
        .flex_wrap()
        .gap(10.)
        .children(items.iter().map(|value| {
            text(value.clone())
                .font(BODY)
                .color(c.text_secondary)
                .dir(Direction::Auto)
        }))
}

fn details_grid(i: &I18n, c: &Colors, sr: &NuSeries) -> Option<El> {
    let yes_no = |v: bool| i.t(if v { "nu.yes" } else { "nu.no" });
    let rows: Vec<(String, Option<String>)> = vec![
        (i.t("nu.factType"), sr.r#type.clone()),
        (i.t("nu.factLanguage"), sr.language.clone()),
        (i.t("nu.factArtist"), Some(sr.artists.join(", "))),
        (i.t("nu.factYear"), sr.year.clone()),
        (i.t("nu.factStatusInOrigin"), sr.status.clone()),
        (i.t("nu.factReleaseFrequency"), sr.release_frequency.clone()),
        (i.t("nu.factLicensed"), sr.licensed.map(yes_no)),
        (
            i.t("nu.factCompletelyTranslated"),
            sr.completely_translated.map(yes_no),
        ),
        (
            i.t("nu.factOriginalPublisher"),
            Some(sr.original_publishers.join(", ")),
        ),
        (
            i.t("nu.factEnglishPublisher"),
            Some(sr.english_publishers.join(", ")),
        ),
        (
            i.t("nu.factReadingLists"),
            sr.reading_list_count.map(|v| v.to_string()),
        ),
    ];
    let rows: Vec<_> = rows
        .into_iter()
        .filter_map(|(label, value)| {
            let value = value.filter(|v| !v.trim().is_empty())?;
            Some((label, value))
        })
        .collect();
    if rows.is_empty() {
        return None;
    }
    Some(section(
        c,
        i.t("nu.details"),
        vec![col().w_full().gap(4.).children(rows.into_iter().map(|(label, value)| {
            row()
                .w_full()
                .gap(24.)
                .items_start()
                .child(
                    el()
                        .w(160.)
                        .shrink()
                        .child(text(label).font(BODY).color(c.text_secondary)),
                )
                .child(
                    text(value)
                        .font(BODY)
                        .color(c.text_primary)
                        .wrap()
                        .wrap_anywhere()
                        .grow(1.)
                        .min_w(0.),
                )
        }))],
    ))
}

fn releases_section(i: &I18n, c: &Colors, sr: &NuSeries, ui_open: bool) -> Option<El> {
    if sr.releases.is_empty() {
        return None;
    }
    let limit = if ui_open { sr.releases.len() } else { 10 };
    let header = row()
        .w_full()
        .gap(16.)
        .child(
            el().w(112.).shrink().child(
                text(i.t("nu.releaseDate"))
                    .font(META)
                    .color(c.text_secondary),
            ),
        )
        .child(
            el().w(190.).shrink().child(
                text(i.t("nu.releaseGroup"))
                    .font(META)
                    .color(c.text_secondary),
            ),
        )
        .child(
            text(i.t("nu.release"))
                .font(META)
                .color(c.text_secondary)
                .grow(1.),
        );
    let mut body = col().w_full().gap(4.).child(header);
    for (index, release) in sr.releases.iter().take(limit).enumerate() {
        let group: El = if release
            .group_url
            .as_deref()
            .is_some_and(nu_url)
        {
            let url = release.group_url.clone().unwrap_or_default();
            action_text(
                c,
                format!("nu-release-group-{index}"),
                release.group.clone(),
                move |_: &mut State, tx: &mut Tx| {
                    let _ = tx.open_url(&url);
                },
            )
        } else {
            text(release.group.clone())
                .font(BODY)
                .color(c.text_primary)
                .wrap()
        };
        body = body.child(
            row()
                .key(format!("nu-release-{index}"))
                .w_full()
                .gap(16.)
                .items_start()
                .child(
                    el().w(112.).shrink().child(
                        text(release.date.clone())
                            .font(BODY)
                            .color(c.text_secondary)
                            .dir(Direction::Ltr),
                    ),
                )
                .child(el().w(190.).shrink().child(group))
                .child(
                    text(release.chapter.clone())
                        .font(BODY)
                        .color(c.text_primary)
                        .wrap()
                        .grow(1.),
                ),
        );
    }
    if sr.releases.len() > 10 || ui_open {
        let label = if ui_open {
            i.t("nu.showLess")
        } else {
            i.t_args(
                "nu.showAll",
                &[("count", &sr.releases.len().to_string())],
            )
        };
        body = body.child(action_text(
            c,
            "nu-releases-toggle",
            label,
            |s: &mut State| {
                let _ = s;
                ui(|u| u.releases_all = !u.releases_all);
            },
        ));
    }
    Some(section(c, i.t("nu.latestReleases"), vec![body]))
}

fn reviews_section(s: &State, t: &Theme, sr: &NuSeries, expanded: &HashSet<String>) -> Option<El> {
    let i = &s.i18n;
    let c = &t.colors;
    if sr.reviews.is_empty() {
        return None;
    }
    let title = sr
        .review_count
        .map(|count| i.t_args("nu.reviewsCount", &[("count", &count.to_string())]))
        .unwrap_or_else(|| i.t("nu.reviews"));
    let mut body = col().w_full().gap(16.);
    for (index, review) in sr.reviews.iter().enumerate() {
        let open = expanded.contains(&review.id);
        let mut meta = row().gap(12.).center_y().flex_wrap();
        meta = meta.child(
            text(review.author.clone())
                .font(META)
                .color(c.text_primary),
        );
        if let Some(rating) = review.rating.filter(|v| v.is_finite()) {
            meta = meta.child(
                text(format!("{rating:.1}/5"))
                    .font(META)
                    .color(c.text_secondary),
            );
        }
        if let Some(date) = review.date.as_deref().filter(|v| !v.trim().is_empty()) {
            meta = meta.child(
                text(date.to_owned())
                    .font(META)
                    .color(c.text_secondary),
            );
        }
        if let Some(progress) = review.progress.as_deref().filter(|v| !v.trim().is_empty()) {
            meta = meta.child(
                text(i.t_args("nu.reviewProgress", &[("progress", progress)]))
                    .font(META)
                    .color(c.text_secondary),
            );
        }
        if let Some(likes) = review.likes
            && likes > 0
        {
            meta = meta.child(
                text(i.t_args("nu.reviewLikes", &[("count", &likes.to_string())]))
                    .font(META)
                    .color(c.text_secondary),
            );
        }
        let long = review.body.chars().count() > 420 || review.body.matches('\n').count() >= 4;
        let mut text_el = text(review.body.clone())
            .font(BODY)
            .color(c.text_secondary)
            .wrap()
            .wrap_anywhere()
            .selectable(true);
        if !open && long {
            text_el = text_el.max_lines(6);
        }
        let mut item = col().key(format!("nu-review-{index}")).w_full().gap(4.).child(meta).child(text_el);
        if long || open {
            let id = review.id.clone();
            item = item.child(action_text(
                c,
                format!("nu-review-toggle-{index}"),
                i.t(if open { "nu.showLess" } else { "detail.readMore" }),
                move |_: &mut State| {
                    let id = id.clone();
                    ui(|u| {
                        if !u.reviews_open.remove(&id) {
                            u.reviews_open.insert(id);
                        }
                    });
                },
            ));
        }
        body = body.child(item);
    }
    if nu_url(&sr.url) {
        let url = sr.url.clone();
        body = body.child(action_text(
            c,
            "nu-more-reviews",
            i.t("nu.moreReviews"),
            move |_: &mut State, tx: &mut Tx| {
                let _ = tx.open_url(&url);
            },
        ));
    }
    Some(section(c, title, vec![body]))
}

fn linked_line(s: &State, m: &ReaderState, t: &Theme, sr: &NuSeries, nu: &NovelUpdatesState) -> Option<El> {
    let c = &t.colors;
    let keys: HashSet<_> = nu
        .links
        .iter()
        .filter(|l| l.slug == sr.slug)
        .map(|l| (l.source_id.as_str(), l.novel_url.as_str()))
        .collect();
    let books: Vec<_> = m
        .library
        .iter()
        .filter(|b| keys.contains(&(b.source_id.as_str(), b.novel_url.as_str())))
        .collect();
    if books.is_empty() {
        return None;
    }
    let marker = "\u{0}";
    let template = s.i18n.t_args("nu.linkedTo", &[("title", marker)]);
    let mut parts = template.split(marker);
    let before = parts.next().unwrap_or_default().to_owned();
    let after = parts.next().unwrap_or_default().to_owned();
    let mut line = row().w_full().flex_wrap().gap(4.).center_y().child(
        text(before)
            .font(BODY)
            .color(c.text_secondary),
    );
    for (index, book) in books.iter().enumerate() {
        if index > 0 {
            line = line.child(text(", ").font(BODY).color(c.text_secondary));
        }
        let source_id = book.source_id.clone();
        let novel_url = book.novel_url.clone();
        line = line.child(action_text(
            c,
            format!("nu-linked-{index}"),
            book.novel.title.clone(),
            move |s: &mut State| {
                s.send(Command::OpenSaved {
                    source_id: source_id.clone(),
                    novel_url: novel_url.clone(),
                });
            },
        ));
    }
    if !after.trim().is_empty() {
        line = line.child(
            text(after)
                .font(BODY)
                .color(c.text_secondary),
        );
    }
    Some(line.key("nu-linked-line"))
}

fn series_page(
    s: &State,
    m: &ReaderState,
    t: &Theme,
    sr: &NuSeries,
    nu: &NovelUpdatesState,
    layer: &mut Vec<El>,
) -> El {
    let i = &s.i18n;
    let c = &t.colors;
    let saved = nu.bookmarks.iter().any(|b| b.slug == sr.slug);
    let meta = NuSeries {
        title: sr.title.clone(),
        url: sr.url.clone(),
        slug: sr.slug.clone(),
        cover_url: sr.cover_url.clone(),
        ..Default::default()
    };
    let mut info = col()
        .grow(1.)
        .min_w(280.)
        .gap(8.)
        .child(
            text(sr.title.clone())
                .role("heading")
                .font(DISPLAY)
                .color(c.text_primary)
                .dir(Direction::Auto)
                .wrap()
                .selectable(true),
        );
    let mut meta_line = row().gap(16.).center_y().flex_wrap();
    if let Some(label) = rating_label(i, sr.rating, sr.rating_votes) {
        meta_line = meta_line.child(rating_badge(c, label));
    }
    if !sr.authors.is_empty() {
        meta_line = meta_line.child(
            text(sr.authors.join(", "))
                .font(BODY)
                .color(c.text_secondary)
                .dir(Direction::Auto),
        );
    }
    if sr.rating.is_some() || !sr.authors.is_empty() {
        info = info.child(meta_line);
    }
    let mut actions = row().gap(8.).flex_wrap().center_y();
    let bookmark = ActionButton::Primary
        .build(
            c,
            i.t(if saved {
                "nu.removeFromSaved"
            } else {
                "nu.save"
            }),
            move |s: &mut State| s.send(bookmark(&meta, saved)),
        )
        .key("nu-bookmark");
    let title_for_picker = sr.title.clone();
    let link = ActionButton::Secondary
        .build(c, i.t("nu.linkToLibrary"), move |s: &mut State| {
            s.nu_link = TextEdit::new(title_for_picker.clone());
            ui(|u| u.picker_open = true);
        })
        .key("nu-link-library");
    actions = actions.child(bookmark).child(link);
    if nu_url(&sr.url) {
        let url = sr.url.clone();
        actions = actions.child(
            ActionButton::Secondary
                .build(c, i.t("common.openInBrowser"), move |_: &mut State, tx: &mut Tx| {
                    let _ = tx.open_url(&url);
                })
                .key("nu-open-site"),
        );
    }
    info = info.child(actions);
    if let Some(line) = linked_line(s, m, t, sr, nu) {
        info = info.child(line);
    }
    let hero = row()
        .key("nu-series-hero")
        .w_full()
        .gap(24.)
        .items_start()
        .flex_wrap()
        .child(cover(s, t, sr.cover_url.as_deref(), 152., 228.))
        .child(info);

    let expanded = ui(|u| u.reviews_open.clone());
    let description_open = ui(|u| u.description_open);
    let releases_open = ui(|u| u.releases_all);
    let mut details = col().w_full().gap(24.);
    if let Some(description) = sr
        .description
        .as_deref()
        .filter(|v| !v.trim().is_empty())
    {
        let long = exceeds_lines(description, 5);
        let mut body = col().w_full().gap(4.).child(
            text(description.to_owned())
                .key("nu-description")
                .font(BODY)
                .color(c.text_secondary)
                .wrap()
                .wrap_anywhere()
                .selectable(true)
                .max_lines(if description_open { 100_000 } else { 5 }),
        );
        if long || description_open {
            body = body.child(action_text(
                c,
                "nu-description-toggle",
                i.t(if description_open {
                    "nu.showLess"
                } else {
                    "detail.readMore"
                }),
                |_: &mut State| {
                    ui(|u| u.description_open = !u.description_open);
                },
            ));
        }
        details = details.child(body);
    }
    if !sr.genres.is_empty() {
        details = details.child(section(
            c,
            i.t("nu.genres"),
            vec![plain_list(c, &sr.genres)],
        ));
    }
    if !sr.tags.is_empty() {
        details = details.child(section(c, i.t("nu.tags"), vec![plain_list(c, &sr.tags)]));
    }
    if let Some(grid) = details_grid(i, c, sr) {
        details = details.child(grid);
    }
    if !sr.associated_names.is_empty() {
        details = details.child(section(
            c,
            i.t("nu.alsoKnownAs"),
            vec![col().w_full().gap(2.).children(sr.associated_names.iter().map(|name| {
                text(name.clone())
                    .font(BODY)
                    .color(c.text_secondary)
                    .dir(Direction::Auto)
                    .wrap()
            }))],
        ));
    }
    if let Some(releases) = releases_section(i, c, sr, releases_open) {
        details = details.child(releases);
    }
    if !sr.recommendations.is_empty() {
        let offline = m.offline;
        details = details.child(section(
            c,
            i.t("nu.recommended"),
            vec![row().w_full().flex_wrap().gap(8.).children(
                sr.recommendations.iter().map(move |rec| {
                    let slug = rec.slug.clone();
                    ActionButton::Secondary
                        .sm()
                        .disabled(offline)
                        .build(c, rec.title.clone(), move |s: &mut State| {
                            if !offline {
                                s.send(Command::NuOpenSeries { slug: slug.clone() });
                            }
                        })
                }),
            )],
        ));
    }
    if let Some(reviews) = reviews_section(s, t, sr, &expanded) {
        details = details.child(reviews);
    }

    if ui(|u| u.picker_open) {
        picker_dialog(s, m, t, sr, nu, layer);
    }

    col()
        .key("nu-series-page")
        .w_full()
        .gap(24.)
        .child(hero)
        .child(details)
}

fn picker_dialog(
    s: &State,
    m: &ReaderState,
    t: &Theme,
    sr: &NuSeries,
    nu: &NovelUpdatesState,
    layer: &mut Vec<El>,
) {
    let i = &s.i18n;
    let c = &t.colors;
    let query = s.nu_link.text.trim().to_lowercase();
    let title_key = i.t_args("nu.linkTitled", &[("title", &sr.title)]);
    let own_names: Vec<String> = std::iter::once(sr.title.to_lowercase())
        .chain(sr.associated_names.iter().map(|n| n.to_lowercase()))
        .collect();
    let books: Vec<_> = m
        .library
        .iter()
        .filter(|b| b.favorite)
        .filter(|b| {
            if query.is_empty() {
                return true;
            }
            let name = b.novel.title.to_lowercase();
            name.contains(&query)
                || (query == sr.title.to_lowercase()
                    && own_names.iter().any(|n| n.contains(&name) || name.contains(n)))
        })
        .collect();
    let field = SearchInput::field(&s.nu_link, &i.t("nu.filterLibrary"))
        .width(None)
        .on_edit(|s: &mut State| &mut s.nu_link)
        .build(&t.kit)
        .key("nu-picker-search");
    let mut body = col().w_full().gap(8.).child(field);
    if books.is_empty() {
        body = body.child(
            text(i.t("nu.noLibraryMatch"))
                .font(BODY)
                .color(c.text_secondary)
                .wrap(),
        );
    } else {
        let mut rows = col().w_full().gap(2.);
        for (index, book) in books.into_iter().enumerate() {
            let current = nu
                .links
                .iter()
                .find(|l| l.source_id == book.source_id && l.novel_url == book.novel_url);
            let here = current.is_some_and(|l| l.slug == sr.slug);
            let source_id = book.source_id.clone();
            let novel_url = book.novel_url.clone();
            let slug = sr.slug.clone();
            let series_title = sr.title.clone();
            let book_title = book.novel.title.clone();
            let mut text_col = col()
                .grow(1.)
                .min_w(0.)
                .gap(2.)
                .child(
                    text(book_title.clone())
                        .font(TextStyle {
                            weight: 500.,
                            ..BODY
                        })
                        .color(c.text_primary)
                        .dir(Direction::Auto)
                        .truncate(),
                );
            if let Some(link) = current.filter(|l| l.slug != sr.slug) {
                let linked_title = link
                    .title
                    .clone()
                    .filter(|v| !v.trim().is_empty())
                    .unwrap_or_else(|| link.slug.clone());
                text_col = text_col.child(
                    text(i.t_args("nu.linkedTo", &[("title", &linked_title)]))
                        .font(META)
                        .color(c.text_secondary)
                        .truncate(),
                );
            }
            let face = row()
                .w_full()
                .min_h(64.)
                .gap(12.)
                .center_y()
                .px(8.)
                .py(4.)
                .radius(radius::CONTROL)
                .hover_fill(c.row_hover)
                .focus_ring(2., 1., c.focus_ring)
                .hover_group()
                .child(thumb(s, t, book.novel.thumbnail_url.as_deref(), 38., 54.))
                .child(text_col)
                .child(
                    text(i.t(if here { "nu.unlink" } else { "nu.link" }))
                        .font(TextStyle {
                            weight: 500.,
                            ..META
                        })
                        .color(c.accent),
                );
            let action = HeadlessButton::new(face)
                .label(book_title)
                .on_press(move |s: &mut State| {
                    if here {
                        s.send(Command::NuUnlink {
                            source_id: source_id.clone(),
                            novel_url: novel_url.clone(),
                        });
                    } else {
                        s.send(Command::NuLink {
                            source_id: source_id.clone(),
                            novel_url: novel_url.clone(),
                            slug: slug.clone(),
                            title: series_title.clone(),
                        });
                        s.nu_link = TextEdit::default();
                        ui(|u| u.picker_open = false);
                    }
                })
                .build()
                .key(format!("nu-pick-{index}"));
            rows = rows.child(action);
        }
        body = body.child(rows);
    }
    ModalDialog::new("nu-library-picker", title_key)
        .width(520.)
        .fit()
        .body_padded(true)
        .body_scrollable(true)
        .open(true)
        .close_label(i.t("common.close"))
        .on_close(|s: &mut State| {
            ui(|u| u.picker_open = false);
            s.nu_link = TextEdit::default();
        })
        .child(body)
        .build(&t.kit, layer);
}

pub(super) fn view(s: &State, m: &ReaderState, t: &Theme) -> El {
    if !s.settings.prefs.show_novel_updates {
        return el();
    }
    let i = &s.i18n;
    let c = &t.colors;
    let empty = NovelUpdatesState::default();
    let nu = m.novel_updates.as_ref().unwrap_or(&empty);
    let (panel, mut layer): (Option<&grimoire_core::SeriesPanel>, Vec<El>) = (nu.series.as_ref(), Vec::new());
    let header = if panel.is_some() {
        let back = IconButton::new(&icons::ARROW_LEFT, i.t("common.back"))
            .variant(IconButtonKind::Ghost)
            .mirror_in_rtl(true)
            .key("nu-back")
            .build(c, |s: &mut State| s.send(Command::NuCloseSeries));
        PageHeader::new(i.t("nu.title"))
            .key("nu-header")
            .leading(back)
            .build(c)
    } else {
        ui(|u| {
            if u.picker_open {
                u.picker_open = false;
            }
        });
        PageHeader::new(i.t("nu.title")).key("nu-header").build(c)
    };
    let mut page = col().grow(1.).min_h(0.).child(header);
    if panel.is_none() {
        page = page.child(toolbar(s, m, t, nu, &mut layer));
    }
    let mut scroll = col()
        .grow(1.)
        .min_h(0.)
        .scroll(ScrollSpec::default());
    let mut column = PageColumn::new();
    if let Some(panel) = panel {
        let mut body = col().w_full().gap(12.);
        if panel.loading {
            body = body.child(loading_row(c, i.t("nu.loadingSeries"), "nu-series-loading"));
        }
        if let Some(error) = &panel.error {
            let slug = panel.slug.clone();
            body = body.child(
                StatusBanner::danger()
                    .key("nu-series-error")
                    .message(error.clone())
                    .icon(&icons::ALERT_CIRCLE)
                    .action(
                        ActionButton::Secondary
                            .sm()
                            .build(c, i.t("common.retry"), move |s: &mut State| {
                                s.send(Command::NuOpenSeries { slug: slug.clone() });
                            })
                            .disabled(m.offline)
                            .key("nu-series-retry"),
                    )
                    .build(c, &t.kit),
            );
        }
        if let Some(series) = &panel.series {
            body = body.child(series_page(s, m, t, series, nu, &mut layer));
        }
        column = column.child(body);
    } else if nu.tab == NuTab::Bookmarks {
        column = column.child(bookmarks(s, m, t, nu));
    } else {
        column = column.child(search_results(s, m, t, nu));
    }
    scroll = scroll.child(column.build());
    page.child(scroll).children(layer)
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
