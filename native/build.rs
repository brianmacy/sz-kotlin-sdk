//! Sets the library's runtime search path so `libSz` is found beside this library.

use std::env;

fn main() {
    // libSz is installed beside this library (see the README).
    match env::var("CARGO_CFG_TARGET_OS").as_deref() {
        Ok("macos") | Ok("ios") => println!("cargo:rustc-cdylib-link-arg=-Wl,-rpath,@loader_path"),
        Ok("linux") | Ok("android") => println!("cargo:rustc-cdylib-link-arg=-Wl,-rpath,$ORIGIN"),
        _ => {}
    }
    println!("cargo:rerun-if-changed=build.rs");
}
