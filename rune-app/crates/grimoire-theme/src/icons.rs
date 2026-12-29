//! Grimoire shell marks, drawn on a common 24-point grid.
use rune::Icon;

pub static LOGO: Icon = Icon::svg(
    "grimoire",
    include_str!("../../../../src/assets/logo-small.svg"),
);

macro_rules! outline {
    ($name:ident, $path:literal) => {
        pub static $name:Icon=Icon{name:stringify!($name),view:24.,body:concat!(
            r#"<path fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" d=""#,
            $path,r#""/>"#)};
    }
}
outline!(LIBRARY, "M4 4v16M8 4v16M12 7v13M15 4l5 15M4 8h4m-4 9h4");
outline!(
    UPDATES,
    "M4 10a8 8 0 0 1 14-3l2 3m0-6v6h-6M20 14a8 8 0 0 1-14 3l-2-3m0 6v-6h6"
);
outline!(HISTORY, "M3 11a9 9 0 1 1 2 7M3 5v6h6m3-4v6l3 2");
outline!(
    BROWSE,
    "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M16 8l-2.6 5.4L8 16l2.6-5.4Z"
);
outline!(
    EXTENSIONS,
    "M4 4h6a2.5 2.5 0 1 1 5 0h4v6a2.5 2.5 0 1 1 0 5v5h-6a2.5 2.5 0 1 0-5 0H4v-6a2.5 2.5 0 1 0 0-5Z"
);
outline!(DOWNLOADS, "M12 3v12m-5-5 5 5 5-5M4 15v5h16v-5");
outline!(
    SETTINGS,
    "M4 6h3m5 0h8M4 12h9m5 0h2M4 18h3m5 0h8M12 6a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0M18 12a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0M12 18a2.5 2.5 0 1 1-5 0 2.5 2.5 0 1 1 5 0"
);
outline!(
    INCOGNITO,
    "M3 11h18M6 11l3-7 3 1 3-1 3 7M10 17a3 3 0 1 1-6 0 3 3 0 1 1 6 0m4 0a3 3 0 1 0 6 0 3 3 0 1 0-6 0m-4 0q2-2 4 0"
);
outline!(
    OFFLINE,
    "M3 3l18 18M2 9l3-2m5-2q7-1 12 4M5 13l4-2m6 0 4 2M9 17q3-2 6 0m-3 3h.1"
);
outline!(PANEL, "M3 4h18v16H3ZM9 4v16");
outline!(ALERT, "M12 8v5m0 3h.1M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0");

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
