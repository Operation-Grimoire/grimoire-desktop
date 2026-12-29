//! Exercise Rune's actual desktop renderer and dump its layout and accessibility tree.
use std::{fs, process::Command};

#[test]
fn foundation_captures() {
    let root = std::env::temp_dir().join("rune-foundation-shots");
    fs::create_dir_all(&root).unwrap();
    for (scene, theme, width, height, name) in [
        ("shell-en", "light", 1280u32, 800u32, "shell-en-light-1280"),
        ("shell-en", "dark", 1280, 800, "shell-en-dark-1280"),
        ("shell-ar", "dark", 960, 720, "shell-ar-dark-960"),
        ("recovery", "dark", 1280, 800, "startup-recovery-dark-1280"),
    ] {
        let png = root.join(format!("{name}.png"));
        let tree = root.join(format!("{name}.json"));
        for file in [&png, &tree] {
            if file.exists() {
                fs::remove_file(file).unwrap();
            }
        }
        let result = Command::new(env!("CARGO_BIN_EXE_grimoire-app"))
            .env("RUNE_CPU_FIRST", "only")
            .env("LP_NUM_THREADS", "1")
            .args([
                "--scene",
                scene,
                "--theme",
                theme,
                "--size",
                &format!("{width}x{height}"),
                "--scale",
                "1",
                "--settle",
                "--snap",
            ])
            .arg(&png)
            .arg("--tree")
            .arg(&tree)
            .output()
            .unwrap();
        assert!(
            result.status.success(),
            "{scene}: {}",
            String::from_utf8_lossy(&result.stderr)
        );
        let data = fs::read(png).unwrap();
        assert_eq!(&data[..8], b"\x89PNG\r\n\x1a\n");
        assert_eq!(&data[16..20], &width.to_be_bytes());
        assert_eq!(&data[20..24], &height.to_be_bytes());
        let json = fs::read_to_string(tree).unwrap();
        let tree: serde_json::Value = serde_json::from_str(&json).unwrap();
        assert_eq!(tree["dark_system"], theme == "dark");
        assert!(
            tree["warnings"].as_array().unwrap().is_empty(),
            "{name}: {}",
            tree["warnings"]
        );
        let nodes = tree["elements"].as_array().unwrap();
        let rect = |key: &str| {
            let n = nodes
                .iter()
                .find(|n| n["path"].as_str().unwrap().ends_with(&format!("/{key}")))
                .unwrap_or_else(|| panic!("{name}: missing {key}"));
            let r = &n["rect"];
            let [x, y, w, h] = std::array::from_fn(|j| r[j].as_f64().unwrap());
            assert!(
                x >= 0.
                    && y >= 0.
                    && w > 0.
                    && h > 0.
                    && x + w <= f64::from(width) + 0.01
                    && y + h <= f64::from(height) + 0.01,
                "{name}: invalid bounds for {key}"
            );
            [x, y, w, h]
        };
        if scene == "recovery" {
            let a = rect("restart");
            let b = rect("open-data");
            assert_eq!((a[1], a[3]), (b[1], b[3]));
        } else {
            let rtl = scene == "shell-ar";
            assert_eq!(rect("sidebar")[0] > rect("content")[0], rtl);
            for key in [
                "nav.library",
                "nav.settings",
                "offline",
                "incognito",
                "library-search",
                "library-empty",
                "browse-sources",
            ] {
                rect(key);
            }
            assert_eq!(nodes.iter().filter(|n| n["role"] == "switch").count(), 2);
        }
    }
}
