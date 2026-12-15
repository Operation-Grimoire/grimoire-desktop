//! Saves an image the window drew. The window sends the bytes and a suggested name; only the user picks
//! the folder, in a dialog opened here, so the page itself can never choose where to write.

use std::ffi::OsString;
use std::path::PathBuf;
use tauri::ipc::{InvokeBody, Request};
use tauri::{AppHandle, Url, WebviewWindow};
use tauri_plugin_dialog::DialogExt;

const PNG_SIGNATURE: &[u8] = b"\x89PNG\r\n\x1a\n";
const MAX_BYTES: usize = 32 * 1024 * 1024;

fn png_bytes(body: &InvokeBody) -> Result<Vec<u8>, String> {
    let bytes = match body {
        InvokeBody::Raw(bytes) => bytes.clone(),
        // Where the webview cannot post raw bytes, Tauri sends them as a JSON array.
        InvokeBody::Json(value) => {
            serde_json::from_value(value.clone()).map_err(|_| "The image could not be read.")?
        }
    };
    if bytes.len() > MAX_BYTES || !bytes.starts_with(PNG_SIGNATURE) {
        return Err("Only PNG images can be saved.".into());
    }
    Ok(bytes)
}

/// The name from its percent-encoded header, without anything that could point to another folder.
fn file_name(encoded: &str) -> String {
    let decoded = Url::parse(&format!("name:/?n={encoded}"))
        .ok()
        .and_then(|url| url.query_pairs().next().map(|(_, name)| name.into_owned()))
        .unwrap_or_default();
    let name: String = decoded
        .chars()
        .filter(|c| !c.is_control() && !r#"<>:"/\|?*"#.contains(*c))
        .collect();
    if name.trim_matches(['.', ' ']).is_empty() {
        "Grimoire.png".into()
    } else {
        name
    }
}

/// Adds the extension some dialogs leave off. True when the dialog did not see the final name, so it
/// never asked about replacing a file there.
fn with_extension(path: PathBuf) -> (PathBuf, bool) {
    if path
        .extension()
        .is_some_and(|e| e.eq_ignore_ascii_case("png"))
    {
        return (path, false);
    }
    let mut name = OsString::from(path);
    name.push(".png");
    (name.into(), true)
}

/// Plain wording for a failed write; the system's own text carries error codes.
fn write_error(error: &std::io::Error) -> &'static str {
    use std::io::ErrorKind;
    match error.kind() {
        ErrorKind::PermissionDenied => "Grimoire may not write to that folder.",
        ErrorKind::ReadOnlyFilesystem => "That folder is read-only.",
        ErrorKind::StorageFull => "The disk is full.",
        ErrorKind::NotFound => "That folder no longer exists.",
        _ => "The file could not be written.",
    }
}

/// Returns false when the user cancels.
#[tauri::command]
pub async fn save_png(
    app: AppHandle,
    window: WebviewWindow,
    request: Request<'_>,
) -> Result<bool, String> {
    let bytes = png_bytes(request.body())?;
    let name = file_name(
        request
            .headers()
            .get("x-file-name")
            .and_then(|value| value.to_str().ok())
            .unwrap_or_default(),
    );
    let dialog = app
        .dialog()
        .file()
        .set_parent(&window)
        .set_file_name(name)
        .add_filter("PNG image", &["png"]);
    tokio::task::spawn_blocking(move || {
        let Some(picked) = dialog.blocking_save_file() else {
            return Ok(false);
        };
        let picked = picked
            .into_path()
            .map_err(|_| "Choose a folder on this computer.")?;
        let (path, renamed) = with_extension(picked);
        if renamed && path.exists() {
            return Err(format!("{} already exists.", path.display()));
        }
        std::fs::write(&path, bytes).map_err(|e| write_error(&e))?;
        Ok(true)
    })
    .await
    .map_err(|_| "The file could not be written.")?
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_png_bytes_are_accepted() {
        let png = [PNG_SIGNATURE, b"data"].concat();
        assert_eq!(png_bytes(&InvokeBody::Raw(png.clone())), Ok(png.clone()));
        assert_eq!(
            png_bytes(&InvokeBody::Json(serde_json::json!(png))),
            Ok(png)
        );
        assert!(png_bytes(&InvokeBody::Raw(b"#!/bin/sh".to_vec())).is_err());
        assert!(png_bytes(&InvokeBody::Json(serde_json::json!({ "a": 1 }))).is_err());
    }

    #[test]
    fn oversized_images_are_refused() {
        let mut png = PNG_SIGNATURE.to_vec();
        png.resize(MAX_BYTES, 0);
        assert!(png_bytes(&InvokeBody::Raw(png.clone())).is_ok());
        png.push(0);
        assert!(png_bytes(&InvokeBody::Raw(png)).is_err());
    }

    #[test]
    fn write_errors_hide_system_codes() {
        use std::io::{Error, ErrorKind};
        assert_eq!(
            write_error(&Error::from(ErrorKind::StorageFull)),
            "The disk is full."
        );
        assert_eq!(
            write_error(&Error::other("raw (os error 5)")),
            "The file could not be written."
        );
    }

    #[test]
    fn suggested_names_stay_in_the_chosen_folder() {
        assert_eq!(
            file_name("%E8%AF%A1%E7%A7%98%20%26%20%2B1.png"),
            "诡秘 & +1.png"
        );
        assert_eq!(file_name("..%2F..%2Fetc%5Cx%00.png"), "....etcx.png");
        assert_eq!(file_name(""), "Grimoire.png");
        assert_eq!(file_name("%2E%2E"), "Grimoire.png");
    }

    #[test]
    fn a_missing_extension_is_added() {
        assert_eq!(
            with_extension("a/card.PNG".into()),
            ("a/card.PNG".into(), false)
        );
        assert_eq!(
            with_extension("a/Vol. 1".into()),
            ("a/Vol. 1.png".into(), true)
        );
    }
}
