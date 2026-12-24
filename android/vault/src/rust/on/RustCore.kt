package com.vulti.engine

/**
 * Which code answers where the core (Rust) has taken over from the Kotlin there was. Both are compiled; the
 * build takes this file from src/rust/on or src/rust/off (-Pvulti.rust=on or off).
 */
object RustCore {
    /** The site rule (`sites.rs`). */
    const val sites = true
    /** The vault list (`list_model.rs`). */
    const val list = true
}
