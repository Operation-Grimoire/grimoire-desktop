fn main() {
    #[cfg(target_os = "macos")]
    {
        const AUTH: &str = "../../../src-tauri/src/touch_id.m";
        println!("cargo:rerun-if-changed={AUTH}");
        cc::Build::new()
            .file(AUTH)
            .flag("-fobjc-arc")
            .flag("-fblocks")
            .compile("touch_id");
        println!("cargo:rustc-link-lib=framework=LocalAuthentication");
        println!("cargo:rustc-link-lib=framework=Foundation");
    }
    #[cfg(windows)]
    {
        const ICON: &str = "../../../src-tauri/icons/icon.ico";
        println!("cargo:rerun-if-changed={ICON}");
        println!("cargo:rerun-if-env-changed=GRIMOIRE_VERSION");
        let version = std::env::var("GRIMOIRE_VERSION")
            .unwrap_or_else(|_| env!("CARGO_PKG_VERSION").to_owned());
        tauri_winres::WindowsResource::new()
            .set_icon(ICON)
            .set("ProductName", "Grimoire")
            .set("FileDescription", "Grimoire")
            .set("ProductVersion", &version)
            .set("FileVersion", &version)
            .compile()
            .expect("compile Windows icon and version resources");
    }
}
