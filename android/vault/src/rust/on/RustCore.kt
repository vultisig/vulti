package com.vulti.engine

/**
 * Which code answers where the core (Rust) has taken over from the Kotlin there was. Both are compiled; the
 * build takes this file from src/rust/on or src/rust/off (-Pvulti.rust=on or off).
 */
object RustCore {
    /** The site rule (`sites.rs`). */
    const val sites = true
    /** The importer, and how a new login is made (`password_import.rs`). */
    const val imports = true
    /** The vault list (`list_model.rs`). */
    const val list = true
    /** What items are called and saved as (`item.rs`). */
    const val items = true
    /** The limit on locked lookups (`get_limit.rs`). */
    const val limits = true
    /** The joining screens' steps, and the names in them (`join_steps.rs`). */
    const val joins = true
    /** When a device's pin may change (`roster.rs`). */
    const val roster = true
    /** Scan card (`card_scan.rs`). */
    const val cards = true
    /** Placing imported one-time codes (`code_import.rs`). */
    const val codes = true
}
