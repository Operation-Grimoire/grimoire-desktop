//! Embedded catalogs. Parse each language at most once, on first use.
use intl_pluralrules::{PluralCategory, PluralRuleType, PluralRules};
use regex::{Captures, Regex};
use serde::Deserialize;
use std::{collections::BTreeMap, sync::LazyLock};

type Catalog = BTreeMap<String, Message>;
#[derive(Deserialize)]
#[serde(untagged)]
enum Message {
    Text(String),
    Plural(BTreeMap<String, String>),
}

macro_rules! catalogs {
    ($($tag:literal),*) => {
        pub const LOCALES: &[&str] = &[$($tag),*];
        fn catalog(tag: &str) -> &'static Catalog {
            match tag {
                $($tag => {
                    static DATA: LazyLock<Catalog> = LazyLock::new(||
                        serde_json::from_str(include_str!(concat!("../locales/", $tag, ".json")))
                        .expect("validated Grimoire catalog"));
                    &DATA
                }),*,
                _ => unreachable!("normalized locale"),
            }
        }
    }
}
catalogs!(
    "en", "ar", "de", "es", "fr", "hi", "id", "it", "ja", "ko", "pl", "pt", "ru", "th", "tr", "uk",
    "vi", "zh-CN", "zh-TW"
);

static VARIABLE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"\{(\w+)\}").unwrap());

pub struct I18n {
    tag: &'static str,
    rules: PluralRules,
}

impl Default for I18n {
    fn default() -> Self {
        Self::new("en")
    }
}
impl I18n {
    pub fn new(locale: &str) -> Self {
        let normalized = locale
            .split('.')
            .next()
            .unwrap_or_default()
            .replace('_', "-")
            .to_ascii_lowercase();
        let language = normalized.split('-').next().unwrap_or_default();
        let tag = match language {
            "in" => "id",
            "zh" if normalized
                .split('-')
                .any(|s| matches!(s, "hant" | "tw" | "hk" | "mo")) =>
            {
                "zh-TW"
            }
            "zh" => "zh-CN",
            _ => LOCALES
                .iter()
                .copied()
                .find(|&s| s == language)
                .unwrap_or("en"),
        };
        let lang = tag
            .split('-')
            .next()
            .unwrap()
            .parse::<unic_langid::LanguageIdentifier>()
            .unwrap();
        Self {
            tag,
            rules: PluralRules::create(lang, PluralRuleType::CARDINAL).unwrap(),
        }
    }
    pub fn locale(&self) -> &'static str {
        self.tag
    }
    pub fn available_locales() -> &'static [&'static str] {
        LOCALES
    }
    pub fn is_rtl(&self) -> bool {
        self.tag == "ar"
    }
    pub fn set_locale(&mut self, tag: &str) {
        *self = Self::new(tag);
    }
    pub fn t(&self, key: &str) -> String {
        self.t_args(key, &[])
    }
    pub fn t_args(&self, key: &str, args: &[(&str, &str)]) -> String {
        let lookup = |name: &str| args.iter().find(|p| p.0 == name).map(|p| p.1);
        let template = match catalog(self.tag).get(key) {
            Some(Message::Text(s)) => s,
            Some(Message::Plural(forms)) => {
                let category = match lookup("count") {
                    Some("0") if forms.contains_key("zero") => "zero",
                    n => match n.and_then(|n| self.rules.select(n).ok()) {
                        Some(PluralCategory::ONE) => "one",
                        Some(PluralCategory::TWO) => "two",
                        Some(PluralCategory::ZERO) => "zero",
                        Some(PluralCategory::FEW) => "few",
                        Some(PluralCategory::MANY) => "many",
                        _ => "other",
                    },
                };
                forms.get(category).unwrap_or(&forms["other"])
            }
            None => return key.to_owned(),
        };
        if args.is_empty() {
            return template.clone();
        }
        VARIABLE
            .replace_all(template, |m: &Captures| {
                lookup(&m[1]).unwrap_or(&m[0]).to_owned()
            })
            .into_owned()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeSet;

    fn placeholders(message: &Message) -> BTreeSet<&str> {
        static PARAM: LazyLock<Regex> =
            LazyLock::new(|| Regex::new(r"\{\w+\}|%(?:\d+\$)?[sd]").unwrap());
        let forms = match message {
            Message::Text(t) => vec![t],
            Message::Plural(map) => {
                assert!(map.contains_key("other"));
                map.values().collect()
            }
        };
        assert!(forms.iter().all(|s| !s.trim().is_empty()));
        forms
            .into_iter()
            .flat_map(|s| PARAM.find_iter(s).map(|m| m.as_str()))
            .collect()
    }
    #[test]
    fn complete_translations() {
        let en = catalog("en");
        assert_eq!(en.len(), 1455);
        assert!(en.contains_key("bookLocker.autoDownload"));
        assert!(en.contains_key("bookLocker.lowSpace"));
        assert!(en.contains_key("library.deleteHiddenCategoryMessageLocal"));
        assert!(en.contains_key("review.title"));
        assert!(en.contains_key("migrate.searchAgain"));
        assert_eq!(LOCALES.len(), 19);
        for &tag in LOCALES {
            assert_eq!(I18n::new(tag).locale(), tag);
            let data = catalog(tag);
            assert!(data.keys().eq(en.keys()), "{tag}");
            for (k, v) in data {
                assert_eq!(placeholders(v), placeholders(&en[k]), "{tag} {k}");
            }
        }
    }
    #[test]
    fn switches_languages_and_formats_once() {
        let mut i = I18n::default();
        assert_eq!(
            i.t_args("common.chapterCount", &[("count", "1")]),
            "1 chapter"
        );
        assert_eq!(
            i.t_args("common.chapterCount", &[("count", "15")]),
            "15 chapters"
        );
        assert_eq!(
            i.t_args("common.closeNamed", &[("name", "{count}"), ("count", "2")]),
            "Close {count}"
        );
        i.set_locale("ar_EG.UTF-8");
        assert!(i.is_rtl());
        assert_eq!(i.t("nav.library"), "المكتبة");
        assert_eq!(I18n::new("zh-Hant").locale(), "zh-TW");
    }
}
