use base64::{
    Engine,
    engine::general_purpose::{STANDARD, STANDARD_NO_PAD},
};
use serde::Serialize;
use url::Url;

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RepoLink {
    pub name: String,
    pub index_url: String,
    pub public_key: String,
}

pub fn parse(link: &str) -> Option<RepoLink> {
    let link = Url::parse(link).ok()?;
    if !link.username().is_empty() || link.password().is_some() || link.port().is_some() {
        return None;
    }
    match (link.scheme(), link.host_str(), link.path()) {
        ("grimoire", Some("add-repo"), "" | "/")
        | ("https", Some("grimoireapp.org"), "/add-repo") => {}
        _ => return None,
    }
    let mut name = None;
    let mut index = None;
    let mut key = None;
    for (field, value) in link.query_pairs() {
        let slot = match field.as_ref() {
            "name" => &mut name,
            "url" => &mut index,
            "key" => &mut key,
            _ => continue,
        };
        if slot.replace(value.into_owned()).is_some() {
            return None;
        }
    }
    let index_url = index?.trim().to_owned();
    let url = Url::parse(&index_url).ok()?;
    let lower = index_url.to_ascii_lowercase();
    if !(lower.starts_with("http://") || lower.starts_with("https://"))
        || !url.has_host()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
        || !url.path().to_ascii_lowercase().ends_with(".json")
        || index_url.contains(char::is_whitespace)
        || index_url.contains('\\')
    {
        return None;
    }
    // Form decoding maps literal + to space. Accept both raw and percent-encoded base64.
    let public_key = key.unwrap_or_default().replace(' ', "+");
    if !public_key.is_empty()
        && STANDARD
            .decode(&public_key)
            .or_else(|_| STANDARD_NO_PAD.decode(&public_key))
            .ok()?
            .len()
            != 32
    {
        return None;
    }
    Some(RepoLink {
        name: name.unwrap_or_default().trim().to_owned(),
        index_url,
        public_key,
    })
}

/// Both initial and forwarded argv include the executable in slot zero.
pub fn from_args(args: &[String]) -> Option<RepoLink> {
    match args {
        [_, link] => parse(link),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn accepts_exactly_one_link_argument() {
        let link = "grimoire://add-repo?url=https://example.org/repo.json";
        assert!(from_args(&["app".into(), link.into()]).is_some());
        assert!(from_args(&[link.into()]).is_none());
        assert!(from_args(&["app".into(), "--other".into(), link.into()]).is_none());
    }

    #[test]
    fn accepts_both_routes_and_decodes_fields() {
        let link =
            parse("grimoire://add-repo?url=%20http%3A%2F%2Fexample.org%2Fa.JSON%20").unwrap();
        assert_eq!(link.index_url, "http://example.org/a.JSON");
        assert!(link.name.is_empty() && link.public_key.is_empty());
        let key = STANDARD.encode([251; 32]);
        let link = parse(&format!("https://grimoireapp.org/add-repo?name=%20A+%26+B&url=https://example.org/index.json&key={key}")).unwrap();
        assert_eq!(link.name, "A & B");
        assert_eq!(link.public_key, key);
    }

    #[test]
    fn accepts_unpadded_keys_and_rejects_valid_base64_of_the_wrong_size() {
        let prefix = "grimoire://add-repo?url=https://x/i.json&key=";
        let key = STANDARD_NO_PAD.encode([251; 32]);
        assert_eq!(parse(&format!("{prefix}{key}")).unwrap().public_key, key);
        for key in [STANDARD.encode([1; 16]), STANDARD.encode([1; 33])] {
            assert!(parse(&format!("{prefix}{key}")).is_none());
        }
    }

    #[test]
    fn rejects_spoofs_and_invalid_keys_without_unsigned_fallback() {
        for link in [
            "https://grimoireapp.org.evil/add-repo?url=https://x/i.json",
            "https://grimoireapp.org:8443/add-repo?url=https://x/i.json",
            "https://grimoireapp.org/other?url=https://x/i.json",
            "grimoire://add-repo?name=X",
            "grimoire://add-repo?url=file:///i.json",
            "grimoire://add-repo?url=https://x.json",
            "grimoire://add-repo?url=https://x/i.json?x=.json",
            "grimoire://add-repo?url=https://x/i.json&key=bad",
            "grimoire://add-repo?url=https://x/i.json&key=&key=bad",
        ] {
            assert!(parse(link).is_none(), "{link}");
        }
    }
}
