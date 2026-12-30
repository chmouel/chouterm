use std::{env, path::PathBuf};

fn main() {
    println!("cargo:rerun-if-env-changed=GHOSTTY_DIR");
    let prefix = env::var("GHOSTTY_DIR").expect("Use hack/build-native to build Ghostty first");
    println!("cargo:rerun-if-changed={prefix}/lib/libghostty-vt.a");
    println!("cargo:rerun-if-changed={prefix}/include");
    println!("cargo:rustc-link-search=native={prefix}/lib");
    let linkage = if env::var("CARGO_CFG_TARGET_OS").unwrap() == "android" {
        "static"
    } else {
        "dylib"
    };
    println!("cargo:rustc-link-lib={linkage}=ghostty-vt");

    bindgen::Builder::default()
        .header(format!("{prefix}/include/ghostty/vt.h"))
        .clang_arg(format!("-I{prefix}/include"))
        .clang_arg("-DGHOSTTY_STATIC")
        .allowlist_type("Ghostty(TerminalScrollbar|Sys.*|Allocator|KittyGraphics.*|KittyImage.*|Image.*|MouseEncoderSize|RenderState.*|Style.*|CodepointBuffer|CellWide|ColorRgb|Clipboard.*|Point.*|Formatter.*|TerminalSemanticPrompt|TerminalDesktopNotification|TerminalScreen)")
        .allowlist_function("ghostty_(sys_set|alloc|kitty_graphics|snapshot|mouse|terminal|render_state|key|version|cell|style|paste|grid_ref|tracked_grid_ref|formatter|row).*")
        .allowlist_var("GHOSTTY_.*")
        .prepend_enum_name(false)
        .layout_tests(false)
        .generate_comments(false)
        .derive_default(true)
        .generate()
        .expect("generate libghostty-vt bindings")
        .write_to_file(PathBuf::from(env::var("OUT_DIR").unwrap()).join("vt.rs"))
        .unwrap();
}
