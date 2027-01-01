//! Grimoire's icon catalog, drawn on a common 24-point grid with a uniform 1.7 stroke.
use rune::Icon;

pub static LOGO: Icon = Icon::svg(
    "grimoire",
    include_str!("../../../../src/assets/logo-small.svg"),
);

macro_rules! outline {
    ($name:ident, $path:literal) => {
        pub static $name: Icon = Icon {
            name: stringify!($name),
            view: 24.,
            body: concat!(
                r#"<path fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" d=""#,
                $path,
                r#""/>"#
            ),
        };
    };
}
macro_rules! solid {
    ($name:ident, $path:literal) => {
        pub static $name: Icon = Icon {
            name: stringify!($name),
            view: 24.,
            body: concat!(r#"<path fill="currentColor" d=""#, $path, r#""/>"#),
        };
    };
}

// Shell and navigation
outline!(LIBRARY, "M4 4v16M8 4v16M12 7v13M15 4l5 15M4 8h4m-4 9h4");
outline!(UPDATES, "M4 10a8 8 0 0 1 14-3l2 3m0-6v6h-6M20 14a8 8 0 0 1-14 3l-2-3m0 6v-6h6");
outline!(HISTORY, "M3 11a9 9 0 1 1 2 7M3 5v6h6m3-4v6l3 2");
outline!(BROWSE, "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M16 8l-2.6 5.4L8 16l2.6-5.4Z");
outline!(EXTENSIONS, "M4 4h6a2.5 2.5 0 1 1 5 0h4v6a2.5 2.5 0 1 1 0 5v5h-6a2.5 2.5 0 1 0-5 0H4v-6a2.5 2.5 0 1 0 0-5Z");
outline!(PUZZLE, "M4 4h6a2.5 2.5 0 1 1 5 0h4v6a2.5 2.5 0 1 1 0 5v5h-6a2.5 2.5 0 1 0-5 0H4v-6a2.5 2.5 0 1 0 0-5Z");
outline!(DOWNLOADS, "M12 3v12m-5-5 5 5 5-5M4 15v5h16v-5");
outline!(SETTINGS, "M4 6h3m5 0h8M4 12h9m5 0h2M4 18h3m5 0h8M12 6a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0M18 12a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0M12 18a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0");
outline!(GEAR, "M10 2h4l.6 2.5 2 .9L19 4l2 3-1.6 2.2.6 2.1 2 1v3l-2.6.5-1.3 2 .7 2-3.4 2-1.7-2h-3.4l-1.7 2-3.4-2 .7-2-1.3-2-2.6-.5v-3l2-1 .6-2.1L3 7l2-3 2.4 1.4 2-.9zM12 9.5a2.5 2.5 0 1 0 0 5 2.5 2.5 0 1 0 0-5");
outline!(INCOGNITO, "M3 11h18M6 11l3-7 3 1 3-1 3 7M10 17a3 3 0 1 1-6 0 3 3 0 1 1 6 0m4 0a3 3 0 1 0 6 0 3 3 0 1 0-6 0m-4 0q2-2 4 0");
outline!(OFFLINE, "M3 3l18 18M2 9l3-2m5-2q7-1 12 4M5 13l4-2m6 0 4 2M9 17q3-2 6 0m-3 3h.1");
outline!(WIFI_OFF, "M3 3l18 18M2 9l3-2m5-2q7-1 12 4M5 13l4-2m6 0 4 2M9 17q3-2 6 0m-3 3h.1");
outline!(PANEL, "M3 4h18v16H3ZM9 4v16");
outline!(ALERT, "M12 8v5m0 3h.1M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0");
outline!(ALERT_CIRCLE, "M12 8v5m0 3h.1M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0");
outline!(ALERT_TRIANGLE, "M12 4 2.5 20h19ZM12 9v5m0 3h.1");
outline!(INFO, "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M12 11v5m0-9v.3");
outline!(HELP, "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M9 9a3 3 0 1 1 5 2.5L12 13v1m0 3v.1");

// Actions and arrows
outline!(CHECK, "m5 12.5 4.5 4.5L19 7");
outline!(CLOSE, "M6 6l12 12M18 6 6 18");
outline!(PLUS, "M12 4v16M4 12h16");
outline!(ADD, "M12 4v16M4 12h16");
outline!(MINUS, "M4 12h16");
outline!(MORE_HORIZONTAL, "M7 12h.1M12 12h.1M17 12h.1");
solid!(MORE, "M7 12a1.6 1.6 0 1 1-3.2 0 1.6 1.6 0 1 1 3.2 0M13.6 12a1.6 1.6 0 1 1-3.2 0 1.6 1.6 0 1 1 3.2 0M20.2 12a1.6 1.6 0 1 1-3.2 0 1.6 1.6 0 1 1 3.2 0");
outline!(SEARCH, "M10.5 18a7.5 7.5 0 1 0 0-15 7.5 7.5 0 0 0 0 15Zm11 2.5-5-5");
outline!(SEARCH_X, "M10.5 18a7.5 7.5 0 1 0 0-15 7.5 7.5 0 0 0 0 15Zm11 2.5-5-5M8 7l5 6m0-6-5 6");
outline!(SLIDERS_HORIZONTAL, "M4 6h8m4 0h4M4 12h3m4 0h9M4 18h11m4 0h1M14 4v4M9 10v4M17 16v4");
outline!(FILTER, "M3 5h18M6 12h12M9 19h6");
outline!(CHEVRON_RIGHT, "m9 6 6 6-6 6");
outline!(NEXT, "m9 6 6 6-6 6");
outline!(CHEVRON_DOWN, "m6 9 6 6 6-6");
outline!(CHEVRON_UP, "m6 15 6-6 6 6");
outline!(CHEVRON_LEFT, "m15 6-6 6 6 6");
outline!(ARROW_RIGHT, "M5 12h14m-6-6 6 6-6 6");
outline!(ARROW_LEFT, "M19 12H5m6-6-6 6 6 6");
outline!(ARROW_UP, "M12 20V4m-7 7 7-7 7 7");
outline!(ARROW_DOWN, "M12 4v16m-7-7 7 7 7-7");
outline!(SORT_UP, "M3 6h9M3 12h7M3 18h5m9 1V4m-4 4 4-4 4 4");
outline!(SORT_DOWN, "M3 6h9M3 12h7M3 18h5m9-14v15m-4-4 4 4 4-4");
outline!(REFRESH_CW, "M20 11a8 8 0 0 0-14-4L4 9m0-5v5h5M4 13a8 8 0 0 0 14 4l2-2m0 5v-5h-5");
outline!(GLOBE, "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M3 12h18M12 3q4 4 4 9t-4 9q-4-4-4-9t4-9Z");

// Media and state
outline!(PLAY, "M7 4.5v15l12-7.5Z");
outline!(PAUSE, "M8 4v16M16 4v16");
outline!(STOP, "M6 6h12v12H6Z");
outline!(SKIP_PREV, "M18 5v14L7 12Zm-13 0v14");
outline!(SKIP_NEXT, "M6 5v14l11-7Zm13 0v14");
outline!(BOOKMARK, "M6 3h12v18l-6-4-6 4Z");
outline!(TRASH, "M4 7h16M9 7V4h6v3m-8 0 1 13h8l1-13M10 11v6m4-6v6");
outline!(PIN, "m15 3 6 6-3 1-4 5v4l-9-9h4l5-4zM9 15l-6 6");
outline!(SHIELD_CHECK, "M12 3 4 6v6q0 5 8 9 8-4 8-9V6Zm-3.5 9 2.5 2.5 4.5-5");
outline!(SHIELD_ALERT, "M12 3 4 6v6q0 5 8 9 8-4 8-9V6Zm0 5v4m0 3h.1");
outline!(MONITOR_SMARTPHONE, "M3 5h12v10H3Zm4 15h4m-2-4v4m8-14h5v12h-5Zm2.5 9h.1");
outline!(MONITOR, "M3 5h18v11H3ZM8 20h8m-4-4v4");
outline!(STAR, "m12 3 2.7 5.6 6.1.9-4.4 4.3 1 6.1L12 17l-5.4 2.9 1-6.1-4.4-4.3 6.1-.9Z");
solid!(STAR_FILLED, "m12 3 2.7 5.6 6.1.9-4.4 4.3 1 6.1L12 17l-5.4 2.9 1-6.1-4.4-4.3 6.1-.9Z");
outline!(BELL, "M6 16v-5a6 6 0 0 1 12 0v5l2 2H4ZM10 21h4");
outline!(CHECK_CIRCLE, "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0m-13 0 3 3 5-6");

// Library, content and settings
outline!(BOOK_OPEN, "M12 6Q7 3 2 5v14q5-2 10 1 5-3 10-1V5q-5-2-10 1v14");
outline!(CLOUD, "M7 18a4 4 0 0 1-.6-7.96A6 6 0 0 1 18 9.6 4.2 4.2 0 0 1 17.5 18Z");
outline!(FOLDER, "M3 6h7l2 2h9v10H3Z");
outline!(LOCK, "M5 10h14v11H5zM8 10V7a4 4 0 0 1 8 0v3m-4 4v3");
outline!(UNLOCK, "M5 10h14v11H5zM8 10V7a4 4 0 0 1 8 0m-4 8v2");
outline!(EYE, "M2 12s4-6 10-6 10 6 10 6-4 6-10 6S2 12 2 12Zm13 0a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z");
outline!(EYE_OFF, "M3 3l18 18M10.5 6.1A10 10 0 0 1 22 12a16 16 0 0 1-3 3.4M6.5 7.3A16 16 0 0 0 2 12s4 6 10 6c1.6 0 3-.4 4.2-1M9.9 9.9a3 3 0 0 0 4.2 4.2");
outline!(GRID, "M3 3h7v7H3zM14 3h7v7h-7zM3 14h7v7H3zM14 14h7v7h-7z");
outline!(LIST, "M3 5h1m4 0h13M3 12h1m4 0h13M3 19h1m4 0h13");
outline!(SELECT, "M12 4H4v16h16V10M8 11l4 4L21 4");
outline!(PALETTE, "M12 3a9 9 0 1 0 0 18c5 0-1-6 4-6 9 0 5-12-4-12zM7 12v.1m2-4v.1m4-1v.1m4 3v.1");
outline!(CODE, "M7 6l-5 6 5 6m10-12 5 6-5 6M14 4l-4 16");
outline!(AUDIO, "M3 10v4m4-8v12m5-15v18m5-15v12m4-8v4");
outline!(DISK, "M3 14l3-9h12l3 9v5H3zM3 14h18m-4 2.5h.1");
outline!(LOADER, "M12 3v4m0 10v4M5.6 5.6l2.9 2.9m7 7 2.9 2.9M3 12h4m10 0h4M5.6 18.4l2.9-2.9m7-7 2.9-2.9");

// The rising page edges and the four-point stars echo the application mark.
pub static BOOK: Icon = Icon {
    name: "open-grimoire",
    view: 112.,
    body: r#"
<g fill="currentColor">
<path opacity=".08" d="M56 6a49 49 0 1 1 0 98 49 49 0 1 1 0-98"/>
<path opacity=".16" d="M56 52Q44 41 25 41v33q18 0 31 9 13-9 31-9V41Q68 41 56 52Z"/>
<path d="M54 13q1 13 12 14-11 1-12 14-1-13-12-14 11-1 12-14ZM78 19q0 7 6 8-6 1-6 8-1-7-7-8 6-1 7-8ZM32 25q1 5 5 6-4 1-5 6-1-5-5-6 4-1 5-6Z"/>
</g>
<g stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round" fill="none">
<path d="M56 52Q44 41 25 41v33q18 0 31 9 13-9 31-9V41Q68 41 56 52v31M19 48v32q20 0 33 8h8q13-8 33-8V48"/>
<path opacity=".6" d="M33 52q10 1 16 6m-16 3q10 1 16 6m14-9q6-5 16-6m-16 15q6-5 16-6"/>
</g>"#,
};
