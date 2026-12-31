fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    // Newer Android devices may use 16 KB memory pages; NDK 25 still aligns for 4 KB.
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") {
        println!("cargo:rustc-link-arg-cdylib=-Wl,-z,max-page-size=16384");
    }
}
