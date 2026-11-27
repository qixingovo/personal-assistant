use std::path::PathBuf;

fn main() {
    let manifest_dir = PathBuf::from(std::env::var("CARGO_MANIFEST_DIR").unwrap());
    if let Some(repo_root) = manifest_dir
        .parent()
        .and_then(|p| p.parent())
        .and_then(|p| p.parent())
    {
        println!(
            "cargo:rustc-env=PA_DEFAULT_WORKSPACE={}",
            repo_root.display()
        );
    }
    tauri_build::build();
}
